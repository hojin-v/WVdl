"""Local Chromium native-messaging host for WVdl.

Runs a local HTTP relay with captured playlist/key injection, parallel HLS
segment prefetching, and FFmpeg/FFprobe muxing & verification using only the
Python standard library.
"""
import argparse
import base64
from concurrent.futures import FIRST_COMPLETED, ThreadPoolExecutor, TimeoutError as FutureTimeoutError, wait as wait_futures
import http.client
from http.cookiejar import Cookie, CookieJar, DefaultCookiePolicy
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import queue
import random
import re
import shlex
import shutil
import ssl
import struct
import subprocess
import sys
import tempfile
import threading
import time
from urllib.parse import parse_qsl, urlencode, urljoin, urlsplit
from urllib.request import Request
from uuid import uuid4

HOST = "com.wvdl.host"
MAX_MESSAGE = 8 * 1024 * 1024
MAX_PLAYLIST_BYTES = 4_000_000
MAX_PREFETCH_BYTES = 16 * 1024 * 1024
MAX_PREFETCH_CACHE_BYTES = 96 * 1024 * 1024
PREFETCH_THREADS = 16
PREFETCH_AHEAD = 40
MIN_PREFETCH_AHEAD = 6
MAX_ATTEMPTS = 5
ATTEMPT_TIMEOUTS = (12, 15, 20, 25, 25)
ATTEMPT_BACKOFFS = (0.25, 0.6, 1.2, 2.0)
HEDGE_WAIT_SEC = 12.0
RETRYABLE_STATUSES = frozenset({408, 429, 500, 502, 503, 504, 520, 521, 522, 523, 524, 525, 526})
STANDARD_HLS_EXTS = frozenset({
    "ts", "m2ts", "mp4", "m4s", "m4a", "m4v", "aac", "ac3", "ec3", "mp3", "fmp4", "cmfv", "cmfa",
})
VOLATILE_KEY_PARAMS = frozenset({"t", "e", "tok", "exp", "token", "expires", "sig", "signature", "ts", "expires_at"})
EXTENSION_ID = re.compile(r"[a-p]{32}\Z")
BROWSER_FOLDERS = {
    "chrome": ("google-chrome", "Google/Chrome", r"Software\Google\Chrome\NativeMessagingHosts"),
    "chrome-for-testing": ("chrome-for-testing", "Google/ChromeForTesting", r"Software\Google\Chrome\NativeMessagingHosts"),
    "chromium": ("chromium", "Chromium", r"Software\Chromium\NativeMessagingHosts"),
    "edge": ("microsoft-edge", "Microsoft Edge", r"Software\Microsoft\Edge\NativeMessagingHosts"),
}

HLS_URI_RE = re.compile(r'(\b(?:[A-Z0-9-]*URI)=")([^"]+)(")')
HLS_IV_RE = re.compile(r"\bIV=([^,\s]+)", re.IGNORECASE)
HLS_BW_RE = re.compile(r"\bBANDWIDTH=(\d+)", re.IGNORECASE)
HLS_ATTR_RE = re.compile(r'\b([A-Z0-9-]+)=("[^"]*"|[^,\s]+)')
DASH_URI_RE = re.compile(
    r'(<BaseURL(?:\s[^>]*)?>)([^<]+)(</BaseURL>)|(\b(?:media|initialization|sourceURL|href)=["\'])([^"\']+)(["\'])'
)


def read_message(stream):
    length = stream.read(4)
    if len(length) != 4:
        raise ValueError("브라우저 요청을 읽지 못했습니다.")
    size = struct.unpack("=I", length)[0]
    if not 0 < size <= MAX_MESSAGE:
        raise ValueError("브라우저 요청의 크기가 올바르지 않습니다.")
    body = stream.read(size)
    if len(body) != size:
        raise ValueError("브라우저 요청이 중간에 끊겼습니다.")
    message = json.loads(body)
    if not isinstance(message, dict):
        raise ValueError("브라우저 요청 형식이 올바르지 않습니다.")
    return message


def send_message(stream, result):
    payload = json.dumps(result, ensure_ascii=False).encode("utf-8")
    stream.write(struct.pack("=I", len(payload)) + payload)
    stream.flush()


def http_url(value):
    if not isinstance(value, str) or len(value) > 16_384 or re.search(r"[\x00-\x20\x7f]", value):
        raise ValueError("재생 주소가 올바르지 않습니다.")
    url = urlsplit(value)
    if url.scheme not in ("http", "https") or not url.hostname or url.username is not None:
        raise ValueError("HTTP 또는 HTTPS 재생 주소만 저장할 수 있습니다.")
    return url


def load_cookies(jar, url, cookies):
    jar.set_policy(DefaultCookiePolicy(strict_ns_domain=DefaultCookiePolicy.DomainStrictNonDomain))
    hostname = url.hostname.lower()
    for saved in cookies if isinstance(cookies, list) else []:
        if not isinstance(saved, dict) or saved.get("partitionKey"):
            continue
        domain = str(saved.get("domain", "")).lower()
        bare_domain = domain.lstrip(".")
        host_only = bool(saved.get("hostOnly"))
        if not bare_domain or (hostname != bare_domain and (host_only or not hostname.endswith("." + bare_domain))):
            continue
        name, value, path = (str(saved.get(field, "")) for field in ("name", "value", "path"))
        if (not re.fullmatch(r"[!#$%&'*+.^_\x60|~0-9A-Za-z-]+", name)
                or re.search(r"[\x00-\x20\x7f;]", value)
                or not path.startswith("/") or re.search(r"[\x00-\x1f\x7f;]", path)):
            continue
        expires = saved.get("expirationDate")
        jar.set_cookie(Cookie(
            version=0, name=name, value=value, port=None, port_specified=False,
            domain=domain, domain_specified=not host_only, domain_initial_dot=domain.startswith("."),
            path=path, path_specified=True, secure=bool(saved.get("secure")),
            expires=int(expires) if isinstance(expires, (int, float)) else None,
            discard=not expires, comment=None, comment_url=None, rest={}, rfc2109=False,
        ))


def request_headers(message, target):
    headers = {}
    agent = message.get("user_agent")
    if isinstance(agent, str) and agent and len(agent) <= 1024 and not re.search(r"[\r\n\x00]", agent):
        headers["User-Agent"] = agent
    try:
        referrer = http_url(message.get("referrer"))._replace(fragment="")
    except ValueError:
        return headers
    if referrer.scheme == "https" and target.scheme == "http":
        return headers
    if (referrer.scheme, referrer.netloc) != (target.scheme, target.netloc):
        referrer = referrer._replace(path="/", query="")
    headers["Referer"] = referrer.geturl()
    return headers


def _normalize_iv(raw):
    if not raw:
        return ""
    cleaned = str(raw).strip().lower()
    if cleaned.startswith("0x"):
        cleaned = cleaned[2:]
    if not cleaned or len(cleaned) > 32 or not re.fullmatch(r"[0-9a-f]+", cleaned):
        return ""
    return cleaned.zfill(32)


