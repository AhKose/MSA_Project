"""Forward Inventory POSTs, optionally dropping successful release responses after the upstream commits."""

from http.client import HTTPConnection, HTTPException
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path


DROP_RELEASE_RESPONSES = Path("/tmp/drop-release-responses")


class InventoryProxy(BaseHTTPRequestHandler):
    def do_POST(self):
        upstream = HTTPConnection("inventory", 8080, timeout=5)
        content_type = self.headers.get("Content-Type", "application/json")
        drop_response = self.path.endswith("/release") and DROP_RELEASE_RESPONSES.exists()
        try:
            upstream.request("POST", self.path, self.read_body(), {"Content-Type": content_type})
            response = upstream.getresponse()
            body = response.read()
        except (OSError, HTTPException):
            self.send_error(503, "Inventory unavailable")
            return
        finally:
            upstream.close()

        if drop_response and response.status == 200:
            self.close_connection = True
            return

        self.send_response(response.status)
        self.send_header("Content-Type", response.getheader("Content-Type", "application/json"))
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def read_body(self):
        if self.headers.get("Transfer-Encoding", "").lower() != "chunked":
            return self.rfile.read(int(self.headers.get("Content-Length", 0)))

        chunks = []
        while length := int(self.rfile.readline(), 16):
            chunks.append(self.rfile.read(length))
            self.rfile.read(2)  # CRLF after each chunk.
        return b"".join(chunks)


if __name__ == "__main__":
    ThreadingHTTPServer(("0.0.0.0", 8080), InventoryProxy).serve_forever()
