"""XMP login bot. Uses outbound Telegram polling only."""
import base64
import json
import os
import re
import secrets
import time
from pathlib import Path

import requests
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec

ROOT = Path(__file__).resolve().parents[1]
DATA = Path(__file__).resolve().parent / "data"
KEY = DATA / "login.pem"
OFFSET = DATA / "login-offset"
ENV = ROOT / ".env"


def load_key():
    DATA.mkdir(exist_ok=True)
    if not KEY.exists():
        key = ec.generate_private_key(ec.SECP256R1())
        with KEY.open("xb") as f:
            f.write(key.private_bytes(serialization.Encoding.PEM,
                                      serialization.PrivateFormat.PKCS8, serialization.NoEncryption()))
    return serialization.load_pem_private_key(KEY.read_bytes(), password=None)


def encode(data):
    return base64.urlsafe_b64encode(data).decode().rstrip("=")


def issue(key, nonce, user):
    label = ("@" + user["username"]) if user.get("username") else user.get("first_name", "Telegram")
    payload = encode(json.dumps([nonce, user["id"], label[:50], int(time.time())],
                                ensure_ascii=False, separators=(",", ":")).encode())
    signed = "XMP1." + payload
    signature = key.sign(signed.encode(), ec.ECDSA(hashes.SHA256()))
    return signed + "." + encode(signature)


def handle(message, key, api):
    chat = message.get("chat", {})
    user = message.get("from", {})
    if chat.get("type") != "private" or chat.get("id") != user.get("id") or not user.get("id"):
        return
    text = message.get("text", "").strip()
    if not text.startswith("/"):
        return
    match = re.fullmatch(r"/start login_([A-Za-z0-9_-]{32})", text)
    if not match:
        api("sendMessage", chat_id=user["id"], text="Начни вход в приложении XMP кнопкой «Войти через Telegram».")
        return
    proof = issue(key, match[1], user)
    api("sendMessage", chat_id=user["id"],
        text="✅ Telegram-аккаунт успешно подтверждён!\n\nСкопируй подтверждение и вернись в XMP для завершения входа. Срок действия — 5 минут. Никому не передавай подтверждение.",
        reply_markup={"inline_keyboard": [[{"text": "Скопировать подтверждение",
                                            "copy_text": {"text": proof}}]]})


def main():
    key = load_key()
    token = os.environ.get("TELEGRAM_BOT_TOKEN")
    if not token and ENV.exists():
        token = next((line.split("=", 1)[1].strip() for line in ENV.read_text(encoding="utf-8-sig").splitlines()
                      if line.startswith("TELEGRAM_BOT_TOKEN=")), None)
    if not token:
        raise SystemExit("Set TELEGRAM_BOT_TOKEN")

    def api(method, **params):
        result = requests.post(f"https://api.telegram.org/bot{token}/{method}",
                               json=params, timeout=(10, 65)).json()
        if not result.get("ok"):
            raise RuntimeError(method)
        return result["result"]

    offset = int(OFFSET.read_text()) if OFFSET.exists() else 0
    ready = False
    while True:
        try:
            if not ready:
                name = api("getMe")["username"]
                api("setMyCommands", commands=[{"command": "start", "description": "Вход в XMP"}])
                print("Login bot @" + name + " ready", flush=True)
                ready = True
            for update in api("getUpdates", offset=offset, timeout=45, allowed_updates=["message"]):
                try:
                    handle(update.get("message", {}), key, api)
                except RuntimeError:
                    print("Telegram rejected response", flush=True)
                offset = update["update_id"] + 1
                temp = OFFSET.with_suffix(".tmp")
                temp.write_text(str(offset))
                temp.replace(OFFSET)
        except Exception as error:
            print("Polling retry", type(error).__name__, flush=True)
            time.sleep(5)


if __name__ == "__main__":
    main()
