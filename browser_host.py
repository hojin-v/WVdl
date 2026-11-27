"""Local Chromium native-messaging host. It saves only the selected media URL."""
import argparse
import importlib.util
import json
import os
from pathlib import Path
import re
import shlex
import shutil
import struct
import subprocess
import sys
import tempfile
from http.cookiejar import Cookie, DefaultCookiePolicy
from urllib.parse import urlsplit
from uuid import uuid4

HOST = "com.rabbyt.browser"
MAX_MESSAGE = 256 * 1024
EXTENSION_ID = re.compile(r"[a-p]{32}\Z")
BROWSER_FOLDERS = {
    "chrome": ("google-chrome", "Google/Chrome"),
    "chrome-for-testing": ("google-chrome-for-testing", "Google/ChromeForTesting"),
    "chromium": ("chromium", "Chromium"),
    "edge": ("microsoft-edge", "Microsoft Edge"),
}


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


class QuietLogger:
    def debug(self, message):
        pass

    info = debug
    warning = debug
    error = debug


def media_error(error):
    detail = str(error).lower()
    if any(term in detail for term in ("drm", "protected content", "sample-aes")):
        return "복사 방지로 보호되는 스트림입니다."
    if "http error 403" in detail or "http error 401" in detail or "http error 451" in detail:
        return "미디어 서버에서 접근을 거부했습니다. 현재 탭에서 영상이 재생되는지 확인해 주세요."
    if "http error 404" in detail or "http error 410" in detail:
        return "재생 주소가 만료되었거나 사라졌습니다. 페이지에서 영상을 다시 재생해 주세요."
    if "unsupported url" in detail or "no video formats" in detail:
        return "이 주소에서 저장할 수 있는 영상 또는 음원을 찾지 못했습니다."
    if "timed out" in detail or "connection reset" in detail or "certificate" in detail:
        return "미디어 서버에 연결하지 못했습니다. 현재 탭에서 영상이 열리는지 확인해 주세요."
    return "영상을 가져오거나 파일을 처리하지 못했습니다."


def reject_live(info, *, incomplete=False):
    if info.get("is_live"):
        return "실시간 방송은 녹화가 끝난 뒤 다시 시도해 주세요."
    return None


def download(message, output_dir, ffmpeg, ffprobe):
    from yt_dlp import YoutubeDL
    from yt_dlp.utils import DownloadError

    target = http_url(message.get("url"))._replace(fragment="")
    output_dir.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix=".rabbyt-", dir=output_dir) as work:
        options = {
            "allowed_extractors": ["generic", "end"],
            "cachedir": False,
            "logger": QuietLogger(),
            "quiet": True,
            "noplaylist": True,
            "playlistend": 1,
            "ignoreconfig": True,
            "allow_unplayable_formats": False,
            "socket_timeout": 15,
            "retries": 1,
            "fragment_retries": 1,
            "skip_unavailable_fragments": False,
            "ffmpeg_location": ffmpeg,
            "outtmpl": str(Path(work) / "media.%(ext)s"),
            "http_headers": request_headers(message, target),
            "match_filter": reject_live,
        }
        try:
            with YoutubeDL(options) as downloader:
                load_cookies(downloader.cookiejar, target, message.get("cookies"))
                downloader.extract_info(target.geturl(), ie_key="Generic", download=True)
        except DownloadError as error:
            raise ValueError(media_error(error)) from None

        candidates = [path for path in Path(work).iterdir() if path.is_file() and path.stat().st_size]
        if len(candidates) != 1:
            raise ValueError("완성된 미디어 파일을 찾지 못했습니다.")
        file = candidates[0]
        probe = subprocess.run(
            [ffprobe, "-v", "error", "-show_entries", "stream=codec_type", "-of", "csv=p=0", str(file)],
            stdin=subprocess.DEVNULL, capture_output=True, timeout=20, check=False,
        )
        if probe.returncode or not {b"video", b"audio"} & set(probe.stdout.splitlines()):
            raise ValueError("받은 응답에 재생할 수 있는 영상이나 음원이 없습니다.")

        title = message.get("title")
        title = re.sub(r'[<>:"/\\|?*\x00-\x1f\x7f]', "_", title if isinstance(title, str) else "")
        title = title[:50].strip(" .") or "영상"
        extension = file.suffix if re.fullmatch(r"\.[a-zA-Z0-9]{1,12}", file.suffix) else ".media"
        destination = output_dir / f"{title} - {uuid4().hex[:10]}{extension}"
        # Staging in the destination directory keeps the final rename atomic.
        file.replace(destination)
        return destination.name


