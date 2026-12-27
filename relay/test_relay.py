"""Protocol regression test. Uses a temporary loopback server and sends no SMS."""

import base64
from concurrent.futures import ThreadPoolExecutor
import hashlib
import json
import tempfile
import threading
import time
import unittest
from urllib.error import HTTPError
from urllib.request import Request, urlopen
import uuid

from relay import Relay, make_server


class TestVerifier:
    def __init__(self):
        self.numbers = set()

    def start(self, number):
        self.numbers.add(number)

    def check(self, number, code):
        if number in self.numbers and code == "432109":
            self.numbers.remove(number)
            return True
        return False


class ProtocolTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.relay = Relay(self.directory.name, TestVerifier())
        self.server = make_server(self.relay, 0)
        self.base = f"http://127.0.0.1:{self.server.server_port}"
        self.worker = threading.Thread(target=self.server.serve_forever)
        self.worker.start()

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()
        self.worker.join()
        self.directory.cleanup()

    def request(self, path, payload=None, token=None, headers=None):
        headers = dict(headers or {})
        if token is not None:
            headers["Authorization"] = "Bearer " + token
        if isinstance(payload, dict):
            headers["Content-Type"] = "application/json"
            payload = json.dumps(payload).encode()
        request = Request(self.base + path, data=payload, headers=headers)
        try:
            reply = urlopen(request, timeout=10)
        except HTTPError as error:
            reply = error
        with reply:
            result = reply.read()
            if reply.headers.get_content_type() == "application/json":
                result = json.loads(result)
            return reply.code, result, reply.headers

    def verify(self, number):
        self.assertEqual(self.request("/v1/verify/start", {"phone": number})[0], 200)
        self.assertEqual(self.request("/v1/verify/check", {"phone": number, "code": "000000"})[0], 403)
        code, result, _ = self.request("/v1/verify/check", {"phone": number, "code": "432109"})
        self.assertEqual(code, 200)
        return result["token"]

    def upload(self, token, recipient, client_id, data, mime="image/gif"):
        encoded = base64.urlsafe_b64encode(json.dumps({
            "recipient": recipient, "name": "../fun.gif", "mime": mime, "caption": "Here it is"
        }).encode()).decode()
        return self.request(f"/v1/media/{client_id}", data, token, {"X-Peace-Metadata": encoded})

    def test_direct_delivery_idempotency_and_acknowledgment(self):
        alice = self.verify("+12025550100")
        bob = self.verify("+12025550101")
        unwanted = self.verify("+12025550102")
        client = str(uuid.uuid4())
        data = b"GIF89a test payload"
        with ThreadPoolExecutor(2) as executor:
            uploads = [executor.submit(self.upload, alice, "+12025550101", client, data) for _ in range(2)]
        first, second = [job.result() for job in uploads]
        self.assertEqual(first[0], 200)
        self.assertEqual(first[1], second[1])
        self.assertEqual(first[1]["route"], "DIRECT")
        self.assertIsNone(first[1]["link"])
        media = first[1]["id"]
        path = f"/v1/media/{media}"
        self.assertEqual(self.request(path)[0], 401)
        self.assertEqual(self.request(path, token=unwanted)[0], 404)
        inbox = self.request("/v1/sync", {}, bob)[1]["incoming"]
        self.assertEqual(len(inbox), 1)
        self.assertEqual(inbox[0]["sender"], "+12025550100")
        self.assertEqual(inbox[0]["caption"], "Here it is")
        self.assertEqual(inbox[0]["checksum"], hashlib.sha256(data).hexdigest())
        self.assertEqual(self.request(path, token=bob)[1], data)
        self.assertEqual(self.request("/v1/ack", {"ids": [media]}, unwanted)[0], 200)
        self.assertEqual(self.request("/v1/sync", {"sent": [media]}, alice)[1]["delivered"], [])
        self.assertEqual(self.request("/v1/ack", {"ids": [media]}, bob)[0], 200)
        self.assertEqual(self.request("/v1/ack", {"ids": [media]}, bob)[0], 200)
        self.assertEqual(self.request("/v1/sync", {}, bob)[1]["incoming"], [])
        receipts = self.request("/v1/sync", {"sent": [media]}, alice)[1]["delivered"]
        self.assertEqual([item["id"] for item in receipts], [media])
        self.assertGreater(receipts[0]["timestamp"], 0)
        self.assertEqual(len(list(self.relay.media.glob("*.bin"))), 1)

    def test_fallback_expiry_and_retry_after_recipient_registers(self):
        alice = self.verify("+12025550100")
        client = str(uuid.uuid4())
        data = b"<html>File bytes</html>"
        status, upload, _ = self.upload(alice, "+12025550101", client, data, "text/html")
        self.assertEqual(status, 200)
        self.assertEqual(upload["route"], "LINK")
        self.assertGreater(upload["expires"], int(time.time()) * 1000 + 6 * 86400 * 1000)
        self.assertEqual(self.request("/m/" + "x" * 43)[0], 404)
        opened, read, headers = self.request(upload["link"])
        self.assertEqual((opened, read), (200, data))
        self.assertEqual(headers["Content-Type"], "application/octet-stream")
        self.assertTrue(headers["Content-Disposition"].startswith("attachment;"))
        self.assertEqual(headers["X-Content-Type-Options"], "nosniff")
        bob = self.verify("+12025550101")
        self.assertEqual(self.upload(alice, "+12025550101", client, data, "text/html")[1], upload)
        self.assertEqual(self.request("/v1/sync", {}, bob)[1]["incoming"], [])
        self.assertEqual(self.request(f"/v1/media/{upload['id']}", token=bob)[0], 404)
        with self.relay.db() as db:
            db.execute("UPDATE messages SET expires = 0")
        self.assertEqual(self.request(upload["link"])[0], 404)
        self.relay.prune()
        self.assertEqual(list(self.relay.media.glob("*.bin")), [])
        self.assertEqual(self.upload(alice, "+12025550101", client, data)[0], 409)

    def test_verify_pause_and_signout(self):
        self.assertEqual(self.request("/v1/verify/start", {"phone": "01234"})[0], 400)
        self.assertEqual(self.request("/v1/verify/check", {"phone": "+12025550100", "code": "432109"})[0], 403)
        alice = self.verify("+12025550100")
        bob = self.verify("+12025550101")
        self.assertEqual(self.request("/v1/pause", {}, bob)[0], 200)
        client = str(uuid.uuid4())
        self.assertEqual(self.upload(alice, "+12025550101", client, b"one")[1]["route"], "LINK")
        self.assertEqual(self.request("/v1/sync", {}, bob)[0], 200)
        self.assertEqual(self.upload(alice, "+12025550101", str(uuid.uuid4()), b"two")[1]["route"], "DIRECT")
        new_alice = self.verify("+12025550100")
        self.assertEqual(self.request("/v1/sync", {}, alice)[0], 401)
        self.assertEqual(self.request("/v1/signout", {}, new_alice)[0], 200)
        self.assertEqual(self.request("/v1/sync", {}, new_alice)[0], 401)

    def test_recall_is_sender_scoped_and_idempotent(self):
        alice = self.verify("+12025550100")
        bob = self.verify("+12025550101")
        direct_client = str(uuid.uuid4())
        direct = self.upload(alice, "+12025550101", direct_client, b"direct")[1]["id"]
        self.assertEqual(self.request("/v1/ack", {"ids": [direct]}, bob)[0], 200)
        self.assertEqual(self.request("/v1/recall", {"id": direct}, bob)[0], 404)
        self.assertEqual(self.request(f"/v1/media/{direct}", token=bob)[1], b"direct")

        # Recall a saved copy even after the downloadable copy expired.
        with self.relay.db() as db:
            db.execute("UPDATE messages SET expires = 0 WHERE id = ?", (direct,))
        self.relay.prune()
        for _ in range(2):
            self.assertEqual(self.request("/v1/recall", {"id": direct}, alice)[0], 200)
        self.assertEqual(self.request(f"/v1/media/{direct}", token=bob)[0], 404)
        self.assertEqual(self.request("/v1/sync", {}, alice)[1]["recalls"], [])
        self.assertEqual(self.request("/v1/recall-ack", {"ids": [direct]}, alice)[0], 200)
        self.assertEqual([row["id"] for row in self.request("/v1/sync", {}, bob)[1]["recalls"]], [direct])
        self.assertEqual(self.request("/v1/recall-ack", {"ids": [direct]}, bob)[0], 200)
        self.assertEqual(self.request("/v1/sync", {}, bob)[1]["recalls"], [])
        self.assertEqual(self.upload(alice, "+12025550101", direct_client, b"direct")[0], 409)

        link = self.upload(alice, "+12025550102", str(uuid.uuid4()), b"link")[1]
        self.assertEqual(self.request(link["link"])[1], b"link")
        self.assertEqual(self.request("/v1/recall", {"id": link["id"]}, alice)[0], 200)
        self.assertEqual(self.request(link["link"])[0], 404)
        self.assertEqual(list(self.relay.media.glob("*.bin")), [])


if __name__ == "__main__":
    unittest.main(verbosity=2)