def _origin_and_path(url_str):
    try:
        u = http_url(url_str)
    except ValueError:
        return ""
    return f"{u.scheme.lower()}://{u.netloc.lower()}{u.path or '/'}"


def _canonical_key_uri(url_str):
    try:
        u = http_url(url_str)
    except ValueError:
        return ""
    if not u.query:
        return ""
    kept = [(k, v) for k, v in parse_qsl(u.query, keep_blank_values=True) if k.lower() not in VOLATILE_KEY_PARAMS]
    if not kept:
        return ""
    kept.sort()
    return f"{u.scheme.lower()}://{u.netloc.lower()}{u.path or '/'}?{urlencode(kept)}"


def _parse_hls_attrs(line):
    attrs = {}
    colon = line.find(":")
    if colon < 0:
        return attrs
    for m in HLS_ATTR_RE.finditer(line[colon + 1:]):
        val = m.group(2)
        if len(val) >= 2 and val[0] == '"' and val[-1] == '"':
            val = val[1:-1]
        attrs[m.group(1).upper()] = val
    return attrs


def _retry_delay(attempt, retry_after=None):
    base = ATTEMPT_BACKOFFS[min(attempt - 1, len(ATTEMPT_BACKOFFS) - 1)]
    if retry_after:
        try:
            ra = float(str(retry_after).strip())
            if ra > 0:
                return min(8.0, max(base, ra))
        except ValueError:
            pass
    return base + random.uniform(0.0, 0.2)


def _classify(url_str, content_type=""):
    path = urlsplit(url_str).path.lower()
    ext = path.rsplit(".", 1)[-1] if "." in path else ""
    mime = (content_type or "").split(";", 1)[0].strip().lower()
    if mime in ("text/html", "application/xhtml+xml") or mime.startswith("image/"):
        return ""
    if ext in ("m3u8", "m3u") or mime.endswith("mpegurl"):
        return "HLS"
    if ext == "mpd" or mime == "application/dash+xml":
        return "DASH"
    return ""


class _ConnectionPool:
    MAX_PER_HOST = 24
    MAX_IDLE_SEC = 45.0

    def __init__(self):
        self._lock = threading.Lock()
        self._pools = {}
        self._ssl_ctx = ssl.create_default_context()
        self._closed = False

    def acquire(self, scheme, host, port, timeout, force_fresh=False):
        key = (scheme, host.lower(), port)
        if not force_fresh and not self._closed:
            with self._lock:
                q = self._pools.get(key)
            if q is not None:
                now = time.monotonic()
                while True:
                    try:
                        conn, ts = q.get_nowait()
                    except queue.Empty:
                        break
                    if now - ts > self.MAX_IDLE_SEC or conn.sock is None:
                        try:
                            conn.close()
                        except Exception:
                            pass
                        continue
                    conn.timeout = timeout
                    try:
                        conn.sock.settimeout(timeout)
                        return conn, key, True
                    except OSError:
                        try:
                            conn.close()
                        except Exception:
                            pass
        if scheme == "https":
            conn = http.client.HTTPSConnection(host, port, timeout=timeout, context=self._ssl_ctx)
        else:
            conn = http.client.HTTPConnection(host, port, timeout=timeout)
        return conn, key, False

    def release(self, key, conn):
        if self._closed or conn is None or conn.sock is None:
            if conn is not None:
                try:
                    conn.close()
                except Exception:
                    pass
            return
        with self._lock:
            if self._closed:
                try:
                    conn.close()
                except Exception:
                    pass
                return
            q = self._pools.get(key)
            if q is None:
                q = queue.LifoQueue(maxsize=self.MAX_PER_HOST)
                self._pools[key] = q
        try:
            q.put_nowait((conn, time.monotonic()))
        except queue.Full:
            try:
                conn.close()
            except Exception:
                pass

    def close_all(self):
        with self._lock:
            self._closed = True
            queues = list(self._pools.values())
            self._pools.clear()
        for q in queues:
            while True:
                try:
                    conn, _ = q.get_nowait()
                except queue.Empty:
                    break
                try:
                    conn.close()
                except Exception:
                    pass


