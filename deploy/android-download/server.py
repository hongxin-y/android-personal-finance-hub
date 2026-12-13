"""Read-only Android distribution service for the NAS."""

import argparse
import fcntl
import hashlib
import html
import ipaddress
import json
import os
import re
import shutil
import subprocess
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from string import Template
from urllib.parse import urlsplit


ROOT = Path.home() / ".local/share/android-fin-app"
PACKAGE = "com.relos.personalfinance"
PORT = 8768
CRON_MARKER = "# android-fin-app-download"
SHA256 = re.compile(r"[0-9a-f]{64}")
VERSION = re.compile(r"[A-Za-z0-9][A-Za-z0-9._+-]{0,63}")
APK_PATH = re.compile(r"/apk/(android-fin-app-[1-9][0-9]{0,9}-([0-9a-f]{64})\.apk)")


def read_release(path):
    with path.open(encoding="utf-8") as handle:
        release = json.load(handle)
    if (
        release["applicationId"] != PACKAGE
        or type(release["versionCode"]) is not int
        or not 0 < release["versionCode"] <= 2_147_483_647
        or not VERSION.fullmatch(release["versionName"])
        or type(release["minSdk"]) is not int
        or release["minSdk"] < 1
        or type(release["sizeBytes"]) is not int
        or release["sizeBytes"] < 1
        or not SHA256.fullmatch(release["sha256"])
        or not SHA256.fullmatch(release["signerSha256"])
    ):
        raise ValueError("Invalid Android release metadata")
    return release


def apk_name(release):
    return f"android-fin-app-{release['versionCode']}-{release['sha256']}.apk"


class DownloadHandler(BaseHTTPRequestHandler):
    def do_GET(self):
        self.serve_download(send_body=True)

    def do_HEAD(self):
        self.serve_download(send_body=False)

    def serve_download(self, send_body):
        try:
            path = urlsplit(self.path).path
            if match := APK_PATH.fullmatch(path):
                self.send_apk(*match.groups(), send_body)
                return
            if path not in ("/", "/index.html", "/latest.json"):
                self.send_error(HTTPStatus.NOT_FOUND)
                return
            release = read_release(ROOT / "release.json")
            filename = apk_name(release)
            if path in ("/", "/index.html"):
                template = Template((ROOT / "index.html").read_text(encoding="utf-8"))
                page = template.substitute(
                    version=html.escape(release["versionName"]),
                    version_code=release["versionCode"],
                    min_sdk=release["minSdk"],
                    size=f"{release['sizeBytes'] / 1024**2:.1f}",
                    sha256=release["sha256"],
                    apk=filename,
                ).encode()
                self.send_content(page, "text/html; charset=utf-8", send_body)
            else:
                manifest = {**release, "apkUrl": f"apk/{filename}"}
                self.send_content(json.dumps(manifest).encode(), "application/json", send_body)
        except (FileNotFoundError, ValueError, KeyError, TypeError):
            self.send_error(HTTPStatus.SERVICE_UNAVAILABLE)
        except (BrokenPipeError, ConnectionResetError):
            pass

    def send_content(self, body, content_type, send_body):
        self.send_response(HTTPStatus.OK)
        self.send_header("Content-Type", content_type)
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        if send_body:
            self.wfile.write(body)

    def send_apk(self, filename, digest, send_body):
        try:
            apk = (ROOT / "apk" / filename).open("rb")
        except FileNotFoundError:
            self.send_error(HTTPStatus.NOT_FOUND)
            return
        with apk:
            self.send_response(HTTPStatus.OK)
            self.send_header("Content-Type", "application/vnd.android.package-archive")
            self.send_header("Content-Disposition", f'attachment; filename="{filename}"')
            self.send_header("Content-Length", str(os.fstat(apk.fileno()).st_size))
            self.send_header("ETag", f'"{digest}"')
            self.send_header("X-Content-Type-Options", "nosniff")
            self.end_headers()
            if send_body:
                shutil.copyfileobj(apk, self.wfile)

    def log_message(self, format, *args):
        """Keep periodic service health checks out of the NAS log."""


def serve():
    with (ROOT / "service.lock").open("a") as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            return
        address = subprocess.check_output(["tailscale", "ip", "-4"], text=True).strip()
        if ipaddress.IPv4Address(address) not in ipaddress.IPv4Network("100.64.0.0/10"):
            raise ValueError("No Tailscale IPv4 address is available")
        with ThreadingHTTPServer((address, PORT), DownloadHandler) as server:
            server.serve_forever()


def enable_service():
    env = {**os.environ, "LC_ALL": "C"}
    old = subprocess.run(["crontab", "-l"], capture_output=True, text=True, env=env)
    if old.returncode and "no crontab for" not in old.stderr.lower():
        raise RuntimeError(old.stderr.strip())
    entry = (
        f'* * * * * /usr/bin/python3 "$HOME/.local/share/android-fin-app/server.py" serve '
        f'>>"$HOME/.local/share/android-fin-app/service.log" 2>&1 {CRON_MARKER}'
    )
    entries = [line for line in old.stdout.splitlines() if not line.endswith(CRON_MARKER)]
    if old.stdout.splitlines() != [*entries, entry]:
        subprocess.run(["crontab", "-"], input="\n".join([*entries, entry, ""]), text=True, check=True, env=env)

    with (ROOT / "service.log").open("ab") as log:
        subprocess.Popen(
            ["/usr/bin/python3", str(ROOT / "server.py"), "serve"],
            stdin=subprocess.DEVNULL, stdout=log, stderr=log, start_new_session=True,
        )


def publish(staging):
    version_file = ROOT / "release.json"
    release = read_release(staging / "release.json")
    apk = staging / "upload.apk"
    with apk.open("rb") as handle:
        if os.fstat(handle.fileno()).st_size != release["sizeBytes"] or hashlib.file_digest(handle, "sha256").hexdigest() != release["sha256"]:
            raise ValueError("Uploaded APK failed size or SHA-256 verification")

    (ROOT / "apk").mkdir(mode=0o700, exist_ok=True)
    with (ROOT / "publish.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        if version_file.exists():
            previous = read_release(version_file)
            if release["signerSha256"] != previous["signerSha256"]:
                raise ValueError("APK signer differs from the existing download")
            if release["versionCode"] < previous["versionCode"] or (
                release["versionCode"] == previous["versionCode"] and release["sha256"] != previous["sha256"]
            ):
                raise ValueError("A different APK requires a higher versionCode")
        apk.replace(ROOT / "apk" / apk_name(release))
        for filename in ("server.py", "index.html", "release.json"):
            (staging / filename).replace(ROOT / filename)
        enable_service()
    print(f"Published {release['versionName']} ({release['versionCode']})")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    subparsers = parser.add_subparsers(dest="command", required=True)
    subparsers.add_parser("serve")
    publish_args = subparsers.add_parser("publish")
    publish_args.add_argument("staging", type=Path)
    args = parser.parse_args()
    if args.command == "publish":
        publish(args.staging)
    else:
        serve()
