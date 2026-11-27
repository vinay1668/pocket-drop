"""Pocket Drop's local TLS transport and durable receive/send queues."""
import hashlib
import hmac
import ipaddress
import json
import os
import re
import secrets
import shutil
import socket
import ssl
import subprocess
import tempfile
import threading
import time
import unicodedata
from datetime import datetime
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import quote, unquote, urlencode

PORT = 48732
MAX_FILE = 512 * 1024 * 1024
CHUNK = 256 * 1024
ITEM_ID = re.compile(r"^[a-f0-9]{32}$")
DIGEST = re.compile(r"^[a-f0-9]{64}$")
INVITE_SECONDS = 300


def local_ip():
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
        sock.connect(("192.0.2.1", 9))  # Determines the default interface without transmitting.
        return sock.getsockname()[0]


def safe_name(name):
    name = unicodedata.normalize("NFC", name).replace("\\", "/").split("/")[-1]
    name = "".join(c for c in name if not unicodedata.category(c).startswith("C"))
    name = name.strip().lstrip(".")
    name = name.encode("utf-8")[:180].decode("utf-8", errors="ignore")
    return name or "Pocket Drop file"


def atomic_json(path, value):
    with tempfile.NamedTemporaryFile(dir=path.parent, delete=False) as tmp:
        temporary = Path(tmp.name)
        try:
            tmp.write(json.dumps(value, ensure_ascii=False).encode("utf-8"))
            tmp.flush()
            os.fsync(tmp.fileno())
            os.replace(temporary, path)
        finally:
            temporary.unlink(missing_ok=True)


def stream_exact(source, sink, size):
    digest = hashlib.sha256()
    while size:
        chunk = source.read(min(CHUNK, size))
        if not chunk:
            raise ValueError("The transfer ended early.")
        size -= len(chunk)
        sink.write(chunk)
        digest.update(chunk)
    return digest.hexdigest()


