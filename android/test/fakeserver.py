#!/usr/bin/env python3
"""Stand-in for the FabricLink usage endpoints in the emulator test: registers
any device and appends every report (JSON) to a file, one per line.

    fakeserver.py <reports.jsonl> [port]
"""
import json, sys
from http.server import BaseHTTPRequestHandler, HTTPServer

OUT = sys.argv[1]
PORT = int(sys.argv[2]) if len(sys.argv) > 2 else 18080


class Handler(BaseHTTPRequestHandler):
    def do_POST(self):
        body = self.rfile.read(int(self.headers.get("Content-Length", 0)))
        if self.path == "/client/v1/devices":
            out = json.dumps({"device": "0123456789abcdef", "token": "it-token"}).encode()
            self.send_response(201)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(out)))
            self.end_headers()
            self.wfile.write(out)
        elif self.path == "/client/v1/telemetry" and self.headers.get("Authorization") == "Bearer it-token":
            with open(OUT, "ab") as f:
                f.write(body + b"\n")
            self.send_response(204)
            self.end_headers()
        else:
            self.send_response(404)
            self.end_headers()

    def log_message(self, *args):
        pass


HTTPServer(("127.0.0.1", PORT), Handler).serve_forever()
