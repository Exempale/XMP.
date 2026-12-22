import hashlib
import ipaddress
import json
import mimetypes
import os
import secrets
import sqlite3
import ssl
import threading
import time
from datetime import datetime, timedelta, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlparse

import requests

ROOT = Path(__file__).resolve().parents[1]
env_file = ROOT / ".env"
for line in (env_file.read_text(encoding="utf-8-sig").splitlines() if env_file.exists() else []):
    key, sep, value = line.partition("=")
    if sep and key.strip() and not key.startswith("#"):
        os.environ.setdefault(key.strip(), value.strip())

TOKEN = os.environ.get("TELEGRAM_BOT_TOKEN", "")
API = os.environ.get("TELEGRAM_API_BASE", "https://api.telegram.org").rstrip("/")
DATA = Path(__file__).resolve().parent / "data"
DATA.mkdir(exist_ok=True)
DB = DATA / "bridge.sqlite3"
MAX_CLOUD = 20 * 1024 * 1024
AUDIO_EXT = {".mp3", ".flac", ".wav", ".aac", ".m4a", ".ogg", ".opus", ".aiff", ".wma", ".alac", ".amr", ".m4b"}
BOT_NAME = ""


def db():
    conn = sqlite3.connect(DB, timeout=15)
    conn.row_factory = sqlite3.Row
    return conn


def init_db():
    with db() as c:
        c.executescript("""
        CREATE TABLE IF NOT EXISTS sessions(
            secret TEXT PRIMARY KEY, code TEXT UNIQUE, created INTEGER NOT NULL,
            user_id INTEGER UNIQUE, label TEXT, active INTEGER NOT NULL DEFAULT 0);
        CREATE TABLE IF NOT EXISTS mode(user_id INTEGER PRIMARY KEY, expires INTEGER NOT NULL);
        CREATE TABLE IF NOT EXISTS files(
            id TEXT PRIMARY KEY, user_id INTEGER NOT NULL, file_id TEXT NOT NULL,
            name TEXT NOT NULL, bytes INTEGER, created INTEGER NOT NULL);
        CREATE TABLE IF NOT EXISTS state(key TEXT PRIMARY KEY, value TEXT NOT NULL);
        """)


def digest(value):
    return hashlib.sha256(value.encode()).hexdigest()


def telegram(method, **params):
    response = requests.post(f"{API}/bot{TOKEN}/{method}", json=params, timeout=(10, 65))
    data = response.json()
    if not data.get("ok"):
        raise RuntimeError("Telegram API rejected " + method)
    return data["result"]


def say(user, text):
    try:
        telegram("sendMessage", chat_id=user, text=text)
    except Exception:
        print("Telegram message failed", flush=True)


def handle_message(message):
    chat = message.get("chat", {})
    if chat.get("type") != "private":
        return
    user = message.get("from", {})
    uid = user.get("id")
    if uid is None or uid != chat.get("id"):
        return
    text = message.get("text", "").strip()
    if text.startswith("/start "):
        code = text.split(maxsplit=1)[1]
        with db() as c:
            c.execute("BEGIN IMMEDIATE")
            row = c.execute(
                "SELECT secret FROM sessions WHERE code=? AND active=0 AND created>?",
                (digest(code), int(time.time()) - 600),
            ).fetchone()
            if row:
                label = ("@" + user["username"]) if user.get("username") else user.get("first_name", "Telegram")
                c.execute("DELETE FROM sessions WHERE user_id=?", (uid,))
                c.execute("UPDATE sessions SET user_id=?, label=?, active=1, code=NULL WHERE secret=?",
                          (uid, label[:100], row["secret"]))
        say(uid, "✅ XMP подключён. Введи /addmusic и отправь аудиофайл." if row else
            "Ссылка истекла или уже использована. Открой профиль XMP и создай новую.")
        return
    with db() as c:
        linked = c.execute("SELECT 1 FROM sessions WHERE user_id=? AND active=1", (uid,)).fetchone()
    if text == "/unlink":
        with db() as c:
            c.execute("DELETE FROM sessions WHERE user_id=?", (uid,))
            c.execute("DELETE FROM files WHERE user_id=?", (uid,))
            c.execute("DELETE FROM mode WHERE user_id=?", (uid,))
        say(uid, "Устройство отвязано, очередь удалена.")
        return
    if not linked:
        say(uid, "Открой XMP → Профиль → Telegram и привяжи телефон.")
        return
    if text == "/addmusic":
        with db() as c:
            c.execute("INSERT OR REPLACE INTO mode VALUES(?, ?)", (uid, int(time.time()) + 600))
        say(uid, "Пришли аудио или аудиодокумент. Можно отправить несколько файлов в течение 10 минут.")
        return
    if text == "/start" or text == "/help":
        say(uid, "/addmusic — отправить музыку на телефон. /unlink — отвязать устройство.")
        return
    audio = message.get("audio") or message.get("document") or message.get("voice")
    if not audio:
        return
    name = audio.get("file_name") or (audio.get("title") or "Telegram audio") + (
        mimetypes.guess_extension(audio.get("mime_type", "")) or ".ogg")
    if not message.get("audio") and not message.get("voice") and not (
        audio.get("mime_type", "").startswith("audio/") or Path(name).suffix.lower() in AUDIO_EXT
    ):
        say(uid, "Отправь аудио в поддерживаемом телефоном формате.")
        return
    size = int(audio.get("file_size") or 0)
    if API == "https://api.telegram.org" and size > MAX_CLOUD:
        say(uid, "Файл больше 20 МБ. Для больших файлов нужен локальный Telegram Bot API.")
        return
    with db() as c:
        mode = c.execute("SELECT expires FROM mode WHERE user_id=?", (uid,)).fetchone()
        if not mode or mode["expires"] < time.time():
            accepted = False
        else:
            c.execute("DELETE FROM files WHERE created<?", (int(time.time()) - 7 * 86400,))
            count = c.execute("SELECT COUNT(*) FROM files WHERE user_id=?", (uid,)).fetchone()[0]
            accepted = count < 100
            if accepted:
                # Deduplicate the same Telegram update if the process restarts mid-poll.
                fid = digest(f"{uid}:{message['message_id']}")[:32]
                c.execute("INSERT OR IGNORE INTO files VALUES(?,?,?,?,?,?)",
                          (fid, uid, audio["file_id"], Path(name).name[:180], size, int(time.time())))
    say(uid, "🎵 В очереди XMP. Файл появится на привязанном телефоне, когда он будет онлайн."
        if accepted else "Введи /addmusic заново или дождись доставки очереди.")


