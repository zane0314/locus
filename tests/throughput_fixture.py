#!/usr/bin/env python3
"""Deterministic local throughput fixture: high-speed HTTP stream (19180) + SOCKS5 relay (19181)."""
import http.server
import select
import socket
import socketserver
import struct
import threading

CHUNK = b"L" * (64 * 1024)
TOTAL_BYTES = 16 * 1024 * 1024  # 16 MiB per stream


class StreamHandler(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        self.send_response(200)
        self.send_header("Content-Type", "application/octet-stream")
        self.send_header("Content-Length", str(TOTAL_BYTES))
        self.end_headers()
        sent = 0
        try:
            while sent < TOTAL_BYTES:
                n = min(len(CHUNK), TOTAL_BYTES - sent)
                self.wfile.write(CHUNK[:n])
                sent += n
        except OSError:
            pass

    def log_message(self, format, *args):
        pass


class ThreadedHTTP(socketserver.ThreadingMixIn, http.server.HTTPServer):
    allow_reuse_address = True
    daemon_threads = True


class Socks5Handler(socketserver.StreamRequestHandler):
    def handle(self):
        try:
            head = self.rfile.read(2)
            if len(head) < 2 or head[0] != 5:
                return
            self.rfile.read(head[1])
            self.wfile.write(b"\x05\x00")
            req = self.rfile.read(4)
            if len(req) < 4 or req[1] != 1:
                return
            atyp = req[3]
            if atyp == 1:
                host = socket.inet_ntoa(self.rfile.read(4))
            elif atyp == 3:
                ln = self.rfile.read(1)[0]
                host = self.rfile.read(ln).decode()
            elif atyp == 4:
                host = socket.inet_ntop(socket.AF_INET6, self.rfile.read(16))
            else:
                return
            port = struct.unpack("!H", self.rfile.read(2))[0]
            if host == "203.0.113.10":
                host = "127.0.0.1"
            remote = socket.create_connection((host, port), timeout=5)
            remote.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            self.connection.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            self.wfile.write(b"\x05\x00\x00\x01\x00\x00\x00\x00\x00\x00")
            sockets = [self.connection, remote]
            while True:
                r, _, _ = select.select(sockets, [], [], 10)
                if not r:
                    break
                for s in r:
                    data = s.recv(65536)
                    if not data:
                        remote.close()
                        return
                    (remote if s is self.connection else self.connection).sendall(data)
        except OSError:
            pass


class ThreadedSocks(socketserver.ThreadingMixIn, socketserver.TCPServer):
    allow_reuse_address = True
    daemon_threads = True


if __name__ == "__main__":
    httpd = ThreadedHTTP(("0.0.0.0", 19180), StreamHandler)
    socks = ThreadedSocks(("0.0.0.0", 19181), Socks5Handler)
    threading.Thread(target=httpd.serve_forever, daemon=True).start()
    print("THROUGHPUT_FIXTURE_READY", flush=True)
    socks.serve_forever()
