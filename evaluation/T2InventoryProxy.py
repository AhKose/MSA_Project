import http.client
import json
import re
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlsplit


RELEASE = re.compile(r"/api/reservations/([0-9a-f-]{36})/release")
HOP_HEADERS = {"connection", "keep-alive", "proxy-connection", "transfer-encoding", "upgrade", "http2-settings"}


class InventoryProxy(BaseHTTPRequestHandler):
    lock = threading.Lock()
    fault = {"orderId": None, "phase": "off", "upstreamStatus": None}

    def log_message(self, *args):
        pass

    def reply(self, status, data=b"", content_type=None):
        self.send_response(status)
        if content_type:
            self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        if data:
            self.wfile.write(data)

    def request_body(self):
        if self.headers.get("Transfer-Encoding", "").lower() != "chunked":
            return self.rfile.read(int(self.headers.get("Content-Length", "0")))

        chunks = []
        while True:
            line = self.rfile.readline()
            size = int(line.split(b";", 1)[0], 16)
            if not size:
                # Consume any trailer fields before forwarding the decoded body.
                while self.rfile.readline() not in (b"\r\n", b"\n", b""):
                    pass
                return b"".join(chunks)
            chunks.append(self.rfile.read(size))
            if self.rfile.read(2) != b"\r\n":
                raise ValueError("Invalid chunk terminator")

    def forward(self):
        path = urlsplit(self.path).path
        try:
            body = self.request_body()
        except ValueError:
            self.reply(400)
            return
        if path == "/__study/fault":
            with self.lock:
                if self.command == "PUT":
                    control = json.loads(body)
                    if control.get("orderId"):
                        self.fault.update(orderId=control["orderId"], phase="armed", upstreamStatus=None)
                    else:
                        self.fault["phase"] = "off"
                state = json.dumps(self.fault).encode()
            self.reply(200, state, "application/json")
            return

        target = RELEASE.fullmatch(path) if self.command == "POST" else None
        with self.lock:
            phase = self.fault["phase"] if target and target[1] == self.fault["orderId"] else "off"
            if phase == "armed":
                self.fault["phase"] = "forwarding"
        if phase in {"forwarding", "dropped"}:
            self.reply(503)
            return

        conn = http.client.HTTPConnection("inventory", 8080, timeout=8)
        try:
            headers = {name: value for name, value in self.headers.items()
                       if name.lower() not in HOP_HEADERS | {"host"}}
            conn.request(self.command, self.path, body=body, headers=headers)
            response = conn.getresponse()
            data = response.read()
            status = response.status
            content_type = response.getheader("Content-Type")
        except (OSError, http.client.HTTPException):
            status, data, content_type = 503, b"", None
        finally:
            conn.close()

        if phase == "armed":
            with self.lock:
                self.fault["upstreamStatus"] = status
                self.fault["phase"] = "dropped" if 200 <= status < 300 else "armed"
            if 200 <= status < 300:
                self.close_connection = True
                return
        self.reply(status, data, content_type)

    do_GET = do_POST = do_PUT = do_DELETE = do_PATCH = forward


if __name__ == "__main__":
    ThreadingHTTPServer(("0.0.0.0", 8080), InventoryProxy).serve_forever()
