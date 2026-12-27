"""PeaceMode's HTTPS relay. Run behind the supplied reverse-proxy configuration."""

import base64
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import sqlite3
import threading
import time
import uuid
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.error import HTTPError
from urllib.parse import quote, urlencode, urlsplit
from urllib.request import Request, urlopen


MAX_FILE = 25 * 1024 * 1024
MAX_OWNER_BYTES = 100 * 1024 * 1024
MAX_RELAY_BYTES = 10 * 1024 * 1024 * 1024
EXPIRY = 7 * 86400
ACTIVE = 24 * 3600
SESSION_LIFETIME = 90 * 86400
PHONE = re.compile(r"\+[1-9][0-9]{6,14}\Z")
ID = re.compile(r"[0-9a-f-]{36}\Z")
SECRET = re.compile(r"[A-Za-z0-9_-]{32,80}\Z")
MIME = re.compile(r"[a-z0-9.+_-]{1,60}/[a-z0-9.+_-]{1,60}\Z")
INLINE = {"image/jpeg", "image/png", "image/gif", "image/webp"}


class Rejected(Exception):
    def __init__(self, status, code):
        self.status, self.code = status, code


def phone(value):
    if not isinstance(value, str) or not PHONE.fullmatch(value):
        raise Rejected(400, "international_number_required")
    return value


def digest(value):
    return hashlib.sha256(value.encode("ascii")).hexdigest()


class TwilioVerify:
    def __init__(self, account, secret, service):
        if not re.fullmatch(r"VA[a-fA-F0-9]{32}", service) or not account or not secret:
            raise ValueError("Set the Twilio Verify service SID and server credentials.")
        self.url = f"https://verify.twilio.com/v2/Services/{service}/"
        self.auth = "Basic " + base64.b64encode(f"{account}:{secret}".encode()).decode()

    def request(self, action, fields):
        request = Request(self.url + action, urlencode(fields).encode(), {
            "Authorization": self.auth,
            "Content-Type": "application/x-www-form-urlencoded",
        })
        try:
            with urlopen(request, timeout=15) as reply:
                return json.load(reply)
        except HTTPError as error:
            error.close()
            if action == "VerificationCheck" and error.code in (400, 404):
                return {}
            if error.code == 429:
                raise Rejected(429, "try_again_later") from None
            raise Rejected(503, "verification_unavailable") from None
        except (OSError, ValueError):
            raise Rejected(503, "verification_unavailable") from None

    def start(self, number):
        self.request("Verifications", {"To": number, "Channel": "sms"})

    def check(self, number, code):
        result = self.request("VerificationCheck", {"To": number, "Code": code})
        return result.get("status") == "approved" and result.get("to") == number


