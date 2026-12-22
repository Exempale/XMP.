import unittest
from unittest.mock import Mock
from cryptography.hazmat.primitives.asymmetric import ec
import server


class LoginTest(unittest.TestCase):
    def test_only_private_login(self):
        api = Mock()
        key = ec.generate_private_key(ec.SECP256R1())
        msg = {"chat": {"type": "private", "id": 42}, "from": {"id": 42}}
        server.handle(dict(msg, audio={"file_id": "ignored"}), key, api)
        api.assert_not_called()
        msg["text"] = "/start login_" + "a" * 32
        server.handle(dict(msg, chat={"type": "group", "id": 42}), key, api)
        api.assert_not_called()
        server.handle(msg, key, api)
        button = api.call_args.kwargs["reply_markup"]["inline_keyboard"][0][0]
        self.assertTrue(button["copy_text"]["text"].startswith("XMP1."))