def bot_loop():
    while True:
        try:
            with db() as c:
                c.execute("DELETE FROM files WHERE created<?", (int(time.time()) - 7 * 86400,))
                c.execute("DELETE FROM sessions WHERE active=0 AND created<?", (int(time.time()) - 600,))
                row = c.execute("SELECT value FROM state WHERE key='offset'").fetchone()
            offset = int(row[0]) if row else 0
            updates = telegram("getUpdates", offset=offset, timeout=45, allowed_updates=["message"])
            for update in updates:
                handle_message(update.get("message", {}))
                with db() as c:
                    c.execute("INSERT OR REPLACE INTO state VALUES('offset',?)", (str(update["update_id"] + 1),))
        except Exception:
            # Do not log request URLs: they contain the bot token.
            print("Telegram polling unavailable; retry in 5 s", flush=True)
            time.sleep(5)


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def setup(self):
        super().setup()
        self.connection.settimeout(60)

    def log_message(self, fmt, *args):
        pass

    def reply(self, value, status=200):
        body = json.dumps(value, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def session(self):
        header = self.headers.get("Authorization", "")
        if not header.startswith("Bearer ") or len(header) > 160:
            return None
        with db() as c:
            return c.execute("SELECT * FROM sessions WHERE secret=?", (digest(header[7:]),)).fetchone()

    def do_POST(self):
        try:
            self.post()
        except (BrokenPipeError, ConnectionResetError, TimeoutError):
            return
        except Exception:
            self.reply({"error": "Server error"}, 500)

    def post(self):
        path = urlparse(self.path).path
        if path == "/pair":
            secret, code = secrets.token_urlsafe(32), secrets.token_urlsafe(24)
            now = int(time.time())
            with db() as c:
                c.execute("BEGIN IMMEDIATE")
                c.execute("DELETE FROM sessions WHERE active=0 AND created<?", (now - 600,))
                if c.execute("SELECT COUNT(*) FROM sessions WHERE active=0").fetchone()[0] >= 100:
                    self.reply({"error": "Too many pending requests"}, 429)
                    return
                c.execute("INSERT INTO sessions(secret,code,created) VALUES(?,?,?)",
                          (digest(secret), digest(code), now))
            self.reply({"secret": secret, "bot_url": f"https://t.me/{BOT_NAME}?start={code}", "expires": now+600})
            return
        session = self.session()
        if not session:
            self.reply({"error": "Unauthorized"}, 401)
            return
        if path == "/unlink":
            with db() as c:
                c.execute("DELETE FROM sessions WHERE secret=?", (session["secret"],))
                if session["active"]:
                    c.execute("DELETE FROM files WHERE user_id=?", (session["user_id"],))
                    c.execute("DELETE FROM mode WHERE user_id=?", (session["user_id"],))
            self.reply({"ok": True})
        elif not session["active"]:
            self.reply({"error": "Unauthorized"}, 401)
        elif path.startswith("/ack/"):
            fid = path.removeprefix("/ack/")
            with db() as c:
                c.execute("DELETE FROM files WHERE id=? AND user_id=?", (fid, session["user_id"]))
            self.reply({"ok": True})
        else:
            self.reply({"error": "Not found"}, 404)

    def do_GET(self):
        try:
            self.get()
        except (BrokenPipeError, ConnectionResetError, TimeoutError):
            return
        except Exception:
            self.reply({"error": "Server error"}, 502)

    def get(self):
        path = urlparse(self.path).path
        if path == "/health":
            self.reply({"ok": True, "bot": BOT_NAME})
            return
        session = self.session()
        if not session or (not session["active"] and session["created"] < time.time() - 600):
            self.reply({"error": "Unauthorized"}, 401)
            return
        if path == "/status":
            self.reply({"linked": bool(session["active"]), "name": session["label"]})
            return
        if not session["active"]:
            self.reply({"error": "Not linked"}, 401)
            return
        if path == "/queue":
            with db() as c:
                c.execute("DELETE FROM files WHERE created<?", (int(time.time()) - 7 * 86400,))
                rows = c.execute("SELECT id,name,bytes FROM files WHERE user_id=? ORDER BY created,id",
                                 (session["user_id"],)).fetchall()
            self.reply({"items": [dict(row) for row in rows]})
        elif path.startswith("/file/"):
            with db() as c:
                item = c.execute("SELECT * FROM files WHERE id=? AND user_id=?",
                                 (path.removeprefix("/file/"), session["user_id"])).fetchone()
            if not item:
                self.reply({"error": "Not found"}, 404)
                return
            self.stream_file(item)
        else:
            self.reply({"error": "Not found"}, 404)

    def stream_file(self, item):
        info = telegram("getFile", file_id=item["file_id"])
        path = info["file_path"]
        local_root = os.environ.get("LOCAL_BOT_FILES_ROOT")
        if local_root and Path(path).is_absolute():
            local = Path(path).resolve()
            if not local.is_relative_to(Path(local_root).resolve()):
                raise ValueError("Invalid local Bot API file")
            try:
                with local.open("rb") as source:
                    self.send_audio(source, local.stat().st_size)
            finally:
                # The local Bot API caches downloads; remove this temporary copy after streaming.
                try:
                    local.unlink(missing_ok=True)
                except OSError:
                    pass
            return
        with requests.get(f"{API}/file/bot{TOKEN}/{path}", stream=True, timeout=(10, 60)) as response:
            response.raise_for_status()
            size = int(response.headers.get("Content-Length") or info.get("file_size") or item["bytes"])
            self.send_audio(response.raw, size)

    def send_audio(self, source, size):
        if size <= 0:
            raise ValueError("Empty file")
        self.send_response(200)
        self.send_header("Content-Type", "application/octet-stream")
        self.send_header("Content-Length", str(size))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        remaining = size
        try:
            while remaining:
                data = source.read(min(65536, remaining))
                if not data:
                    break
                self.wfile.write(data)
                remaining -= len(data)
        except (OSError, requests.RequestException):
            pass
        finally:
            # A truncated download is detected on the phone and retried.
            self.close_connection = True


def tls_context():
    cert = Path(os.environ.get("XMP_TLS_CERT", DATA / "cert.pem"))
    key = Path(os.environ.get("XMP_TLS_KEY", DATA / "key.pem"))
    if not cert.exists() and not key.exists():
        from cryptography import x509
        from cryptography.hazmat.primitives import hashes, serialization
        from cryptography.hazmat.primitives.asymmetric import ec
        from cryptography.x509.oid import NameOID

        private = ec.generate_private_key(ec.SECP256R1())
        host = os.environ.get("XMP_LAN_HOST", "127.0.0.1")
        name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, host)])
        try:
            san = x509.IPAddress(ipaddress.ip_address(host))
        except ValueError:
            san = x509.DNSName(host)
        now = datetime.now(timezone.utc)
        signed = (x509.CertificateBuilder().subject_name(name).issuer_name(name)
                  .public_key(private.public_key()).serial_number(x509.random_serial_number())
                  .not_valid_before(now - timedelta(minutes=5)).not_valid_after(now + timedelta(days=365))
                  .add_extension(x509.SubjectAlternativeName([san, x509.IPAddress(ipaddress.ip_address("127.0.0.1"))]), False)
                  .sign(private, hashes.SHA256()))
        cert.write_bytes(signed.public_bytes(serialization.Encoding.PEM))
        key.write_bytes(private.private_bytes(serialization.Encoding.PEM,
                        serialization.PrivateFormat.PKCS8, serialization.NoEncryption()))
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    context.load_cert_chain(cert, key)
    fingerprint = hashlib.sha256(ssl.PEM_cert_to_DER_cert(cert.read_text())).hexdigest()
    print("TLS SHA-256:", fingerprint, flush=True)
    return context


if __name__ == "__main__":
    if not TOKEN:
        raise SystemExit("Set TELEGRAM_BOT_TOKEN in .env")
    init_db()
    BOT_NAME = telegram("getMe")["username"]
    telegram("setMyCommands", commands=[
        {"command": "start", "description": "Подключить XMP"},
        {"command": "addmusic", "description": "Отправить музыку на телефон"},
        {"command": "unlink", "description": "Отвязать устройство"},
    ])
    bind = os.environ.get("XMP_BIND", "127.0.0.1")
    port = int(os.environ.get("XMP_PORT", "8765"))
    server = ThreadingHTTPServer((bind, port), Handler)
    server.socket = tls_context().wrap_socket(server.socket, server_side=True)
    threading.Thread(target=bot_loop, daemon=True).start()
    print(f"XMP Telegram @{BOT_NAME}: https://{os.environ.get('XMP_LAN_HOST',bind)}:{port}", flush=True)
    server.serve_forever()