class MediaRelay:
    def __init__(self, message, target):
        self.message = message
        self.target = target
        self.secret = uuid4().hex
        self.selected_variant = str(message.get("selected_variant") or "")
        self.jar = CookieJar()
        load_cookies(self.jar, target, message.get("cookies"))
        self.pool = _ConnectionPool()

        self.captured_playlists = {}
        raw_playlists = message.get("captured_playlists")
        if isinstance(raw_playlists, dict):
            for k, v in raw_playlists.items():
                if isinstance(k, str) and isinstance(v, dict) and isinstance(v.get("body"), str):
                    if len(v["body"]) <= MAX_PLAYLIST_BYTES:
                        self.captured_playlists[k] = v

        self.keys_by_uri = {}
        self.keys_by_canonical = {}
        self.keys_by_iv = {}
        self.keys_by_path = {}
        self.fallback_key = None
        raw_keys = message.get("captured_keys")
        if isinstance(raw_keys, dict):
            self._decode_key_map(raw_keys.get("by_uri"), self.keys_by_uri)
            for uri_k, raw_v in self.keys_by_uri.items():
                canon = _canonical_key_uri(uri_k)
                if canon:
                    self.keys_by_canonical[canon] = raw_v
            self._decode_key_map(raw_keys.get("by_iv"), self.keys_by_iv, normalize_iv=True)
            self._decode_key_map(raw_keys.get("by_path"), self.keys_by_path)
            fb = raw_keys.get("fallback")
            if isinstance(fb, str) and fb:
                try:
                    decoded = base64.b64decode(fb)
                    if len(decoded) == 16:
                        self.fallback_key = decoded
                except ValueError:
                    pass

        self.inline_keys = {}
        self.segment_aliases = {}
        self.expected_key_urls = set()
        self._key_seq = 0
        self._seg_seq = 0
        self._playlist_seq = 0
        self._lock = threading.Lock()
        self.playlist_segments = {}
        self.playlist_cursors = {}
        self.segment_lookup = {}
        self.playlist_duration_sec = 0.0
        self.total_segments = 0
        self.completed_segments = 0
        self.expected_bytes = -1
        self.transferred_bytes = 0
        self.prefetch_cache = {}
        self.prefetch_sizes = {}
        self.cached_bytes = 0
        self.prefetcher = ThreadPoolExecutor(max_workers=PREFETCH_THREADS)
        self.closed = False
        self.failure = ""
        self.server = None
        self.thread = None

    @staticmethod
    def _decode_key_map(src, dst, normalize_iv=False):
        if not isinstance(src, dict):
            return
        for k, v in src.items():
            if not isinstance(k, str) or not isinstance(v, str):
                continue
            try:
                raw = base64.b64decode(v)
            except ValueError:
                continue
            if len(raw) == 16:
                dst[_normalize_iv(k) if normalize_iv else k] = raw

    def __enter__(self):
        relay = self

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def do_GET(self):
                relay._handle(self, "GET")

            def do_HEAD(self):
                relay._handle(self, "HEAD")

            def log_message(self, format, *args):
                pass

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        return self

    def __exit__(self, *_exc):
        self.closed = True
        with self._lock:
            for fut in self.prefetch_cache.values():
                fut.cancel()
            self.prefetch_cache.clear()
            self.prefetch_sizes.clear()
            self.cached_bytes = 0
        self.prefetcher.shutdown(wait=False, cancel_futures=True)
        self.pool.close_all()
        if self.server:
            self.server.shutdown()
            self.server.server_close()
        if self.thread:
            self.thread.join(timeout=3)

    def local_url(self, target_url):
        u = http_url(target_url)
        origin = f"{u.scheme}://{u.netloc}"
        enc = base64.urlsafe_b64encode(origin.encode("utf-8")).decode("ascii").rstrip("=")
        path = u.path or "/"
        query = f"?{u.query}" if u.query else ""
        return f"http://127.0.0.1:{self.server.server_port}/{self.secret}/{enc}{path}{query}"

    def _local_segment_url(self, target_url):
        u = http_url(target_url)
        path = (u.path or "").lower()
        ext = path.rsplit(".", 1)[-1] if "." in path.rsplit("/", 1)[-1] else ""
        if ext in STANDARD_HLS_EXTS:
            return self.local_url(target_url)
        with self._lock:
            self._seg_seq += 1
            sid = f"s{self._seg_seq}.ts"
            self.segment_aliases[sid] = u.geturl()
        return f"http://127.0.0.1:{self.server.server_port}/{self.secret}/__seg__/{sid}"

    def _local_key_url(self, key_bytes):
        with self._lock:
            self._key_seq += 1
            kid = f"k{self._key_seq}"
            self.inline_keys[kid] = key_bytes
        return f"http://127.0.0.1:{self.server.server_port}/{self.secret}/__key__/{kid}"

    def _find_key(self, key_url, iv_raw, allow_fallback=True):
        if key_url and key_url in self.keys_by_uri:
            return self.keys_by_uri[key_url]
        iv = _normalize_iv(iv_raw)
        if iv and iv in self.keys_by_iv:
            return self.keys_by_iv[iv]
        if key_url:
            canon = _canonical_key_uri(key_url)
            if canon and canon in self.keys_by_canonical:
                return self.keys_by_canonical[canon]
        if not allow_fallback:
            return None
        if key_url:
            op = _origin_and_path(key_url)
            if op in self.keys_by_path:
                return self.keys_by_path[op]
        return self.fallback_key

    def _upstream_url(self, raw_path):
        seg_prefix = f"/{self.secret}/__seg__/"
        if raw_path.startswith(seg_prefix):
            sid = raw_path[len(seg_prefix):].split("?", 1)[0]
            return self.segment_aliases.get(sid)
        parts = raw_path.split("/", 3)
        if len(parts) != 4 or parts[1] != self.secret:
            return None
        enc = parts[2] + "=" * (-len(parts[2]) % 4)
        try:
            origin = base64.urlsafe_b64decode(enc.encode("ascii")).decode("utf-8")
            return http_url(f"{origin}/{parts[3]}").geturl()
        except (ValueError, UnicodeDecodeError):
            return None

    def _build_headers(self, upstream_url, range_hdr="", keep_alive=True):
        u = http_url(upstream_url)
        hdrs = request_headers(self.message, u)
        hdrs["Accept-Encoding"] = "identity"
        hdrs["Connection"] = "keep-alive" if keep_alive else "close"
        ref = hdrs.get("Referer")
        if ref:
            ru = urlsplit(ref)
            if ru.netloc.lower() != u.netloc.lower():
                hdrs["Origin"] = f"{ru.scheme}://{ru.netloc}"
        if range_hdr and re.fullmatch(r"bytes=[0-9]+-[0-9]*", range_hdr):
            if not _classify(upstream_url):
                hdrs["Range"] = range_hdr
        cookie_req = Request(upstream_url)
        self.jar.add_cookie_header(cookie_req)
        cookie_hdr = cookie_req.get_header("Cookie")
        if cookie_hdr:
            hdrs["Cookie"] = cookie_hdr
        return hdrs

    def _open_upstream(self, upstream_url, method, range_hdr="", timeout=15, force_fresh=False):
        u = http_url(upstream_url)
        scheme = u.scheme.lower()
        host = u.hostname
        port = u.port or (443 if scheme == "https" else 80)
        target_path = (u.path or "/") + (f"?{u.query}" if u.query else "")
        headers = self._build_headers(upstream_url, range_hdr, keep_alive=not self.closed)

        for try_fresh in (False, True):
            use_fresh = force_fresh or try_fresh
            conn, key, reused = self.pool.acquire(scheme, host, port, timeout, force_fresh=use_fresh)
            try:
                conn.request(method, target_path, headers=headers)
                resp = conn.getresponse()
                return conn, resp, key
            except (http.client.HTTPException, OSError, TimeoutError):
                try:
                    conn.close()
                except Exception:
                    pass
                if reused and not try_fresh and not self.closed:
                    continue
                raise

    @staticmethod
    def _drain_and_finish(pool, key, conn, resp, limit=65536):
        try:
            if resp is not None and not resp.isclosed():
                cl = resp.getheader("Content-Length")
                if cl and cl.isdigit() and int(cl) <= limit:
                    resp.read()
                elif not cl:
                    resp.read(limit)
                else:
                    conn.close()
                    return
            if resp is not None and not resp.will_close and resp.isclosed():
                pool.release(key, conn)
            else:
                conn.close()
        except Exception:
            try:
                conn.close()
            except Exception:
                pass

    def _schedule_prefetch(self, pid, from_idx):
        if self.closed:
            return
        with self._lock:
            order = self.playlist_segments.get(pid)
            if not order:
                return
            cursor = max(self.playlist_cursors.get(pid, 0), from_idx)
            self.playlist_cursors[pid] = cursor
            stale = []
            for u in list(self.prefetch_cache):
                loc = self.segment_lookup.get(u)
                if loc is not None and loc[0] == pid and loc[1] < cursor - 1:
                    stale.append(u)
            for u in stale:
                fut = self.prefetch_cache.pop(u, None)
                sz = self.prefetch_sizes.pop(u, 0)
                if sz:
                    self.cached_bytes = max(0, self.cached_bytes - sz)
                if fut:
                    fut.cancel()
            end = min(len(order), cursor + PREFETCH_AHEAD)
            min_end = min(len(order), cursor + MIN_PREFETCH_AHEAD)
            for i in range(max(0, cursor), end):
                if self.closed:
                    break
                if i >= min_end and self.cached_bytes >= MAX_PREFETCH_CACHE_BYTES:
                    break
                seg = order[i]
                if seg not in self.prefetch_cache:
                    self.prefetch_cache[seg] = self.prefetcher.submit(self._fetch_buffered_cached, pid, seg)

    def _fetch_buffered_cached(self, pid, upstream_url):
        result = self._fetch_buffered(upstream_url, force_fresh=False)
        if result and "body" in result and not self.closed:
            size = len(result["body"])
            with self._lock:
                if upstream_url in self.prefetch_cache:
                    self.prefetch_sizes[upstream_url] = size
                    self.cached_bytes += size
        if not self.closed and pid is not None:
            with self._lock:
                cursor = self.playlist_cursors.get(pid, 0)
            self._schedule_prefetch(pid, cursor)
        return result

    def _fetch_buffered(self, upstream_url, force_fresh=False):
        for attempt in range(MAX_ATTEMPTS):
            if self.closed:
                return None
            if attempt > 0:
                time.sleep(_retry_delay(attempt))
            timeout = ATTEMPT_TIMEOUTS[min(attempt, len(ATTEMPT_TIMEOUTS) - 1)]
            conn = None
            resp = None
            key = None
            try:
                conn, resp, key = self._open_upstream(
                    upstream_url, "GET", timeout=timeout, force_fresh=(force_fresh or attempt > 0),
                )
                code = resp.status
                loc = resp.getheader("Location")
                if 300 <= code < 400 and loc:
                    self._drain_and_finish(self.pool, key, conn, resp)
                    return {"redirect": urljoin(upstream_url, loc)}
                if code in RETRYABLE_STATUSES:
                    retry_after = resp.getheader("Retry-After") if code == 429 else None
                    self._drain_and_finish(self.pool, key, conn, resp)
                    if attempt + 1 < MAX_ATTEMPTS:
                        if retry_after:
                            time.sleep(_retry_delay(attempt + 1, retry_after))
                        continue
                    return {"code": code}
                if code >= 400:
                    self._drain_and_finish(self.pool, key, conn, resp)
                    return {"code": code}
                expected = resp.getheader("Content-Length")
                expected_len = int(expected) if expected and expected.isdigit() else -1
                if expected_len > MAX_PREFETCH_BYTES:
                    conn.close()
                    return None
                chunks = []
                total = 0
                truncated = False
                while not self.closed:
                    buf = resp.read(65536)
                    if not buf:
                        break
                    total += len(buf)
                    if total > MAX_PREFETCH_BYTES:
                        conn.close()
                        return None
                    chunks.append(buf)
                if self.closed:
                    conn.close()
                    return None
                if expected_len >= 0 and total != expected_len:
                    truncated = True
                if truncated:
                    conn.close()
                    continue
                ct = resp.getheader("Content-Type") or "application/octet-stream"
                if resp.will_close:
                    conn.close()
                else:
                    self.pool.release(key, conn)
                return {
                    "code": code,
                    "content_type": ct,
                    "body": b"".join(chunks),
                }
            except (http.client.HTTPException, OSError, TimeoutError):
                if conn is not None:
                    try:
                        conn.close()
                    except Exception:
                        pass
                continue
        return None

    def _await_prefetched(self, upstream, fut):
        try:
            return fut.result(timeout=HEDGE_WAIT_SEC)
        except FutureTimeoutError:
            if self.closed:
                return None
            hedge = self.prefetcher.submit(self._fetch_buffered, upstream, True)
            pending = {fut, hedge}
            deadline = time.monotonic() + 72.0
            while pending and not self.closed:
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    break
                done, pending = wait_futures(pending, timeout=remaining, return_when=FIRST_COMPLETED)
                if not done:
                    break
                for finished in done:
                    try:
                        res = finished.result()
                    except Exception:
                        res = None
                    if res is not None:
                        for other in pending:
                            other.cancel()
                        return res
            for other in pending:
                other.cancel()
            return None
        except Exception:
            return None

    def _set_http_failure(self, code):
        if code in (401, 403, 451):
            self.failure = "미디어 서버에서 접근을 거부했습니다. 현재 탭에서 영상이 재생되는지 확인해 주세요."
        elif code in (404, 410):
            self.failure = "재생 주소가 만료되었거나 사라졌습니다. 페이지에서 영상을 다시 재생해 주세요."
        else:
            self.failure = f"미디어 서버 응답 · HTTP {code}"

    def _send_bytes(self, handler, code, content_type, data, method, extra_headers=None):
        handler.send_response(code)
        handler.send_header("Content-Type", content_type or "application/octet-stream")
        handler.send_header("Content-Length", str(len(data)))
        if extra_headers:
            for k, v in extra_headers.items():
                handler.send_header(k, v)
        handler.send_header("Connection", "close")
        handler.end_headers()
        if method == "GET" and data:
            handler.wfile.write(data)

    def _serve_prefetched(self, handler, method, prefetched, count_segment=True):
        if "redirect" in prefetched:
            try:
                loc = self.local_url(prefetched["redirect"])
            except ValueError:
                self._send_bytes(handler, 502, "text/plain", b"", method)
                return True
            self._send_bytes(handler, 302, "text/plain", b"", method, {"Location": loc})
            return True
        if prefetched.get("code", 0) >= 400:
            self._set_http_failure(prefetched["code"])
            self._send_bytes(handler, prefetched["code"], "text/plain", b"", method)
            return True
        if "body" in prefetched:
            self._send_bytes(handler, prefetched["code"], prefetched["content_type"], prefetched["body"], method)
            if count_segment:
                with self._lock:
                    self.completed_segments += 1
            return True
        return False

    def _handle(self, handler, method):
        key_prefix = f"/{self.secret}/__key__/"
        if handler.path.startswith(key_prefix):
            kid = handler.path[len(key_prefix):]
            key_bytes = self.inline_keys.get(kid)
            if not key_bytes:
                self._send_bytes(handler, 404, "text/plain", b"", method)
                return
            self._send_bytes(handler, 200, "application/octet-stream", key_bytes, method)
            return

        upstream = self._upstream_url(handler.path)
        if not upstream:
            self._send_bytes(handler, 404, "text/plain", b"", method)
            return

        captured = self.captured_playlists.get(upstream)
        if captured is not None:
            data = self._rewrite_playlist(captured["body"], upstream, captured.get("kind") or "HLS")
            if data is None:
                self._send_bytes(handler, 422, "text/plain", b"", method)
                return
            ct = captured.get("content_type") or (
                "application/dash+xml" if captured.get("kind") == "DASH" else "application/vnd.apple.mpegurl"
            )
            self._send_bytes(handler, 200, ct, data, method)
            return

        range_hdr = (handler.headers.get("Range") or "").strip()
        seg_loc = self.segment_lookup.get(upstream)
        if method == "GET" and range_hdr in ("", "bytes=0-"):
            if seg_loc is not None:
                pid, pos = seg_loc
                with self._lock:
                    fut = self.prefetch_cache.pop(upstream, None)
                    sz = self.prefetch_sizes.pop(upstream, 0)
                    if sz:
                        self.cached_bytes = max(0, self.cached_bytes - sz)
                self._schedule_prefetch(pid, pos + 1)
                if fut is not None:
                    prefetched = self._await_prefetched(upstream, fut)
                    if prefetched and self._serve_prefetched(handler, method, prefetched, count_segment=True):
                        return
                # Segment fallback: always buffer & verify full body before responding
                buffered = self._fetch_buffered(upstream, force_fresh=True)
                if buffered and self._serve_prefetched(handler, method, buffered, count_segment=True):
                    return
                if not self.closed:
                    self.failure = "미디어 서버에 연결하지 못했습니다. 현재 탭에서 영상이 열리는지 확인해 주세요."
                    self._send_bytes(handler, 502, "text/plain", b"", method)
                return
            else:
                with self._lock:
                    fut = self.prefetch_cache.pop(upstream, None)
                    sz = self.prefetch_sizes.pop(upstream, 0)
                    if sz:
                        self.cached_bytes = max(0, self.cached_bytes - sz)
                if fut is not None:
                    prefetched = self._await_prefetched(upstream, fut)
                    if prefetched and self._serve_prefetched(handler, method, prefetched, count_segment=False):
                        return

        last_err = None
        last_code = 0
        for attempt in range(MAX_ATTEMPTS):
            if self.closed:
                return
            if attempt > 0:
                time.sleep(_retry_delay(attempt))
            timeout = ATTEMPT_TIMEOUTS[min(attempt, len(ATTEMPT_TIMEOUTS) - 1)]
            conn = None
            resp = None
            key = None
            try:
                conn, resp, key = self._open_upstream(
                    upstream, method, range_hdr=range_hdr, timeout=timeout, force_fresh=(attempt > 0),
                )
                code = resp.status
                loc = resp.getheader("Location")
                if 300 <= code < 400 and loc:
                    self._drain_and_finish(self.pool, key, conn, resp)
                    dest = urljoin(upstream, loc)
                    try:
                        local_dest = self.local_url(dest)
                    except ValueError:
                        self._send_bytes(handler, 502, "text/plain", b"", method)
                        return
                    self._send_bytes(handler, 302, "text/plain", b"", method, {"Location": local_dest})
                    return
                if code in RETRYABLE_STATUSES and attempt + 1 < MAX_ATTEMPTS:
                    retry_after = resp.getheader("Retry-After") if code == 429 else None
                    last_code = code
                    self._drain_and_finish(self.pool, key, conn, resp)
                    if retry_after:
                        time.sleep(_retry_delay(attempt + 1, retry_after))
                    continue
                if code >= 400:
                    self._drain_and_finish(self.pool, key, conn, resp)
                    self._set_http_failure(code)
                    self._send_bytes(handler, code, "text/plain", b"", method)
                    return

                ct = resp.getheader("Content-Type") or "application/octet-stream"
                kind = _classify(upstream, ct)
                if method == "HEAD":
                    cl = resp.getheader("Content-Length")
                    self._drain_and_finish(self.pool, key, conn, resp)
                    extra = {"Content-Length": cl} if cl else {}
                    handler.send_response(code)
                    handler.send_header("Content-Type", ct)
                    for k, v in extra.items():
                        handler.send_header(k, v)
                    handler.send_header("Connection", "close")
                    handler.end_headers()
                    return
                if kind in ("HLS", "DASH"):
                    raw = resp.read(MAX_PLAYLIST_BYTES + 1)
                    if len(raw) > MAX_PLAYLIST_BYTES:
                        conn.close()
                        self.failure = "재생 목록이 처리할 수 있는 크기를 초과했습니다."
                        self._send_bytes(handler, 422, "text/plain", b"", method)
                        return
                    if resp.will_close:
                        conn.close()
                    else:
                        self.pool.release(key, conn)
                    data = self._rewrite_playlist(raw.decode("utf-8", errors="replace"), upstream, kind)
                    if data is None:
                        self._send_bytes(handler, 422, "text/plain", b"", method)
                        return
                    self._send_bytes(handler, 200, ct, data, method)
                    return
                if upstream in self.expected_key_urls:
                    key_raw = resp.read(33)
                    if resp.will_close or len(key_raw) > 16:
                        conn.close()
                    else:
                        self.pool.release(key, conn)
                    if len(key_raw) != 16:
                        self.failure = "스트림의 구간 암호화 키를 확보하지 못했습니다. 영상을 구간별로 재생한 뒤 다시 시도해 주세요."
                        self._send_bytes(handler, 422, "text/plain", b"", method)
                        return
                    self._send_bytes(handler, 200, "application/octet-stream", key_raw, method)
                    return

                cl = resp.getheader("Content-Length")
                expected_len = int(cl) if cl and cl.isdigit() else -1
                if 0 <= expected_len <= MAX_PREFETCH_BYTES:
                    chunks = []
                    total = 0
                    while not self.closed:
                        buf = resp.read(65536)
                        if not buf:
                            break
                        total += len(buf)
                        chunks.append(buf)
                    if self.closed:
                        conn.close()
                        return
                    if total != expected_len:
                        conn.close()
                        last_err = OSError("Incomplete upstream body")
                        continue
                    if resp.will_close:
                        conn.close()
                    else:
                        self.pool.release(key, conn)
                    body = b"".join(chunks)
                    if expected_len > 0 and self.expected_bytes < 0 and not range_hdr:
                        self.expected_bytes = expected_len
                    cr = resp.getheader("Content-Range")
                    extra = {"Content-Range": cr} if cr else None
                    self._send_bytes(handler, code, ct, body, method, extra)
                    with self._lock:
                        self.transferred_bytes += len(body)
                    return

                # Large streamed file (e.g. progressive MP4): send headers once and resume via Range on drop
                if cl and cl.isdigit() and self.expected_bytes < 0 and not range_hdr:
                    self.expected_bytes = int(cl)
                cr = resp.getheader("Content-Range")
                accept_ranges = (resp.getheader("Accept-Ranges") or "").lower()
                can_resume = (expected_len > 0) and (accept_ranges == "bytes" or code == 206)
                base_offset = 0
                if cr:
                    cm = re.match(r"bytes\s+(\d+)-", cr, re.IGNORECASE)
                    if cm:
                        base_offset = int(cm.group(1))
                elif range_hdr:
                    rm = re.match(r"bytes=(\d+)-", range_hdr)
                    if rm:
                        base_offset = int(rm.group(1))

                handler.send_response(code)
                handler.send_header("Content-Type", ct)
                if cl:
                    handler.send_header("Content-Length", cl)
                if cr:
                    handler.send_header("Content-Range", cr)
                handler.send_header("Connection", "close")
                handler.end_headers()

                bytes_sent = 0
                resumes = 0
                cur_conn, cur_resp, cur_key = conn, resp, key
                conn = resp = key = None
                while not self.closed:
                    try:
                        while not self.closed:
                            chunk = cur_resp.read(131072)
                            if not chunk:
                                break
                            handler.wfile.write(chunk)
                            bytes_sent += len(chunk)
                            with self._lock:
                                self.transferred_bytes += len(chunk)
                        if self.closed or expected_len < 0 or bytes_sent >= expected_len:
                            if cur_resp is not None and not cur_resp.will_close and not self.closed:
                                self.pool.release(cur_key, cur_conn)
                            elif cur_conn is not None:
                                cur_conn.close()
                            return
                        if cur_conn is not None:
                            cur_conn.close()
                    except (http.client.HTTPException, TimeoutError) as stream_err:
                        if cur_conn is not None:
                            try:
                                cur_conn.close()
                            except Exception:
                                pass
                        last_err = stream_err
                    except OSError:
                        # Local client (FFmpeg) closed or upstream socket broke
                        if cur_conn is not None:
                            try:
                                cur_conn.close()
                            except Exception:
                                pass
                        if not can_resume or resumes >= 4:
                            return
                    if not can_resume or resumes >= 4 or self.closed:
                        return
                    resumes += 1
                    time.sleep(_retry_delay(resumes))
                    resume_range = f"bytes={base_offset + bytes_sent}-{base_offset + expected_len - 1}"
                    try:
                        cur_conn, cur_resp, cur_key = self._open_upstream(
                            upstream, "GET", range_hdr=resume_range, timeout=25, force_fresh=True,
                        )
                        if cur_resp.status != 206:
                            cur_conn.close()
                            return
                    except (http.client.HTTPException, OSError, TimeoutError):
                        if cur_conn is not None:
                            try:
                                cur_conn.close()
                            except Exception:
                                pass
                        return
                return
            except (http.client.HTTPException, OSError, TimeoutError) as err:
                if conn is not None:
                    try:
                        conn.close()
                    except Exception:
                        pass
                last_err = err
                continue

        if last_err is not None:
            self.failure = "미디어 서버에 연결하지 못했습니다. 현재 탭에서 영상이 열리는지 확인해 주세요."
            self._send_bytes(handler, 502, "text/plain", b"", method)
        else:
            self._set_http_failure(last_code or 502)
            self._send_bytes(handler, last_code or 502, "text/plain", b"", method)

    def _narrow_master(self, lines, upstream):
        variants = []
        i = 0
        while i < len(lines):
            line = lines[i]
            if line.startswith("#EXT-X-STREAM-INF:"):
                nxt = i + 1
                while nxt < len(lines) and not lines[nxt].strip():
                    nxt += 1
                if nxt < len(lines) and not lines[nxt].startswith("#"):
                    resolved = urljoin(upstream, lines[nxt].strip())
                    m = HLS_BW_RE.search(line)
                    bw = int(m.group(1)) if m else 0
                    variants.append((i, nxt, line, lines[nxt], resolved, bw))
                    i = nxt + 1
                    continue
            i += 1

        if not variants:
            return lines

        chosen = None
        if self.selected_variant:
            for v in variants:
                if v[4] == self.selected_variant:
                    chosen = v
                    break
        if chosen is None:
            if len(variants) < 2:
                return lines
            chosen = max(variants, key=lambda v: v[5])

        chosen_attrs = _parse_hls_attrs(chosen[2])
        want_audio = chosen_attrs.get("AUDIO", "")
        want_video = chosen_attrs.get("VIDEO", "")
        want_subs = chosen_attrs.get("SUBTITLES", "")

        out = []
        i = 0
        while i < len(lines):
            line = lines[i]
            if line.startswith("#EXT-X-STREAM-INF:"):
                nxt = i + 1
                while nxt < len(lines) and not lines[nxt].strip():
                    nxt += 1
                if nxt < len(lines) and not lines[nxt].startswith("#"):
                    if i == chosen[0]:
                        out.append(chosen[2])
                        out.append(chosen[3])
                    i = nxt + 1
                    continue
            elif line.startswith("#EXT-X-MEDIA:"):
                ma = _parse_hls_attrs(line)
                mtype = ma.get("TYPE", "").upper()
                gid = ma.get("GROUP-ID", "")
                if mtype == "AUDIO" and want_audio and gid != want_audio:
                    i += 1
                    continue
                if mtype == "VIDEO" and want_video and gid != want_video:
                    i += 1
                    continue
                if mtype == "SUBTITLES" and want_subs and gid != want_subs:
                    i += 1
                    continue
                out.append(line)
                i += 1
                continue
            out.append(line)
            i += 1
        return out

    def _rewrite_hls_key(self, line, upstream, allow_fallback=True):
        iv_match = HLS_IV_RE.search(line)
        iv = iv_match.group(1) if iv_match else ""

        def repl(m):
            raw = m.group(2).strip()
            resolved = urljoin(upstream, raw)
            key_bytes = self._find_key(resolved, iv, allow_fallback=allow_fallback)
            if key_bytes:
                return m.group(1) + self._local_key_url(key_bytes) + m.group(3)
            self.expected_key_urls.add(resolved)
            try:
                return m.group(1) + self.local_url(resolved) + m.group(3)
            except ValueError:
                return m.group(0)

        return HLS_URI_RE.sub(repl, line)

    def _rewrite_playlist(self, text, upstream, kind):
        if kind == "HLS":
            if not text.lstrip().startswith("#EXTM3U"):
                self.failure = "미디어 서버가 HLS 재생 목록을 보내지 않았습니다."
                return None
            lines = self._narrow_master(text.splitlines(), upstream)
            is_master = any(l.startswith("#EXT-X-STREAM-INF:") for l in lines)
            distinct_keys = set()
            for l in lines:
                if l.startswith("#EXT-X-KEY:") and "METHOD=NONE" not in l.upper():
                    km = HLS_URI_RE.search(l)
                    if km:
                        distinct_keys.add(urljoin(upstream, km.group(2).strip()))
            allow_fallback = len(distinct_keys) <= 1
            segments = [] if not is_master else None
            map_uris = [] if not is_master else None
            out = []
            for line in lines:
                if line.startswith("#EXT-X-KEY:"):
                    upper = line.upper()
                    if "METHOD=SAMPLE-AES" in upper or ("KEYFORMAT=" in upper and 'KEYFORMAT="IDENTITY"' not in upper):
                        self.failure = "복사 방지로 보호되는 스트림입니다."
                        return None
                    out.append(self._rewrite_hls_key(line, upstream, allow_fallback=allow_fallback))
                elif line.startswith("#"):
                    is_map = line.startswith("#EXT-X-MAP:")
                    def repl_tag(m):
                        try:
                            resolved = urljoin(upstream, m.group(2).strip())
                            if is_map and map_uris is not None:
                                map_uris.append(resolved)
                            return m.group(1) + self.local_url(resolved) + m.group(3)
                        except ValueError:
                            return m.group(0)
                    out.append(HLS_URI_RE.sub(repl_tag, line))
                elif line.strip():
                    resolved = urljoin(upstream, line.strip())
                    try:
                        rewritten = self._local_segment_url(resolved) if segments is not None else self.local_url(resolved)
                        if segments is not None:
                            segments.append(resolved)
                        out.append(rewritten)
                    except ValueError:
                        out.append(line)
                else:
                    out.append(line)
            if map_uris:
                with self._lock:
                    for mu in map_uris:
                        if mu not in self.prefetch_cache and not self.closed:
                            self.prefetch_cache[mu] = self.prefetcher.submit(self._fetch_buffered_cached, None, mu)
            if segments:
                dur = 0.0
                for raw_line in text.splitlines():
                    m = re.match(r"^#EXTINF:([0-9.]+)", raw_line.strip(), re.IGNORECASE)
                    if m:
                        try:
                            dur += float(m.group(1))
                        except ValueError:
                            pass
                with self._lock:
                    if dur > self.playlist_duration_sec:
                        self.playlist_duration_sec = dur
                    self._playlist_seq += 1
                    pid = self._playlist_seq
                    self.playlist_segments[pid] = segments
                    self.playlist_cursors[pid] = 0
                    self.total_segments += len(segments)
                    for idx, seg in enumerate(segments):
                        self.segment_lookup.setdefault(seg, (pid, idx))
                self._schedule_prefetch(pid, 0)
            return ("\n".join(out) + "\n").encode("utf-8")

        if "<!DOCTYPE" in text or "<ContentProtection" in text:
            self.failure = "복사 방지로 보호되거나 지원하지 않는 재생 목록입니다."
            return None

        def repl_dash(m):
            prefix = m.group(1) if m.group(1) is not None else m.group(4)
            raw = m.group(2) if m.group(1) is not None else m.group(5)
            suffix = m.group(3) if m.group(1) is not None else m.group(6)
            val = raw.replace("&amp;", "&").strip()
            if not (val.startswith("/") or val.lower().startswith(("http:", "https:"))):
                return m.group(0)
            try:
                loc = self.local_url(urljoin(upstream, val)).replace("&", "&amp;")
                return prefix + loc + suffix
            except ValueError:
                return m.group(0)

        return DASH_URI_RE.sub(repl_dash, text).encode("utf-8")


