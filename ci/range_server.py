#!/usr/bin/env python3
"""Static file server with HTTP Range support and fault injection,
for the CI emulator download tests.

python3 -m http.server cannot be used: it ignores Range headers
and always answers 200, which would send Apps Updater's segmented
download down its single-stream fallback and the parallel/resume
paths would never be exercised in CI. This server answers a Range
request with 206 and exactly the requested slice, and a plain
request with the full body, serving one directory.

Fault injection via query parameters on the asset URL (v0.2.8,
for the resume tests):

  ?drop_always=<bytes>
      Every Range response is cut off after <bytes> of body: the
      headers promise the full slice, then the connection drops.
      The app retries each segment a bounded number of times,
      advancing by <bytes> per attempt, then reports the download
      incomplete with the partial kept. A later request without
      the parameter resumes from the stored offsets.
  ?ignore_range=1
      Range requests are answered 200 with the whole file, like a
      server without Range support. The app must detect this
      before writing anything at a segment offset and fall back
      to a single stream.

Every request is appended to the log file (third argument, when
given) as one line:

  GET <name> range=<start>-<end>|none status=<code> sent=<bytes>

so the test script can assert what was actually fetched -- in
particular that a resumed download does not re-fetch stored
ranges and that re-running a completed download fetches nothing.

Usage: range_server.py <port> <directory> [request-log]
"""
import os
import re
import sys
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlsplit

ROOT = os.path.abspath(sys.argv[2] if len(sys.argv) > 2 else ".")
LOG_PATH = sys.argv[3] if len(sys.argv) > 3 else None
LOG_LOCK = threading.Lock()


def log_request(name, range_text, status, sent):
    if not LOG_PATH:
        return
    line = f"GET {name} range={range_text} status={status} sent={sent}\n"
    with LOG_LOCK:
        with open(LOG_PATH, "a") as f:
            f.write(line)


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def do_GET(self):
        split = urlsplit(self.path)
        name = os.path.basename(split.path)
        query = parse_qs(split.query)
        path = os.path.join(ROOT, name)
        if not os.path.isfile(path):
            self.send_error(404)
            log_request(name, "none", 404, 0)
            return
        size = os.path.getsize(path)
        range_header = self.headers.get("Range")
        m = re.fullmatch(r"bytes=(\d+)-(\d*)", range_header or "")
        ignore_range = query.get("ignore_range", ["0"])[0] == "1"
        drop_always = query.get("drop_always", [None])[0]
        drop_after = int(drop_always) if drop_always else None

        if m and not ignore_range:
            start = int(m.group(1))
            end = int(m.group(2)) if m.group(2) else size - 1
            end = min(end, size - 1)
            if start > end:
                self.send_error(416)
                log_request(name, f"{start}-{end}", 416, 0)
                return
            length = end - start + 1
            self.send_response(206)
            self.send_header("Content-Type", "application/octet-stream")
            self.send_header("Content-Range", f"bytes {start}-{end}/{size}")
            self.send_header("Accept-Ranges", "bytes")
            self.send_header("Content-Length", str(length))
            self.end_headers()
            sent = self._send_slice(path, start, length, drop_after)
            log_request(name, f"{start}-{end}", 206, sent)
            return

        self.send_response(200)
        self.send_header("Content-Type", "application/octet-stream")
        self.send_header("Accept-Ranges", "bytes")
        self.send_header("Content-Length", str(size))
        self.end_headers()
        sent = self._send_slice(path, 0, size, None)
        log_request(name, "none", 200, sent)

    def _send_slice(self, path, start, length, drop_after):
        limit = length if drop_after is None else min(length, drop_after)
        sent = 0
        try:
            with open(path, "rb") as f:
                f.seek(start)
                remaining = limit
                while remaining > 0:
                    chunk = f.read(min(256 * 1024, remaining))
                    if not chunk:
                        break
                    self.wfile.write(chunk)
                    sent += len(chunk)
                    remaining -= len(chunk)
            self.wfile.flush()
        except (BrokenPipeError, ConnectionResetError):
            pass
        if drop_after is not None and sent < length:
            self.close_connection = True
            try:
                self.connection.shutdown(2)
            except OSError:
                pass
        return sent

    def log_message(self, *args):
        pass


if __name__ == "__main__":
    port = int(sys.argv[1] if len(sys.argv) > 1 else "8123")
    ThreadingHTTPServer(("0.0.0.0", port), Handler).serve_forever()
