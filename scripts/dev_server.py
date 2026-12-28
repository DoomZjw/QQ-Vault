#!/usr/bin/env python3
"""Dev preview server: serves app/assets/web + data/preview vault + media preview subset."""
import json, os, sys, mimetypes
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, unquote

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
WEB = os.path.join(ROOT, "app", "assets", "web")
PREVIEW = os.path.join(ROOT, "data", "preview")
MEDIA = os.environ.get("QQVAULT_DEV_MEDIA", os.path.join(ROOT, "data", "media-preview"))
SETTINGS = os.path.join(PREVIEW, "settings.json")

class Handler(BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def _send(self, code, body=b"", ctype="application/octet-stream", extra=None):
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        if extra:
            for k, v in extra.items(): self.send_header(k, v)
        self.end_headers()
        try: self.wfile.write(body)
        except Exception: pass

    def _file(self, path, ctype=None):
        if not os.path.isfile(path):
            return self._send(404, b"not found", "text/plain; charset=utf-8")
        ctype = ctype or mimetypes.guess_type(path)[0] or "application/octet-stream"
        try:
            with open(path, "rb") as f: body = f.read()
        except Exception as e:
            return self._send(500, str(e).encode(), "text/plain")
        self._send(200, body, ctype)

    def _json(self, obj, code=200):
        self._send(code, json.dumps(obj, ensure_ascii=False).encode("utf8"), "application/json; charset=utf-8")

    def do_GET(self):
        path = unquote(urlparse(self.path).path)
        if path == "/api/status":
            return self._json({"mode": "preview", "syncing": False, "log": [], "error": None})
        if path == "/api/discover-status":
            return self._json({"running": False, "phase": "", "log": [], "error": None})
        if path == "/api/task-status":
            return self._json({"running": False, "kind": "", "title": "", "phase": "", "done": 0, "total": 0, "bytes": 0, "summary": "", "error": None})
        if path == "/api/app-info":
            return self._json({"ok": True, "version": "1.3.4", "author": "DoomZjw", "repo": "DoomZjw/QQ-Vault"})
        if path == "/api/settings":
            try: return self._json(json.load(open(SETTINGS)))
            except Exception: return self._json({})
        if path == "/api/stats":
            return self._json({"ok": True, "totalBytes": 0, "totalMedia": 0, "ignoredCount": 0, "profiles": []})
        if path == "/api/ignored-media":
            try: cur = json.load(open(SETTINGS))
            except Exception: cur = {}
            return self._json({"ok": True, "items": cur.get("ignoredMedia", [])})
        if path.startswith("/vault/"):
            rel = path[len("/vault/"):]
            if "/media/" in rel:
                name = os.path.basename(rel)
                return self._file(os.path.join(MEDIA, name))
            return self._file(os.path.join(PREVIEW, rel))
        # web assets
        rel = path.lstrip("/") or "index.html"
        full = os.path.normpath(os.path.join(WEB, rel))
        if not full.startswith(WEB):
            return self._send(403, b"forbidden", "text/plain")
        self._file(full)

    def do_POST(self):
        path = urlparse(self.path).path
        n = int(self.headers.get("Content-Length", "0") or 0)
        body = self.rfile.read(n) if n else b"{}"
        if path == "/api/sync":
            return self._json({"started": False, "error": "这是网页预览版，同步功能在 App 里可用"}, 200)
        if path == "/api/settings":
            try:
                data = json.loads(body.decode("utf8"))
                cur = {}
                try: cur = json.load(open(SETTINGS))
                except Exception: pass
                cur.update(data)
                json.dump(cur, open(SETTINGS, "w"), ensure_ascii=False)
                return self._json({"ok": True})
            except Exception as e:
                return self._json({"ok": False, "error": str(e)}, 400)
        if path == "/api/ignored-media":
            try:
                data = json.loads(body.decode("utf8"))
                cur = {}
                try: cur = json.load(open(SETTINGS))
                except Exception: pass
                ig = cur.get("ignoredMedia", [])
                act = data.get("action")
                if act == "clear": ig = []
                elif act == "remove": ig = [x for x in ig if x != data.get("md5")]
                cur["ignoredMedia"] = ig
                json.dump(cur, open(SETTINGS, "w"), ensure_ascii=False)
                return self._json({"ok": True, "items": ig})
            except Exception as e:
                return self._json({"ok": False, "error": str(e)}, 400)
        return self._json({"ok": False}, 404)

if __name__ == "__main__":
    port = int(os.environ.get("DEV_PORT", "8765"))
    srv = ThreadingHTTPServer(("127.0.0.1", port), Handler)
    print("dev server http://127.0.0.1:%d" % port, flush=True)
    srv.serve_forever()