class DropStore:
    def __init__(self, state, downloads, host, port):
        address = ipaddress.IPv4Address(host)
        if not (address.is_private or address.is_link_local) or address.is_unspecified:
            raise ValueError("Choose a private IPv4 address on your local network.")
        self.state = Path(state)
        self.state.mkdir(parents=True, exist_ok=True, mode=0o700)
        self.queue = self.state / "outbox"
        self.queue.mkdir(exist_ok=True, mode=0o700)
        self.downloads = Path(downloads)
        self.downloads.mkdir(parents=True, exist_ok=True)
        self.host, self.port = host, port
        self.lock = threading.RLock()
        self.pair_code, self.expires = None, 0
        self.registry = self.load_registry()
        self.certificate = self.state / "server.crt"
        self.key = self.state / "server.key"
        if not self.certificate.is_file() or not self.key.is_file():
            subprocess.run(["openssl", "req", "-x509", "-newkey", "ec",
                            "-pkeyopt", "ec_paramgen_curve:prime256v1", "-nodes",
                            "-days", "1825", "-subj", "/CN=Pocket Drop",
                            "-keyout", str(self.key), "-out", str(self.certificate)],
                           check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            self.key.chmod(0o600)
        der = ssl.PEM_cert_to_DER_cert(self.certificate.read_text())
        self.pin = hashlib.sha256(der).hexdigest()

    @property
    def device_path(self):
        return self.state / "device.json"

    def load_registry(self):
        try:
            saved = json.loads(self.device_path.read_text())
        except FileNotFoundError:
            return {"devices": {}, "legacy_owner": None}
        if "devices" in saved:
            return saved
        # Preserve the existing phone's token and any files queued before
        # transfers had a recipient. The Android client needs no update.
        identifier = secrets.token_hex(16)
        migrated = {"devices": {identifier: {
            "label": saved["label"], "digest": self.token_digest(saved["token"])
        }}, "legacy_owner": identifier}
        atomic_json(self.device_path, migrated)
        return migrated

    @staticmethod
    def token_digest(token):
        return hashlib.sha256(token.encode("utf-8")).hexdigest()

    def devices(self):
        with self.lock:
            return {key: value["label"] for key, value in self.registry["devices"].items()}

    def save_devices(self, devices, legacy_owner):
        next_registry = {"devices": devices, "legacy_owner": legacy_owner}
        atomic_json(self.device_path, next_registry)
        self.registry = next_registry

    def disconnect(self, identifier):
        with self.lock:
            devices = self.registry["devices"].copy()
            if devices.pop(identifier, None) is not None:
                self.save_devices(devices, self.registry["legacy_owner"])

    def invite_open(self):
        with self.lock:
            return self.pair_code is not None and time.monotonic() < self.expires

    def make_pairing(self):
        with self.lock:
            self.pair_code = secrets.token_urlsafe(32)
            self.expires = time.monotonic() + INVITE_SECONDS
            return "pocketdrop://pair?" + urlencode({
                "host": self.host, "port": self.port, "pin": self.pin, "code": self.pair_code
            })

    def pair(self, code, label):
        with self.lock:
            if not self.invite_open():
                return None
            if not hmac.compare_digest(code.encode("utf-8"), self.pair_code.encode("ascii")):
                return None
            token = secrets.token_urlsafe(32)
            identifier = secrets.token_hex(16)
            devices = self.registry["devices"].copy()
            devices[identifier] = {"label": label[:60] or "Android phone", "digest": self.token_digest(token)}
            self.save_devices(devices, self.registry["legacy_owner"] or identifier)
            self.pair_code, self.expires = None, 0
            return token

    def authenticate(self, token):
        digest = self.token_digest(token)
        with self.lock:
            for identifier, device in self.registry["devices"].items():
                if hmac.compare_digest(digest, device["digest"]):
                    return identifier, device["label"]
        return None

    def events(self):
        try:
            return json.loads((self.state / "activity.json").read_text())
        except FileNotFoundError:
            return []

    def event(self, event):
        with self.lock:
            event["at"] = datetime.now().isoformat(timespec="minutes")
            atomic_json(self.state / "activity.json", [event] + self.events()[:39])

    def enqueue(self, source, name, mime, size, kind, recipient):
        limit = None if kind == "text" else MAX_FILE
        if size < 0 or (limit is not None and size > limit):
            raise ValueError("Files are limited to 512 MB.")
        with self.lock:
            if recipient not in self.registry["devices"]:
                raise ValueError("Select a paired device.")
        identifier = secrets.token_hex(16)
        temporary = self.queue / ("." + identifier)
        temporary.mkdir()
        try:
            with (temporary / "payload").open("wb") as output:
                digest = stream_exact(source, output, size)
            metadata = dict(id=identifier, name=safe_name(name), mime=mime[:100], size=size,
                            kind=kind, sha256=digest, created=time.time(), recipient=recipient)
            atomic_json(temporary / "meta.json", metadata)
            with self.lock:
                if recipient not in self.registry["devices"]:
                    raise ValueError("That device was unpaired before the file was queued.")
                temporary.rename(self.queue / identifier)
            return metadata
        finally:
            if temporary.exists():
                shutil.rmtree(temporary)

    def recipient(self, item):
        return item.get("recipient", self.registry["legacy_owner"])

    def outgoing(self, recipient=None):
        with self.lock:
            items = []
            for entry in self.queue.iterdir():
                if ITEM_ID.fullmatch(entry.name):
                    item = json.loads((entry / "meta.json").read_text())
                    owner = self.recipient(item)
                    if recipient is None:
                        items.append({**item, "recipient": owner})
                    elif owner == recipient:
                        items.append({key: value for key, value in item.items() if key != "recipient"})
            return sorted(items, key=lambda item: item["created"])

    def item(self, identifier, recipient):
        if not ITEM_ID.fullmatch(identifier):
            return None
        with self.lock:
            entry = self.queue / identifier
            try:
                item = json.loads((entry / "meta.json").read_text())
                if self.recipient(item) != recipient:
                    return None
                return item, (entry / "payload").open("rb")
            except FileNotFoundError:
                return None

    def remove(self, identifier, recipient=None):
        if not ITEM_ID.fullmatch(identifier):
            return
        with self.lock:
            entry = self.queue / identifier
            if not entry.is_dir():
                return
            item = json.loads((entry / "meta.json").read_text())
            if recipient is not None and self.recipient(item) != recipient:
                return
            shutil.rmtree(entry)
            if recipient is not None:
                device = self.registry["devices"].get(recipient)
                self.event({"direction": "sent", "title": item["name"], "kind": item["kind"],
                            "device": device["label"] if device else "Unpaired device"})

    def receive(self, source, name, size, kind, expected, device):
        limit = None if kind == "text" else MAX_FILE
        if size < 0 or (limit is not None and size > limit) or not DIGEST.fullmatch(expected):
            raise ValueError("The file size or checksum is invalid.")
        directory = self.state if kind == "text" else self.downloads
        with tempfile.NamedTemporaryFile(dir=directory, prefix=".pocket-drop-", delete=False) as f:
            temporary = Path(f.name)
            try:
                actual = stream_exact(source, f, size)
                if not hmac.compare_digest(actual, expected):
                    raise ValueError("Checksum mismatch. Nothing was saved.")
                f.flush()
                os.fsync(f.fileno())
                if kind == "text":
                    texts = self.state / "texts"
                    texts.mkdir(exist_ok=True, mode=0o700)
                    text_id = secrets.token_hex(16)
                    # Store the full body outside the activity index. Previews read a small prefix.
                    # Validate UTF-8 incrementally before exposing it as a text transfer.
                    with temporary.open(encoding="utf-8") as reader:
                        while reader.read(CHUNK):
                            pass
                    temporary.rename(texts / (text_id + ".txt"))
                    self.event({"direction": "received", "title": "Text from phone", "kind": "text",
                                "text_id": text_id, "device": device})
                    return "Text from phone"
                name = safe_name(name)
                stem, extension = os.path.splitext(name)
                for i in range(10000):
                    path = directory / (name if i == 0 else f"{stem} ({i}){extension}")
                    try:
                        os.link(temporary, path)
                    except FileExistsError:
                        continue
                    self.event({"direction": "received", "title": path.name, "kind": "file", "device": device})
                    return path.name
                raise ValueError("Too many files already have this name.")
            finally:
                temporary.unlink(missing_ok=True)

    def text_content(self, event, limit=None):
        if "text" in event:  # Activity entries saved by earlier releases.
            return event["text"] if limit is None else event["text"][:limit]
        identifier = event.get("text_id", "")
        if not ITEM_ID.fullmatch(identifier):
            raise ValueError("This text is unavailable.")
        with (self.state / "texts" / (identifier + ".txt")).open(encoding="utf-8") as source:
            return source.read() if limit is None else source.read(limit)

    def relay(self, source, name, size, kind, expected, recipient, sender):
        limit = None if kind == "text" else MAX_FILE
        if size < 0 or (limit is not None and size > limit) or not DIGEST.fullmatch(expected):
            raise ValueError("The file size or checksum is invalid.")
        with tempfile.TemporaryFile(dir=self.state) as temporary:
            actual = stream_exact(source, temporary, size)
            if not hmac.compare_digest(actual, expected):
                raise ValueError("Checksum mismatch. Nothing was queued.")
            temporary.seek(0)
            mime = "text/plain" if kind == "text" else "application/octet-stream"
            if name.lower().endswith(".apk"):
                mime = "application/vnd.android.package-archive"
            item = self.enqueue(temporary, name, mime, size, kind, recipient)
        self.event({"direction": "received", "title": "Forwarded " + item["name"],
                    "kind": kind, "device": sender})
        return item["name"]


class DropServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True

    def __init__(self, store):
        self.store = store
        self.tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        self.tls.minimum_version = ssl.TLSVersion.TLSv1_2
        self.tls.load_cert_chain(store.certificate, store.key)
        self.slots = threading.BoundedSemaphore(8)
        super().__init__((store.host, store.port), Handler)
        store.port = self.server_port

    def process_request(self, request, address):
        if not self.slots.acquire(blocking=False):
            self.shutdown_request(request)
            return
        try:
            super().process_request(request, address)
        except BaseException:
            self.slots.release()
            raise

    def process_request_thread(self, request, address):
        try:
            request.settimeout(25)
            with self.tls.wrap_socket(request, server_side=True) as encrypted:
                super().process_request_thread(encrypted, address)
        except (OSError, ssl.SSLError):
            request.close()
        finally:
            self.slots.release()


class Handler(BaseHTTPRequestHandler):
    server_version = "PocketDrop/1"
    sys_version = ""

    def log_message(self, _format, *_args):
        pass

    def reply(self, status, value):
        body = json.dumps(value, ensure_ascii=False).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def handle_request(self):
        store = self.server.store
        method, route = self.command, self.path
        bearer = self.headers.get("Authorization", "")
        token = bearer.removeprefix("Bearer ") if bearer.startswith("Bearer ") else ""
        if method == "POST" and route == "/v1/pair":
            name = unquote(self.headers.get("X-Device", "Android phone"))
            paired = store.pair(token, safe_name(name))
            self.reply(200, {"token": paired}) if paired else self.reply(403, {"error": "Pairing code expired or invalid."})
            return
        device = store.authenticate(token)
        if device is None:
            self.reply(401, {"error": "Pair this phone again from the Ubuntu companion."})
            return
        identifier, label = device
        if method == "GET" and route == "/v1/items":
            self.reply(200, {"items": store.outgoing(identifier)})
        elif method == "GET" and route == "/v1/devices":
            self.reply(200, {"devices": [
                {"id": key, "label": name} for key, name in store.devices().items() if key != identifier
            ]})
        elif method == "POST" and route == "/v1/upload":
            kind = self.headers.get("X-Kind")
            if kind not in ("text", "file") or self.headers.get("Transfer-Encoding"):
                self.reply(400, {"error": "Unsupported transfer type."})
                return
            size = int(self.headers.get("Content-Length", "-1"))
            name = unquote(self.headers.get("X-Name", ""))
            recipient = self.headers.get("X-Recipient", "")
            if recipient:
                if recipient == identifier or recipient not in store.devices():
                    self.reply(400, {"error": "Choose another paired device."})
                    return
                saved = store.relay(self.rfile, name, size, kind, self.headers.get("X-SHA256", ""),
                                    recipient, label)
            else:
                saved = store.receive(self.rfile, name, size, kind, self.headers.get("X-SHA256", ""), label)
            self.reply(201, {"saved": saved})
        elif route.startswith("/v1/items/") and method in ("GET", "DELETE"):
            item_id = route.removeprefix("/v1/items/")
            if not ITEM_ID.fullmatch(item_id):
                self.reply(404, {"error": "Transfer not found."})
                return
            if method == "DELETE":
                store.remove(item_id, identifier)
                self.reply(200, {"ok": True})
                return
            item = store.item(item_id, identifier)
            if item is None:
                self.reply(404, {"error": "Transfer not found."})
                return
            metadata, source = item
            with source:
                self.send_response(200)
                self.send_header("Content-Type", "application/octet-stream")
                self.send_header("Content-Length", str(metadata["size"]))
                self.send_header("X-Name", quote(metadata["name"], safe=""))
                self.send_header("Cache-Control", "no-store")
                self.end_headers()
                shutil.copyfileobj(source, self.wfile, CHUNK)
        else:
            self.reply(404, {"error": "Transfer not found."})

    def do_GET(self):
        self.dispatch()

    def do_POST(self):
        self.dispatch()

    def do_DELETE(self):
        self.dispatch()

    def dispatch(self):
        try:
            self.handle_request()
        except (ValueError, UnicodeError) as error:
            self.reply(400, {"error": str(error)})
        except (BrokenPipeError, ConnectionResetError, TimeoutError, ssl.SSLError):
            pass
        except OSError:
            self.reply(500, {"error": "Ubuntu couldn’t read or save this transfer."})