def serve(args):
    try:
        filename = download(read_message(sys.stdin.buffer), args.output, args.ffmpeg, args.ffprobe)
        result = {"ok": True, "filename": filename}
    except json.JSONDecodeError:
        result = {"ok": False, "error": "브라우저 요청 형식이 올바르지 않습니다."}
    except (ValueError, OverflowError) as error:
        result = {"ok": False, "error": str(error)}
    except (OSError, subprocess.SubprocessError, ImportError):
        result = {"ok": False, "error": "파일을 검사하거나 저장하지 못했습니다. 저장 폴더와 FFmpeg 설치를 확인해 주세요."}
    send_message(sys.stdout.buffer, result)


def browser_paths(browser, user_data_dir):
    if user_data_dir is not None:
        return user_data_dir.resolve() / "NativeMessagingHosts"
    linux_folder, mac_folder = BROWSER_FOLDERS[browser]
    if sys.platform == "darwin":
        root = Path.home() / "Library/Application Support" / mac_folder
    elif sys.platform.startswith("linux"):
        config = os.environ.get("CHROME_CONFIG_HOME") or os.environ.get("XDG_CONFIG_HOME") or Path.home() / ".config"
        root = Path(os.environ.get("CHROME_USER_DATA_DIR") or Path(config) / linux_folder)
    else:
        raise SystemExit("저장 도우미는 Linux와 macOS의 Chromium 계열 데스크톱 브라우저를 지원합니다.")
    return root / "NativeMessagingHosts"


def install(args):
    if not EXTENSION_ID.fullmatch(args.extension_id):
        raise SystemExit("확장 프로그램 ID는 a~p로 이루어진 32자리 문자열입니다.")
    ffmpeg, ffprobe = shutil.which("ffmpeg"), shutil.which("ffprobe")
    if not ffmpeg or not ffprobe:
        raise SystemExit("FFmpeg와 ffprobe를 설치하고 현재 터미널 PATH에서 실행할 수 있게 해 주세요.")
    if importlib.util.find_spec("yt_dlp") is None:
        raise SystemExit("같은 Python 환경에 requirements.txt의 패키지를 설치해 주세요.")

    if sys.platform not in ("linux", "darwin"):
        raise SystemExit("저장 도우미는 Linux와 macOS에서 실행할 수 있습니다.")
    root = browser_paths(args.browser, args.user_data_dir)
    root.mkdir(parents=True, exist_ok=True)
    launcher = root / f"{HOST}.sh"
    command = [sys.executable, str(Path(__file__).resolve()), "serve", "--output", str(args.output.resolve()),
               "--ffmpeg", ffmpeg, "--ffprobe", ffprobe]
    launcher.write_text("#!/bin/sh\nexec " + shlex.join(command) + "\n", encoding="utf-8")
    launcher.chmod(0o700)
    manifest = {
        "name": HOST,
        "description": "RabbYT Browser media saver",
        "path": str(launcher.resolve()),
        "type": "stdio",
        "allowed_origins": [f"chrome-extension://{args.extension_id}/"],
    }
    (root / f"{HOST}.json").write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    print(f"저장 도우미를 등록했습니다. 저장 위치는 {args.output.resolve()}입니다.")


def main():
    parser = argparse.ArgumentParser(description="RabbYT Browser 저장 도우미")
    commands = parser.add_subparsers(dest="command", required=True)
    setup = commands.add_parser("install", help="브라우저에 저장 도우미 연결")
    setup.add_argument("--browser", choices=BROWSER_FOLDERS, required=True)
    setup.add_argument("--extension-id", required=True)
    setup.add_argument("--user-data-dir", type=Path)
    setup.add_argument("--output", type=Path, default=Path.home() / "Downloads" / "RabbYT Browser")
    host = commands.add_parser("serve")
    host.add_argument("--output", type=Path, required=True)
    host.add_argument("--ffmpeg", required=True)
    host.add_argument("--ffprobe", required=True)
    args = parser.parse_args()
    (install if args.command == "install" else serve)(args)


if __name__ == "__main__":
    main()
