import base64
from functools import partial
from http.cookiejar import CookieJar
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
from io import BytesIO
from pathlib import Path
import shutil
import subprocess
import tempfile
import threading
import unittest
from urllib.request import Request, urlopen

from browser_host import MediaRelay, download, http_url, load_cookies, read_message, request_headers, send_message


class HostTest(unittest.TestCase):
    def test_message_and_referrer(self):
        out = BytesIO()
        send_message(out, {"title": "영상"})
        self.assertEqual({"title": "영상"}, read_message(BytesIO(out.getvalue())))
        with self.assertRaises(ValueError):
            read_message(BytesIO(out.getvalue()[:-1]))
        target = http_url("https://cdn.example.test/clip")
        self.assertEqual({"Referer": "https://site.example.test/"}, request_headers({
            "referrer": "https://site.example.test/watch?privateToken=1",
            "user_agent": "anything\r\nX-Header: spoof",
        }, target))
        with self.assertRaises(ValueError):
            http_url("file:///path/clip")

    def test_cookies_are_scoped_to_the_media_host(self):
        target = http_url("https://cdn.example.test/movie.mp4")
        jar = CookieJar()
        load_cookies(jar, target, [
            {"name": "session", "value": "example", "domain": "cdn.example.test", "path": "/", "hostOnly": True, "secure": True},
            {"name": "other", "value": "unrelated", "domain": "unrelated.test", "path": "/"},
        ])
        media = Request(target.geturl())
        jar.add_cookie_header(media)
        self.assertEqual("session=example", media.get_header("Cookie"))
        for address in ("https://sub.cdn.example.test/", "http://cdn.example.test/", "https://unrelated.test/"):
            other = Request(address)
            jar.add_cookie_header(other)
            self.assertIsNone(other.get_header("Cookie"))

    def test_relay_serves_captured_playlist_and_key(self):
        raw_key = b"0123456789abcdef"
        key_b64 = base64.b64encode(raw_key).decode("ascii")
        m3u8 = (
            "#EXTM3U\n"
            "#EXT-X-VERSION:3\n"
            '#EXT-X-KEY:METHOD=AES-128,URI="/v/key?token=fresh",IV=0x00112233445566778899aabbccddeeff\n'
            "#EXTINF:2.0,\n"
            "https://cdn.example.test/seg0.jpg\n"
        )
        msg = {
            "url": "https://cdn.example.test/v/c.html",
            "kind": "HLS",
            "referrer": "https://player.example.test/embed",
            "captured_playlists": {
                "https://cdn.example.test/v/c.html": {
                    "body": m3u8,
                    "content_type": "application/vnd.apple.mpegurl",
                    "kind": "HLS",
                }
            },
            "captured_keys": {
                "by_iv": {"00112233445566778899aabbccddeeff": key_b64},
            },
        }
        target = http_url(msg["url"])
        with MediaRelay(msg, target) as relay:
            rewritten = urlopen(relay.local_url(msg["url"]), timeout=5).read().decode("utf-8")
            self.assertIn("/__key__/k1", rewritten)
            key_url = rewritten.split('URI="', 1)[1].split('"', 1)[0]
            self.assertEqual(raw_key, urlopen(key_url, timeout=5).read())

    def test_relay_does_not_reuse_single_key_for_rotating_key_playlist(self):
        key0 = b"0123456789abcdef"
        key1 = b"fedcba9876543210"
        m3u8 = (
            "#EXTM3U\n"
            "#EXT-X-VERSION:6\n"
            '#EXT-X-KEY:METHOD=AES-128,URI="/v/session?p=0"\n'
            "#EXTINF:1.0,\n"
            "https://cdn.example.test/seg0.ts\n"
            '#EXT-X-KEY:METHOD=AES-128,URI="/v/session?p=1"\n'
            "#EXTINF:1.0,\n"
            "https://cdn.example.test/seg1.ts\n"
        )
        msg = {
            "url": "https://cdn.example.test/v/list.m3u8",
            "kind": "HLS",
            "captured_playlists": {
                "https://cdn.example.test/v/list.m3u8": {
                    "body": m3u8,
                    "content_type": "application/vnd.apple.mpegurl",
                    "kind": "HLS",
                }
            },
            "captured_keys": {
                "by_uri": {
                    "https://cdn.example.test/v/session?p=0": base64.b64encode(key0).decode("ascii"),
                    "https://cdn.example.test/v/session?p=1": base64.b64encode(key1).decode("ascii"),
                },
                "by_path": {
                    "https://cdn.example.test/v/session": base64.b64encode(key0).decode("ascii"),
                },
            },
        }
        target = http_url(msg["url"])
        with MediaRelay(msg, target) as relay:
            rewritten = urlopen(relay.local_url(msg["url"]), timeout=5).read().decode("utf-8")
            key_urls = [line.split('URI="', 1)[1].split('"', 1)[0] for line in rewritten.splitlines() if "#EXT-X-KEY:" in line]
            self.assertEqual(2, len(key_urls))
            self.assertEqual(key0, urlopen(key_urls[0], timeout=5).read())
            self.assertEqual(key1, urlopen(key_urls[1], timeout=5).read())

        msg_partial = {
            **msg,
            "captured_keys": {
                "by_uri": {"https://cdn.example.test/v/session?p=0": base64.b64encode(key0).decode("ascii")},
                "by_path": {"https://cdn.example.test/v/session": base64.b64encode(key0).decode("ascii")},
                "fallback": base64.b64encode(key0).decode("ascii"),
            },
        }
        with MediaRelay(msg_partial, target) as relay:
            rewritten = urlopen(relay.local_url(msg["url"]), timeout=5).read().decode("utf-8")
            key_urls = [line.split('URI="', 1)[1].split('"', 1)[0] for line in rewritten.splitlines() if "#EXT-X-KEY:" in line]
            self.assertIn("/__key__/k1", key_urls[0])
            self.assertNotIn("/__key__/", key_urls[1])
            self.assertIn("https://cdn.example.test/v/session?p=1", relay.expected_key_urls)

    def test_relay_narrows_audio_group_and_aliases_disguised_segments_and_retries_transient_errors(self):
        # 1. Master playlist with multiple AUDIO groups keeps only the matching group
        master = (
            "#EXTM3U\n"
            "#EXT-X-VERSION:6\n"
            '#EXT-X-MEDIA:NAME="Audio",TYPE=AUDIO,GROUP-ID="audio-32000",AUTOSELECT=YES,URI="/a/32.m3u8"\n'
            '#EXT-X-MEDIA:NAME="Audio",TYPE=AUDIO,GROUP-ID="audio-128000",AUTOSELECT=YES,URI="/a/128.m3u8"\n'
            '#EXT-X-STREAM-INF:BANDWIDTH=200000,RESOLUTION=498x270,AUDIO="audio-32000"\n'
            "/v/270.m3u8\n"
            '#EXT-X-STREAM-INF:BANDWIDTH=1400000,RESOLUTION=1288x696,AUDIO="audio-128000"\n'
            "/v/696.m3u8\n"
        )
        msg = {
            "url": "https://cdn.example.test/pl/master.m3u8",
            "kind": "HLS",
            "selected_variant": "https://cdn.example.test/v/696.m3u8",
            "captured_playlists": {
                "https://cdn.example.test/pl/master.m3u8": {
                    "body": master,
                    "content_type": "application/vnd.apple.mpegurl",
                    "kind": "HLS",
                }
            },
        }
        with MediaRelay(msg, http_url(msg["url"])) as relay:
            rewritten = urlopen(relay.local_url(msg["url"]), timeout=5).read().decode("utf-8")
            self.assertIn("audio-128000", rewritten)
            self.assertNotIn("audio-32000", rewritten)
            self.assertIn("/v/696.m3u8", rewritten)
            self.assertNotIn("/v/270.m3u8", rewritten)

        # 2. Disguised segment extensions (.css/.svg) are aliased to .ts and survive 522/truncation retries
        payload = b"G" + b"\x00" * 187 * 8
        attempts = {"count": 0}

        class FlakyHandler(SimpleHTTPRequestHandler):
            def do_GET(self):
                if self.path == "/seg0.css":
                    attempts["count"] += 1
                    if attempts["count"] == 1:
                        self.send_response(522)
                        self.send_header("Content-Length", "0")
                        self.end_headers()
                        return
                    if attempts["count"] == 2:
                        self.send_response(200)
                        self.send_header("Content-Type", "text/css")
                        self.send_header("Content-Length", str(len(payload)))
                        self.end_headers()
                        self.wfile.write(payload[:100])  # truncated body drop
                        self.close_connection = True
                        return
                    self.send_response(200)
                    self.send_header("Content-Type", "text/css")
                    self.send_header("Content-Length", str(len(payload)))
                    self.end_headers()
                    self.wfile.write(payload)
                    return
                self.send_error(404)

            def log_message(self, format, *args):
                pass

        with ThreadingHTTPServer(("127.0.0.1", 0), FlakyHandler) as flaky:
            t = threading.Thread(target=flaky.serve_forever, daemon=True)
            t.start()
            try:
                base = f"http://127.0.0.1:{flaky.server_port}"
                pl_url = f"{base}/v.html"
                pl_body = f"#EXTM3U\n#EXTINF:1.0,\n{base}/seg0.css\n#EXT-X-ENDLIST\n"
                msg2 = {
                    "url": pl_url,
                    "kind": "HLS",
                    "captured_playlists": {
                        pl_url: {"body": pl_body, "content_type": "application/vnd.apple.mpegurl", "kind": "HLS"},
                    },
                }
                with MediaRelay(msg2, http_url(pl_url)) as relay:
                    rewritten = urlopen(relay.local_url(pl_url), timeout=10).read().decode("utf-8")
                    seg_lines = [l for l in rewritten.splitlines() if l.startswith("http://")]
                    self.assertEqual(1, len(seg_lines))
                    self.assertTrue(seg_lines[0].endswith(".ts"))
                    got = urlopen(seg_lines[0], timeout=15).read()
                    self.assertEqual(payload, got)
                    self.assertGreaterEqual(attempts["count"], 3)
            finally:
                flaky.shutdown()
                t.join()