def _ffmpeg_error(stderr_text):
    lower = (stderr_text or "").lower()
    if any(t in lower for t in ("sample-aes", "drm", "protected")):
        return "복사 방지로 보호되는 스트림입니다."
    if any(f"http error {c}" in lower or f"server returned {c}" in lower for c in (401, 403, 451)):
        return "미디어 서버에서 접근을 거부했습니다. 현재 탭에서 영상이 재생되는지 확인해 주세요."
    if any(f"http error {c}" in lower or f"server returned {c}" in lower for c in (404, 410)):
        return "재생 주소가 만료되었거나 사라졌습니다. 페이지에서 영상을 다시 재생해 주세요."
    if any(t in lower for t in ("timed out", "connection reset", "tls")):
        return "미디어 서버에 연결하지 못했습니다. 현재 탭에서 영상이 열리는지 확인해 주세요."
    return "영상을 가져오거나 파일을 처리하지 못했습니다."


def download(message, output_dir, ffmpeg, ffprobe, on_progress=None, cancel_event=None):
    target = http_url(message.get("url"))._replace(fragment="")
    kind = str(message.get("kind") or "").upper() or _classify(target.geturl())
    known_duration = float(message.get("duration_sec") or 0)
    output_dir = Path(output_dir)
    output_dir.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix=".wvdl-", dir=output_dir) as work:
        temp_file = Path(work) / "media.mkv"
        with MediaRelay(message, target) as relay:
            local_addr = relay.local_url(target.geturl())
            cmd = [
                ffmpeg, "-nostdin", "-hide_banner", "-y", "-xerror", "-loglevel", "warning",
                "-nostats", "-progress", "pipe:1",
                "-protocol_whitelist", "http,tcp,crypto", "-rw_timeout", "90000000",
            ]
            if kind == "HLS":
                cmd.extend(["-allowed_extensions", "ALL"])
            cmd.extend([
                "-i", local_addr, "-map", "0:v:0?", "-map", "0:a:0?",
                "-c", "copy", "-map_metadata", "-1", "-f", "matroska", str(temp_file),
            ])
            proc = subprocess.Popen(
                cmd, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True,
            )
            stderr_chunks = []

            def read_stderr():
                if proc.stderr:
                    stderr_chunks.append(proc.stderr.read())

            err_thread = threading.Thread(target=read_stderr, daemon=True)
            err_thread.start()

            def watch_cancel():
                if cancel_event is None:
                    return
                cancel_event.wait()
                if proc.poll() is None:
                    try:
                        proc.terminate()
                    except OSError:
                        pass
                    relay.closed = True

            if cancel_event is not None:
                threading.Thread(target=watch_cancel, daemon=True).start()

            start_t = None
            last_emit = 0.0
            smoothed_eta = -1.0
            if proc.stdout:
                for line in proc.stdout:
                    if cancel_event is not None and cancel_event.is_set():
                        break
                    line = line.strip()
                    if not line.startswith("out_time_us="):
                        continue
                    try:
                        us = int(line.split("=", 1)[1])
                    except ValueError:
                        continue
                    if us < 0:
                        continue
                    now = time.monotonic()
                    if start_t is None:
                        start_t = now
                    if on_progress is None or now - last_emit < 0.7:
                        continue
                    last_emit = now
                    processed = us / 1_000_000.0
                    total = relay.playlist_duration_sec or known_duration
                    fraction = -1.0
                    if total > 0:
                        fraction = max(0.0, min(0.99, processed / total))
                    elif relay.total_segments > 0:
                        fraction = max(0.0, min(0.99, relay.completed_segments / relay.total_segments))
                    elif relay.expected_bytes > 0:
                        fraction = max(0.0, min(0.99, relay.transferred_bytes / relay.expected_bytes))
                    percent = int(round(fraction * 100.0)) if fraction >= 0 else -1
                    eta_sec = -1
                    elapsed = now - start_t
                    if fraction >= 0.015 and elapsed >= 2.0:
                        raw_eta = elapsed * (1.0 - fraction) / fraction
                        smoothed_eta = raw_eta if smoothed_eta < 0 else (smoothed_eta * 0.7 + raw_eta * 0.3)
                        eta_sec = max(1, int(round(smoothed_eta)))
                    on_progress({
                        "type": "progress",
                        "percent": percent,
                        "processed_sec": int(round(processed)),
                        "total_sec": int(round(total)) if total > 0 else 0,
                        "eta_sec": eta_sec,
                    })

            proc.wait()
            err_thread.join(timeout=3)
            if proc.stdout:
                proc.stdout.close()
            if proc.stderr:
                proc.stderr.close()
            if cancel_event is not None and cancel_event.is_set():
                raise ValueError("저장을 취소했습니다.")
            if proc.returncode != 0:
                raise ValueError(relay.failure or _ffmpeg_error("".join(stderr_chunks)))

        if not temp_file.is_file() or temp_file.stat().st_size == 0:
            raise ValueError("완성된 미디어 파일을 찾지 못했습니다.")

        probe = subprocess.run(
            [ffprobe, "-v", "error", "-show_entries", "stream=codec_type", "-of", "csv=p=0", str(temp_file)],
            stdin=subprocess.DEVNULL, capture_output=True, timeout=20, check=False,
        )
        streams = {line.strip() for line in probe.stdout.splitlines() if line.strip()}
        if probe.returncode or not ({b"video", b"audio"} & streams):
            raise ValueError("받은 응답에 재생할 수 있는 영상이나 음원이 없습니다.")

        has_video = b"video" in streams
        title = message.get("title")
        title = re.sub(r'[<>:"/\\|?*\x00-\x1f\x7f]', "_", title if isinstance(title, str) else "")
        title = title[:50].strip(" .") or "영상"
        ext = ".mkv" if has_video else ".mka"
        destination = output_dir / f"{title} - {uuid4().hex[:10]}{ext}"
        temp_file.replace(destination)
        return destination.name


