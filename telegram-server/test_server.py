import threading
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch
from urllib.parse import parse_qs, urlparse

import requests
import server


class BridgeTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.original = server.DB
        server.DB = Path(self.temp.name) / "test.sqlite"
        server.init_db()
        server.BOT_NAME = "example_bot"
        self.http = server.ThreadingHTTPServer(("127.0.0.1", 0), server.Handler)
        self.thread = threading.Thread(target=self.http.serve_forever, daemon=True)
        self.thread.start()
        self.base = f"http://127.0.0.1:{self.http.server_port}"

    def tearDown(self):
        self.http.shutdown()
        self.http.server_close()
        self.thread.join()
        server.DB = self.original
        self.temp.cleanup()

    def create_pair(self):
        pair = requests.post(self.base + "/pair", timeout=5).json()
        return pair, {"Authorization": "Bearer " + pair["secret"]}

    def message(self, uid, **fields):
        server.handle_message({"chat": {"type": "private", "id": uid},
                               "from": {"id": uid, "username": "demo"}, **fields})

    @patch.object(server, "say")
    def test_pair_queue_download_ack_and_unlink(self, say):
        pair, headers = self.create_pair()
        code = parse_qs(urlparse(pair["bot_url"]).query)["start"][0]
        self.assertFalse(requests.get(self.base + "/status", headers=headers, timeout=5).json()["linked"])
        self.assertEqual(401, requests.get(self.base + "/queue", headers=headers, timeout=5).status_code)
        self.message(42, text="/start " + code)
        self.assertTrue(requests.get(self.base + "/status", headers=headers, timeout=5).json()["linked"])
        self.message(42, text="/addmusic")
        self.message(42, message_id=100, audio={"file_id": "test-file", "file_name": "song.mp3", "file_size": 5})
        self.message(42, message_id=100, audio={"file_id": "test-file", "file_name": "song.mp3", "file_size": 5})
        items = requests.get(self.base + "/queue", headers=headers, timeout=5).json()["items"]
        self.assertEqual(1, len(items))
        fid = items[0]["id"]
        # Another account cannot fetch the queued object.
        other, other_headers = self.create_pair()
        other_code = parse_qs(urlparse(other["bot_url"]).query)["start"][0]
        self.message(99, text="/start " + other_code)
        self.assertEqual(404, requests.get(self.base + "/file/" + fid, headers=other_headers, timeout=5).status_code)
        import io
        with patch.object(server.Handler, "stream_file", lambda handler, item: handler.send_audio(io.BytesIO(b"audio"), 5)):
            self.assertEqual(b"audio", requests.get(self.base + "/file/" + fid, headers=headers, timeout=5).content)
        self.assertEqual(200, requests.post(self.base + "/ack/" + fid, headers=headers, timeout=5).status_code)
        self.assertEqual([], requests.get(self.base + "/queue", headers=headers, timeout=5).json()["items"])
        self.assertEqual(200, requests.post(self.base + "/unlink", headers=headers, timeout=5).status_code)
        self.assertEqual(401, requests.get(self.base + "/status", headers=headers, timeout=5).status_code)

    @patch.object(server, "say")
    def test_cancel_pending_pair(self, say):
        pair, headers = self.create_pair()
        self.assertEqual(200, requests.post(self.base + "/unlink", headers=headers, timeout=5).status_code)
        code = parse_qs(urlparse(pair["bot_url"]).query)["start"][0]
        self.message(42, text="/start " + code)
        self.assertEqual(401, requests.get(self.base + "/status", headers=headers, timeout=5).status_code)


if __name__ == "__main__":
    unittest.main()
