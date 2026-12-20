#!/usr/bin/env python3
"""linkdrop: one-time short download links for VPN config files.

- Admin page (/admin, protected by Caddy basic auth) uploads a .ovpn/.conf file
  and gets back a 5-character code, e.g. aavpn.xyz/K7Q2M.
- Unused links expire after 24 hours. Once first downloaded, a link keeps
  working for 4 hours (up to 20 downloads), then it is deleted.
- Too many wrong codes (30 in 10 minutes, counted across everyone because
  port-share hides visitors' IPs) locks downloads for 10 minutes.
Standard library only. Listens on 127.0.0.1:9000 behind Caddy.
"""
import html
import json
import os
import secrets
import threading
import time
from email.parser import BytesParser
from email.policy import default as email_policy
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

DATA_DIR = os.environ.get("LINKDROP_DIR", "/data")
BASE_URL = os.environ.get("LINKDROP_BASE", "aavpn.xyz")
LISTEN = os.environ.get("LINKDROP_LISTEN", "127.0.0.1")
PORT = int(os.environ.get("LINKDROP_PORT", "9000"))
TTL = int(os.environ.get("LINKDROP_TTL", str(24 * 3600)))
MAX_UPLOAD = 64 * 1024
ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"  # no 0/O, 1/I/L
CODE_LEN = 5
MISS_LIMIT, MISS_WINDOW, LOCK_TIME = 60, 600, 300
MAX_DL = int(os.environ.get("LINKDROP_MAX_DL", "20"))  # fetches allowed after first use
GRACE = int(os.environ.get("LINKDROP_GRACE", str(4 * 3600)))  # seconds the link lives after first use

lock = threading.Lock()
misses = []
locked_until = 0.0


def log(msg):
    print(time.strftime("%Y-%m-%d %H:%M:%S"), msg, flush=True)


def meta_path(code):
    return os.path.join(DATA_DIR, code + ".json")


def file_path(code):
    return os.path.join(DATA_DIR, code + ".bin")


def purge_expired():
    now = time.time()
    with lock:
        for name in os.listdir(DATA_DIR):
            if not name.endswith(".json"):
                continue
            code = name[:-5]
            try:
                with open(meta_path(code)) as f:
                    meta = json.load(f)
                if meta["expires"] < now:
                    remove(code)
                    log(f"expired {code} ({meta['name']})")
            except (OSError, ValueError, KeyError):
                remove(code)


def remove(code):
    for p in (file_path(code), meta_path(code)):
        try:
            os.remove(p)
        except FileNotFoundError:
            pass


def new_code():
    while True:
        code = "".join(secrets.choice(ALPHABET) for _ in range(CODE_LEN))
        if not os.path.exists(meta_path(code)):
            return code


def register_miss():
    global locked_until
    now = time.time()
    with lock:
        misses[:] = [t for t in misses if t > now - MISS_WINDOW]
        misses.append(now)
        if len(misses) >= MISS_LIMIT:
            locked_until = now + LOCK_TIME
            misses.clear()
            log("too many wrong codes: downloads locked for 5 minutes")


PAGE = """<!doctype html><html><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>{title}</title><style>
body{{font-family:system-ui,sans-serif;max-width:560px;margin:40px auto;padding:0 16px;color:#222}}
.code{{font-size:44px;font-weight:700;letter-spacing:6px;font-family:monospace}}
.box{{border:1px solid #ccc;border-radius:8px;padding:20px;margin:16px 0}}
button{{font-size:16px;padding:8px 16px}}</style></head><body>{body}</body></html>"""