def serve(args):
    write_lock = threading.Lock()
    cancel_event = threading.Event()

    def emit(payload):
        with write_lock:
            try:
                send_message(sys.stdout.buffer, payload)
            except OSError:
                cancel_event.set()

    try:
        message = read_message(sys.stdin.buffer)

        def watch_stdin():
            while not cancel_event.is_set():
                chunk = sys.stdin.buffer.read(1)
                if not chunk:
                    cancel_event.set()
                    return

        threading.Thread(target=watch_stdin, daemon=True).start()
        filename = download(
            message, args.output, args.ffmpeg, args.ffprobe,
            on_progress=emit, cancel_event=cancel_event,
        )
        result = {"type": "done", "ok": True, "filename": filename}
    except json.JSONDecodeError:
        result = {"type": "done", "ok": False, "error": "브라우저 요청 형식이 올바르지 않습니다."}
    except (ValueError, OverflowError) as error:
        result = {"type": "done", "ok": False, "error": str(error), "canceled": cancel_event.is_set()}
    except (OSError, subprocess.SubprocessError):
        result = {"type": "done", "ok": False, "error": "파일을 검사하거나 저장하지 못했습니다. 저장 폴더와 FFmpeg 설치를 확인해 주세요."}
    if not cancel_event.is_set():
        emit(result)