class FixtureServer(SimpleHTTPRequestHandler):
    extensions_map = {**SimpleHTTPRequestHandler.extensions_map, ".m3u8": "application/vnd.apple.mpegurl", ".mpd": "application/dash+xml"}

    def send_head(self):
        if self.path.startswith("/session/") and (
            self.headers.get("Cookie") != "access=fixture"
            or self.headers.get("Referer") != f"http://{self.headers['Host']}/watch"
        ):
            self.send_error(403)
            return None
        return super().send_head()

    def log_message(self, format, *args):
        pass


@unittest.skipUnless(shutil.which("ffmpeg") and shutil.which("ffprobe"), "FFmpeg and ffprobe required")
class DownloadTest(unittest.TestCase):
    def test_direct_hls_and_dash_and_access_denial(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            fixture = root / "fixtures"
            session = fixture / "session"
            session.mkdir(parents=True)
            output = root / "saved"
            source = session / "clip.mp4"
            subprocess.run([
                "ffmpeg", "-v", "error", "-f", "lavfi", "-i", "color=blue:s=96x64:r=12",
                "-f", "lavfi", "-i", "sine=frequency=220", "-t", "2",
                "-c:v", "libx264", "-g", "12", "-c:a", "aac", str(source),
            ], check=True)
            for format, path in (("hls", "index.m3u8"), ("dash", "index.mpd")):
                subprocess.run([
                    "ffmpeg", "-v", "error", "-i", str(source), "-map", "0:v", "-map", "0:a",
                    "-c", "copy", "-f", format, str(session / path),
                ], check=True)

            with ThreadingHTTPServer(("127.0.0.1", 0), partial(FixtureServer, directory=fixture)) as server:
                worker = threading.Thread(target=server.serve_forever, daemon=True)
                worker.start()
                base = f"http://127.0.0.1:{server.server_port}"
                request = {"title": "테스트 영상", "referrer": base + "/watch", "cookies": [
                    {"name": "access", "value": "fixture", "domain": "127.0.0.1", "path": "/session", "hostOnly": True},
                ]}
                try:
                    for name in ("clip.mp4", "index.m3u8", "index.mpd"):
                        with self.subTest(name=name):
                            form = {**request, "url": base + "/session/" + name}
                            filename = download(form, output, shutil.which("ffmpeg"), shutil.which("ffprobe"))
                            content = subprocess.check_output([
                                "ffprobe", "-v", "error", "-show_entries", "stream=codec_type",
                                "-of", "csv=p=0", str(output / filename),
                            ])
                            self.assertEqual({b"video", b"audio"}, set(content.splitlines()))
                    with self.assertRaisesRegex(ValueError, "접근을 거부"):
                        download({"url": base + "/session/index.m3u8"}, output, shutil.which("ffmpeg"), shutil.which("ffprobe"))
                    self.assertEqual(3, len(list(output.iterdir())))
                finally:
                    server.shutdown()
                    worker.join()