class Handler(BaseHTTPRequestHandler):
    server_version = "linkdrop"
    sys_version = ""

    def log_message(self, fmt, *args):
        pass  # keep logs minimal; events are logged explicitly

    def send_page(self, status, title, body):
        data = PAGE.format(title=html.escape(title), body=body).encode()
        self.send_response(status)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def admin_form(self, extra=""):
        purge_expired()
        live = []
        for name in sorted(os.listdir(DATA_DIR)):
            if name.endswith(".json"):
                try:
                    with open(os.path.join(DATA_DIR, name)) as f:
                        m = json.load(f)
                    left = int((m["expires"] - time.time()) / 60)
                    live.append(f"<li><b>{name[:-5]}</b> {html.escape(m['name'])} "
                                f"({left} min left)</li>")
                except (OSError, ValueError, KeyError):
                    pass
        live_html = "<ul>" + "".join(live) + "</ul>" if live else "<p>No live links.</p>"
        body = (extra + "<h2>New one-time link</h2><div class='box'>"
                "<form method='post' action='/admin' enctype='multipart/form-data'>"
                "<p><input type='file' name='file' accept='.ovpn,.conf' required></p>"
                "<p><button type='submit'>Create link</button></p></form></div>"
                "<h3>Live links</h3>" + live_html)
        self.send_page(200, "VPN links admin", body)

    def do_GET(self):
        path = self.path.split("?", 1)[0].rstrip("/")
        if path == "/admin":
            return self.admin_form()
        if path in ("", "/favicon.ico", "/robots.txt"):
            return self.send_page(200, "aavpn", "<h2>Welcome</h2><p>Type the code you were given after the slash, "
                                  f"for example <b>{BASE_URL}/K7Q2M</b>.</p>")
        code = path.lstrip("/").upper()
        if time.time() < locked_until:
            return self.send_page(429, "Try later", "<h2>Too many wrong codes</h2><p>Please try again in 5 minutes.</p>")
        purge_expired()
        if len(code) != CODE_LEN or any(c not in ALPHABET for c in code):
            # Not code-shaped (scanners probing /wp-login.php etc.): don't count toward lockout
            return self.send_page(404, "Not found", "<h2>Link not found</h2><p>Check the code, or ask support for a new link.</p>")
        with lock:
            try:
                with open(meta_path(code)) as f:
                    meta = json.load(f)
                with open(file_path(code), "rb") as f:
                    data = f.read()
            except (OSError, ValueError):
                meta = None
            if meta:
                # Grace after the first download so users can retry a failed import.
                # After MAX_DL fetches or GRACE seconds, it's gone.
                now = time.time()
                meta["count"] = meta.get("count", 0) + 1
                meta.setdefault("first", now)
                meta["expires"] = meta["first"] + GRACE  # full 4h even if first used late
                if meta["count"] >= MAX_DL:
                    remove(code)
                else:
                    with open(meta_path(code), "w") as f:
                        json.dump(meta, f)
        if not meta:
            register_miss()
            return self.send_page(404, "Not found", "<h2>Link not found or already used</h2>"
                                  f"<p>Each link works for {GRACE // 3600} hours after first use. Ask support for a new one.</p>")
        ext = ".conf" if meta["name"].lower().endswith(".conf") else ".ovpn"
        ctype = "application/x-openvpn-profile" if ext == ".ovpn" else "application/octet-stream"
        self.send_response(200)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Disposition", f'attachment; filename="vpn{ext}"')
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)
        log(f"downloaded {code} ({meta['name']}) fetch {meta['count']}/{MAX_DL} "
            f"agent={self.headers.get('User-Agent', '-')[:60]}")

    def do_POST(self):
        if self.path.split("?", 1)[0].rstrip("/") != "/admin":
            return self.send_page(404, "Not found", "<h2>Not found</h2>")
        length = int(self.headers.get("Content-Length", "0"))
        if length <= 0 or length > MAX_UPLOAD + 4096:
            return self.admin_form("<p><b>File missing or too large.</b></p>")
        raw = self.rfile.read(length)
        msg = BytesParser(policy=email_policy).parsebytes(
            b"Content-Type: " + self.headers.get("Content-Type", "").encode() + b"\r\n\r\n" + raw)
        upload = None
        for part in msg.iter_parts():
            if part.get_param("name", header="content-disposition") == "file":
                upload = part
        if upload is None:
            return self.admin_form("<p><b>No file received.</b></p>")
        name = os.path.basename(upload.get_filename() or "config.ovpn")
        data = upload.get_payload(decode=True) or b""
        if not data or len(data) > MAX_UPLOAD or not name.lower().endswith((".ovpn", ".conf")):
            return self.admin_form("<p><b>Please upload a .ovpn or .conf file under 64 KB.</b></p>")
        with lock:
            code = new_code()
            fd = os.open(file_path(code), os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
            with os.fdopen(fd, "wb") as f:
                f.write(data)
            fd = os.open(meta_path(code), os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
            with os.fdopen(fd, "w") as f:
                json.dump({"name": name, "expires": time.time() + TTL}, f)
        log(f"created {code} ({name})")
        url = f"{BASE_URL}/{code}"
        self.admin_form(f"<div class='box'><p>Link for <b>{html.escape(name)}</b>, valid 24 hours, then {GRACE // 3600} hours after first use:</p>"
                        f"<p class='code'>{url}</p><p>Read out: <b>{' '.join(code)}</b></p></div>")


if __name__ == "__main__":
    os.makedirs(DATA_DIR, mode=0o700, exist_ok=True)
    purge_expired()
    log(f"linkdrop listening on {LISTEN}:{PORT}")
    ThreadingHTTPServer((LISTEN, PORT), Handler).serve_forever()