def browser_paths(browser, user_data_dir):
    if user_data_dir is not None:
        return user_data_dir.resolve() / "NativeMessagingHosts"
    linux_folder, mac_folder, _win_reg = BROWSER_FOLDERS[browser]
    if sys.platform == "darwin":
        root = Path.home() / "Library/Application Support" / mac_folder
    elif sys.platform.startswith("linux"):
        config = os.environ.get("CHROME_CONFIG_HOME") or os.environ.get("XDG_CONFIG_HOME") or Path.home() / ".config"
        root = Path(os.environ.get("CHROME_USER_DATA_DIR") or Path(config) / linux_folder)
    else:
        raise SystemExit("Windows에서는 레지스트리 등록 경로를 자동 사용합니다.")
    return root / "NativeMessagingHosts"


def install(args):
    if not EXTENSION_ID.fullmatch(args.extension_id):
        raise SystemExit("확장 프로그램 ID는 a~p로 이루어진 32자리 문자열입니다.")
    ffmpeg, ffprobe = shutil.which("ffmpeg"), shutil.which("ffprobe")
    if not ffmpeg or not ffprobe:
        raise SystemExit("FFmpeg와 ffprobe를 설치하고 현재 터미널 PATH에서 실행할 수 있게 해 주세요.")

    script_path = str(Path(__file__).resolve())
    output_path = str(args.output.resolve())

    if sys.platform == "win32":
        import winreg

        base_dir = Path(os.environ.get("LOCALAPPDATA") or Path.home()) / "WVdl" / "NativeMessagingHosts"
        base_dir.mkdir(parents=True, exist_ok=True)
        launcher = base_dir / f"{HOST}.bat"
        launcher.write_text(
            f'@echo off\r\n"{sys.executable}" "{script_path}" serve --output "{output_path}" --ffmpeg "{ffmpeg}" --ffprobe "{ffprobe}"\r\n',
            encoding="utf-8",
        )
        manifest_path = base_dir / f"{HOST}.json"
        manifest = {
            "name": HOST,
            "description": "WVdl media saver",
            "path": str(launcher.resolve()),
            "type": "stdio",
            "allowed_origins": [f"chrome-extension://{args.extension_id}/"],
        }
        manifest_path.write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
        reg_subkey = BROWSER_FOLDERS[args.browser][2] + "\\" + HOST
        with winreg.CreateKey(winreg.HKEY_CURRENT_USER, reg_subkey) as key:
            winreg.SetValueEx(key, "", 0, winreg.REG_SZ, str(manifest_path.resolve()))
        print(f"저장 도우미를 등록했습니다. 저장 위치는 {output_path}입니다.")
        return

    if sys.platform not in ("linux", "darwin"):
        raise SystemExit("지원하지 않는 운영체제입니다.")
    root = browser_paths(args.browser, args.user_data_dir)
    root.mkdir(parents=True, exist_ok=True)
    launcher = root / f"{HOST}.sh"
    command = [sys.executable, script_path, "serve", "--output", output_path, "--ffmpeg", ffmpeg, "--ffprobe", ffprobe]
    launcher.write_text("#!/bin/sh\nexec " + shlex.join(command) + "\n", encoding="utf-8")
    launcher.chmod(0o700)
    manifest = {
        "name": HOST,
        "description": "WVdl media saver",
        "path": str(launcher.resolve()),
        "type": "stdio",
        "allowed_origins": [f"chrome-extension://{args.extension_id}/"],
    }
    (root / f"{HOST}.json").write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    print(f"저장 도우미를 등록했습니다. 저장 위치는 {output_path}입니다.")


def main():
    parser = argparse.ArgumentParser(description="WVdl 저장 도우미")
    commands = parser.add_subparsers(dest="command", required=True)
    setup = commands.add_parser("install", help="브라우저에 저장 도우미 연결")
    setup.add_argument("--browser", choices=BROWSER_FOLDERS, required=True)
    setup.add_argument("--extension-id", required=True)
    setup.add_argument("--user-data-dir", type=Path)
    setup.add_argument("--output", type=Path, default=Path.home() / "Downloads" / "WVdl")
    host = commands.add_parser("serve")
    host.add_argument("--output", type=Path, required=True)
    host.add_argument("--ffmpeg", required=True)
    host.add_argument("--ffprobe", required=True)
    args = parser.parse_args()
    (install if args.command == "install" else serve)(args)


if __name__ == "__main__":
    main()