class Relay:
    def __init__(self, directory, verifier):
        self.media = Path(directory) / "media"
        self.media.mkdir(parents=True, exist_ok=True, mode=0o700)
        self.database = self.media.parent / "relay.sqlite"
        self.verifier = verifier
        self.upload_slots = threading.BoundedSemaphore(6)
        self.byte_limit = MAX_RELAY_BYTES
        with self.db() as db:
            db.executescript("""
                PRAGMA journal_mode = WAL;
                CREATE TABLE IF NOT EXISTS endpoints (
                    phone TEXT PRIMARY KEY, token_hash TEXT NOT NULL UNIQUE,
                    seen INTEGER NOT NULL, expires INTEGER NOT NULL
                );
                CREATE TABLE IF NOT EXISTS limits (
                    bucket TEXT NOT NULL, window INTEGER NOT NULL, count INTEGER NOT NULL,
                    PRIMARY KEY (bucket, window)
                );
                CREATE TABLE IF NOT EXISTS messages (
                    id TEXT PRIMARY KEY, client_id TEXT NOT NULL, sender TEXT NOT NULL,
                    recipient TEXT NOT NULL, name TEXT NOT NULL, mime TEXT NOT NULL,
                    size INTEGER NOT NULL, caption TEXT NOT NULL, checksum TEXT NOT NULL,
                    created INTEGER NOT NULL, expires INTEGER NOT NULL,
                    link TEXT UNIQUE, delivered INTEGER, UNIQUE(sender, client_id)
                );
                CREATE INDEX IF NOT EXISTS inbox ON messages(recipient, delivered, created);
                CREATE TABLE IF NOT EXISTS upload_keys (
                    sender TEXT NOT NULL, client_id TEXT NOT NULL, keep_until INTEGER NOT NULL,
                    PRIMARY KEY (sender, client_id)
                );
            """)
            columns = {row["name"] for row in db.execute("PRAGMA table_info(messages)")}
            for column, sql_type in (("recalled", "INTEGER"), ("recall_ack", "INTEGER"),
                                     ("purged", "INTEGER NOT NULL DEFAULT 0")):
                if column not in columns:
                    db.execute(f"ALTER TABLE messages ADD COLUMN {column} {sql_type}")
            db.execute("CREATE INDEX IF NOT EXISTS recalls ON messages(recipient, recall_ack, recalled)")
        for part in self.media.glob("*.part"):
            part.unlink(missing_ok=True)
        with self.db() as db:
            known = {row[0] for row in db.execute("SELECT id FROM messages")}
        for file in self.media.glob("*.bin"):
            if file.stem not in known:
                file.unlink(missing_ok=True)

    @contextmanager
    def db(self):
        db = sqlite3.connect(self.database, timeout=10)
        db.row_factory = sqlite3.Row
        try:
            with db:
                yield db
        finally:
            db.close()

    def limit(self, bucket, interval, maximum):
        window = int(time.time()) // interval * interval
        with self.db() as db:
            db.execute("""INSERT INTO limits VALUES (?, ?, 1)
                          ON CONFLICT(bucket, window) DO UPDATE SET count = count + 1""", (bucket, window))
            count = db.execute("SELECT count FROM limits WHERE bucket = ? AND window = ?", (bucket, window)).fetchone()[0]
            if count > maximum:
                raise Rejected(429, "try_again_later")

    def session(self, token):
        if not SECRET.fullmatch(token):
            raise Rejected(401, "verify_again")
        now = int(time.time())
        with self.db() as db:
            with_token = db.execute("SELECT phone FROM endpoints WHERE token_hash = ? AND expires > ?",
                                    (digest(token), now)).fetchone()
            if with_token is None:
                raise Rejected(401, "verify_again")
            return with_token["phone"]

    def prune(self):
        now = int(time.time())
        with self.db() as db:
            db.execute("BEGIN IMMEDIATE")
            for row in db.execute("SELECT id FROM messages WHERE expires <= ? AND purged = 0", (now,)):
                (self.media / (row["id"] + ".bin")).unlink(missing_ok=True)
            db.execute("""UPDATE messages SET purged = 1, caption = '', name = '', checksum = ''
                          WHERE expires <= ? AND purged = 0""", (now,))
            db.execute("DELETE FROM messages WHERE created <= ?", (now - SESSION_LIFETIME,))
            db.execute("DELETE FROM endpoints WHERE expires <= ?", (now,))
            db.execute("DELETE FROM upload_keys WHERE keep_until <= ?", (now,))
            db.execute("DELETE FROM limits WHERE window < ?", (now - 86400,))


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.0"
    server_version = "PeaceMode"
    sys_version = ""

    def log_message(self, format, *args):
        pass  # Paths may contain private bearer links.

    @property
    def relay(self):
        return self.server.relay

    def do_GET(self):
        self.serve()

    def do_POST(self):
        self.serve()

    def serve(self):
        self.connection.settimeout(30)
        try:
            self.route(self.path.split("?")[0].split("/")[1:])
        except Rejected as error:
            self.respond(error.status, {"error": error.code})
        except (BrokenPipeError, ConnectionResetError, TimeoutError):
            pass
        except (ValueError, UnicodeError):
            self.respond(400, {"error": "invalid_request"})
        except (OSError, sqlite3.Error):
            self.respond(503, {"error": "relay_unavailable"})

    def respond(self, status, payload):
        raw = json.dumps(payload, ensure_ascii=True, separators=(",", ":")).encode()
        self.send_response(status)
        self.headers_for("application/json", len(raw))
        self.end_headers()
        self.wfile.write(raw)

    def headers_for(self, mime, size):
        self.send_header("Content-Type", mime)
        self.send_header("Content-Length", str(size))
        self.send_header("Cache-Control", "private, no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("Referrer-Policy", "no-referrer")
        self.send_header("Content-Security-Policy", "default-src 'none'; sandbox")

    def length(self, maximum):
        lengths = self.headers.get_all("Content-Length") or []
        if self.headers.get("Transfer-Encoding") or len(lengths) != 1 or not re.fullmatch(r"[0-9]{1,10}", lengths[0]):
            raise Rejected(411, "length_required")
        length = int(lengths[0])
        if not 0 < length <= maximum:
            raise Rejected(413, "file_too_large")
        return length

    def payload(self):
        body = json.loads(self.rfile.read(self.length(16 * 1024)))
        if not isinstance(body, dict):
            raise Rejected(400, "invalid_request")
        return body

    def token(self):
        return self.headers.get("Authorization", "").removeprefix("Bearer ") if (
            self.headers.get("Authorization", "").startswith("Bearer ")
        ) else ""

    def route(self, path):
        method = self.command
        if method == "GET" and path == ["health"]:
            return self.respond(200, {"ok": True})
        if method == "GET" and len(path) == 2 and path[0] == "m" and SECRET.fullmatch(path[1]):
            return self.download(path[1], owner=None)
        if method == "POST" and path in (["v1", "verify", "start"], ["v1", "verify", "check"]):
            return self.verify(path[-1])
        if path[:1] != ["v1"]:
            raise Rejected(404, "not_found")
        owner = self.relay.session(self.token())
        if method == "POST" and path == ["v1", "signout"]:
            with self.relay.db() as db:
                db.execute("DELETE FROM endpoints WHERE token_hash = ?", (digest(self.token()),))
            return self.respond(200, {})
        if method == "POST" and path == ["v1", "pause"]:
            with self.relay.db() as db:
                db.execute("UPDATE endpoints SET seen = 0 WHERE token_hash = ?", (digest(self.token()),))
            return self.respond(200, {})
        if method == "POST" and path == ["v1", "sync"]:
            return self.sync(owner)
        if method == "POST" and path == ["v1", "ack"]:
            return self.ack(owner)
        if method == "POST" and path == ["v1", "recall"]:
            return self.recall(owner)
        if method == "POST" and path == ["v1", "recall-ack"]:
            return self.ack_recall(owner)
        if len(path) == 3 and path[:2] == ["v1", "media"] and ID.fullmatch(path[2]):
            if method == "GET":
                return self.download(path[2], owner)
            if method == "POST":
                return self.upload(path[2], owner)
        raise Rejected(404, "not_found")

    def verify(self, action):
        body = self.payload()
        number = phone(body.get("phone"))
        # The reverse proxy is the only allowed peer and overwrites this header.
        address = self.headers.get("X-Peace-Client", self.client_address[0])[:80]
        self.relay.limit(f"{action}:ip:{address}", 3600, 35)
        self.relay.limit(f"{action}:phone:{number}", 3600, 4 if action == "start" else 12)
        if action == "start":
            self.relay.limit("verify-start:global", 3600, int(os.environ.get("PEACE_VERIFY_HOURLY_CAP", "100")))
            self.relay.verifier.start(number)
            return self.respond(200, {})
        code = body.get("code")
        if not isinstance(code, str) or not re.fullmatch(r"[0-9]{4,10}", code):
            raise Rejected(400, "invalid_code")
        if not self.relay.verifier.check(number, code):
            raise Rejected(403, "invalid_code")
        token = secrets.token_urlsafe(32)
        now = int(time.time())
        with self.relay.db() as db:
            db.execute("""INSERT INTO endpoints VALUES (?, ?, ?, ?)
                          ON CONFLICT(phone) DO UPDATE SET token_hash = excluded.token_hash,
                          seen = excluded.seen, expires = excluded.expires""",
                       (number, digest(token), now, now + SESSION_LIFETIME))
        self.respond(200, {"token": token})

    @staticmethod
    def ids(body, key):
        ids = body.get(key, [])
        if not isinstance(ids, list) or len(ids) > 100 or any(not isinstance(i, str) or not ID.fullmatch(i) for i in ids):
            raise Rejected(400, "invalid_ids")
        return ids

    def sync(self, owner):
        sent = self.ids(self.payload(), "sent")
        now = int(time.time())
        with self.relay.db() as db:
            db.execute("UPDATE endpoints SET seen = ? WHERE token_hash = ? AND seen < ?",
                       (now, digest(self.token()), now - 60))
            incoming = [dict(row) for row in db.execute("""
                SELECT id, sender, name, mime, size, caption, checksum, created * 1000 AS timestamp,
                       expires * 1000 AS expires
                FROM messages WHERE recipient = ? AND link IS NULL AND delivered IS NULL AND expires > ?
                    AND recalled IS NULL
                ORDER BY created, id LIMIT 12
            """, (owner, now))]
            delivered = [dict(row) for row in db.execute(f"""
                SELECT id, delivered * 1000 AS timestamp FROM messages WHERE sender = ? AND expires > ?
                AND delivered IS NOT NULL AND recalled IS NULL AND id IN ({','.join(['?'] * len(sent)) or 'NULL'})
            """, (owner, now, *sent))]
            recalls = [dict(row) for row in db.execute("""
                SELECT id, (created + ?) * 1000 AS expires FROM messages WHERE recipient = ?
                AND link IS NULL AND recalled IS NOT NULL AND recall_ack IS NULL AND created > ?
                ORDER BY recalled, id LIMIT 100
            """, (SESSION_LIFETIME, owner, now - SESSION_LIFETIME))]
        self.respond(200, {"incoming": incoming, "delivered": delivered, "recalls": recalls})

    def ack(self, owner):
        ids = self.ids(self.payload(), "ids")
        now = int(time.time())
        with self.relay.db() as db:
            db.executemany("""UPDATE messages SET delivered = ? WHERE id = ? AND recipient = ?
                             AND link IS NULL AND delivered IS NULL AND expires > ? AND recalled IS NULL""",
                           [(now, media_id, owner, now) for media_id in ids])
        self.respond(200, {})

    def recall(self, owner):
        media_id = self.payload().get("id")
        if not isinstance(media_id, str) or not ID.fullmatch(media_id):
            raise Rejected(400, "invalid_ids")
        now = int(time.time())
        with self.relay.db() as db:
            db.execute("BEGIN IMMEDIATE")
            row = db.execute("SELECT recalled FROM messages WHERE id = ? AND sender = ? AND created > ?",
                             (media_id, owner, now - SESSION_LIFETIME)).fetchone()
            if row is None:
                raise Rejected(404, "recall_unavailable")
            if row["recalled"] is None:
                (self.relay.media / (media_id + ".bin")).unlink(missing_ok=True)
                db.execute("""UPDATE messages SET recalled = ?, purged = 1, caption = '', name = '', checksum = ''
                              WHERE id = ?""", (now, media_id))
        self.respond(200, {"recalled": True})

    def ack_recall(self, owner):
        ids = self.ids(self.payload(), "ids")
        now = int(time.time())
        with self.relay.db() as db:
            db.executemany("""UPDATE messages SET recall_ack = ? WHERE id = ? AND recipient = ?
                             AND link IS NULL AND recalled IS NOT NULL AND recall_ack IS NULL""",
                           [(now, media_id, owner) for media_id in ids])
        self.respond(200, {})

    def upload(self, client_id, sender):
        size = self.length(MAX_FILE)
        encoded = self.headers.get("X-Peace-Metadata", "")
        if not 1 <= len(encoded) <= 8192:
            raise Rejected(400, "invalid_attachment")
        data = json.loads(base64.b64decode(encoded, altchars=b"-_", validate=True))
        if not isinstance(data, dict):
            raise Rejected(400, "invalid_attachment")
        recipient = phone(data.get("recipient"))
        if recipient == sender:
            raise Rejected(400, "use_local_notes")
        name = str(data.get("name", "Attachment"))[:160]
        name = "".join(c for c in name if c.isprintable() and c not in '/\\').strip(" .") or "Attachment"
        mime = str(data.get("mime", "")).lower()
        if not MIME.fullmatch(mime):
            mime = "application/octet-stream"
        caption = str(data.get("caption", ""))[:500]
        self.relay.limit(f"upload:{sender}", 3600, 90)
        if not self.relay.upload_slots.acquire(blocking=False):
            raise Rejected(503, "relay_busy")
        media_id = str(uuid.uuid4())
        temporary = self.relay.media / (media_id + ".part")
        finished = self.relay.media / (media_id + ".bin")
        try:
            with temporary.open("xb") as file:
                left = size
                hash_value = hashlib.sha256()
                while left:
                    chunk = self.rfile.read(min(left, 64 * 1024))
                    if not chunk:
                        raise Rejected(400, "incomplete_upload")
                    file.write(chunk)
                    hash_value.update(chunk)
                    left -= len(chunk)
            now = int(time.time())
            checksum = hash_value.hexdigest()
            with self.relay.db() as db:
                db.execute("BEGIN IMMEDIATE")
                if db.execute("SELECT 1 FROM endpoints WHERE token_hash = ? AND expires > ?",
                              (digest(self.token()), now)).fetchone() is None:
                    raise Rejected(401, "verify_again")
                previous = db.execute("SELECT * FROM messages WHERE client_id = ? AND sender = ?", (client_id, sender)).fetchone()
                if previous:
                    if previous["recipient"] != recipient or previous["expires"] <= now or previous["recalled"] is not None:
                        raise Rejected(409, "expired_or_changed_recipient")
                    # This message belongs to the first completed upload even if the client retried.
                    result = previous
                else:
                    if db.execute("SELECT 1 FROM upload_keys WHERE sender = ? AND client_id = ?",
                                  (sender, client_id)).fetchone() is not None:
                        raise Rejected(409, "expired_or_changed_recipient")
                    total = db.execute("SELECT COALESCE(SUM(size), 0) FROM messages WHERE purged = 0").fetchone()[0]
                    own = db.execute("SELECT COALESCE(SUM(size), 0) FROM messages WHERE sender = ? AND purged = 0",
                                     (sender,)).fetchone()[0]
                    if total + size > self.relay.byte_limit or own + size > MAX_OWNER_BYTES:
                        raise Rejected(507, "storage_limit")
                    active = db.execute("SELECT 1 FROM endpoints WHERE phone = ? AND expires > ? AND seen > ?",
                                        (recipient, now, now - ACTIVE)).fetchone()
                    link = None if active else secrets.token_urlsafe(32)
                    os.replace(temporary, finished)
                    db.execute("""INSERT INTO messages (id, client_id, sender, recipient, name, mime, size,
                                  caption, checksum, created, expires, link) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                               (media_id, client_id, sender, recipient, name, mime, size, caption,
                                checksum, now, now + EXPIRY, link))
                    db.execute("INSERT INTO upload_keys VALUES (?, ?, ?)", (sender, client_id, now + SESSION_LIFETIME))
                    result = db.execute("SELECT * FROM messages WHERE id = ?", (media_id,)).fetchone()
            self.respond(200, {"id": result["id"], "route": "LINK" if result["link"] else "DIRECT",
                               "link": f'/m/{result["link"]}' if result["link"] else None,
                               "expires": result["expires"] * 1000})
        finally:
            temporary.unlink(missing_ok=True)
            self.relay.upload_slots.release()

    def download(self, key, owner):
        now = int(time.time())
        with self.relay.db() as db:
            if owner is None:
                row = db.execute("SELECT * FROM messages WHERE link = ? AND expires > ? AND recalled IS NULL",
                                 (key, now)).fetchone()
            else:
                row = db.execute("""SELECT * FROM messages WHERE id = ? AND expires > ? AND recalled IS NULL
                                    AND (sender = ? OR (recipient = ? AND link IS NULL))""",
                                 (key, now, owner, owner)).fetchone()
        if row is None:
            raise Rejected(404, "media_unavailable")
        if owner is None:
            self.relay.limit(f"view:{key}", 3600, 80)
        try:
            file = (self.relay.media / (row["id"] + ".bin")).open("rb")
        except FileNotFoundError:
            raise Rejected(404, "media_unavailable") from None
        with file:
            self.send_response(200)
            inline = row["mime"] in INLINE
            self.headers_for(row["mime"] if owner is not None or inline else "application/octet-stream", row["size"])
            mode = "inline" if inline else "attachment"
            self.send_header("Content-Disposition", f"{mode}; filename*=UTF-8''{quote(row['name'], safe='')}")
            self.end_headers()
            while chunk := file.read(64 * 1024):
                self.wfile.write(chunk)


def make_server(relay, port=8080):
    server = ThreadingHTTPServer(("127.0.0.1", port), Handler)
    server.relay = relay
    return server


def main():
    verifier = TwilioVerify(os.environ["TWILIO_ACCOUNT_SID"], os.environ["TWILIO_AUTH_TOKEN"],
                            os.environ["TWILIO_VERIFY_SERVICE_SID"])
    relay = Relay(os.environ.get("PEACE_DATA_DIR", "private-data"), verifier)
    relay.prune()

    def prune():
        while True:
            time.sleep(300)
            try:
                relay.prune()
            except (OSError, sqlite3.Error):
                time.sleep(60)

    threading.Thread(target=prune, daemon=True).start()
    with make_server(relay, int(os.environ.get("PEACE_PORT", "8080"))) as server:
        server.serve_forever()


if __name__ == "__main__":
    main()
