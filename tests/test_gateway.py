"""Exercise the real Linux executable against a deterministic loopback TV."""
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from threading import Event, Thread
from concurrent.futures import ThreadPoolExecutor
import time
import unittest
from urllib.error import HTTPError
from urllib.request import Request, urlopen


BINARY = Path(os.environ.get("CATHODE_BIN", "build/cathode")).resolve()
TOKEN = secrets.token_hex(32)
STATE = dict(power=True, active_app="com.example.tv", volume=7, muted=False, connected=True)
NODE = dict(id="native:42", label="Severance", role="Button", visible=True,
            bounds=[10, 20, 200, 300], clickable=True, focusable=True, focused=False)


class TV(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def do_GET(self):
        body = self.rfile.read(int(self.headers.get("Content-Length", "0")))
        self.server.calls.append((self.path, json.loads(body or b"{}")))
        status, result = 200, {"ok": True}
        if self.path == "/state":
            result = STATE
        elif self.path == "/tree":
            if self.server.stall:
                self.server.entered.set()
                self.server.resume.wait(2)
                return
            if self.server.unavailable:
                status, result = 503, {"error": "inspection_unavailable"}
            else:
                result = [NODE, {**NODE, "visible": False}, {**NODE, "bounds": [0] * 4}]
        elif self.path == "/action":
            if self.server.legacy and json.loads(body)["action"] == "focus":
                status, result = 501, {"error": "action_unsupported"}
            else:
                result = {"ok": self.server.legacy or json.loads(body)["action"] == "focus"}
        elif self.path.startswith("/screenshot?"):
            result = {"data": "YWJj", "mimeType": "image/jpeg"}
        elif self.path not in {"/launch", "/keys", "/text", "/wait"}:
            status, result = 404, {"error": "bad_path"}
        data = json.dumps(result).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    do_POST = do_GET


class Gateway(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        # Bind the fixture first. Never send test actions to a real sidecar.
        tv = cls.tv = ThreadingHTTPServer(("127.0.0.1", 8788), TV)
        cls.addClassCleanup(tv.server_close)
        Thread(target=tv.serve_forever, daemon=True).start()
        cls.addClassCleanup(tv.shutdown)
        with socket.socket() as s:
            s.bind(("127.0.0.1", 0))
            port = s.getsockname()[1]
        cls.url = f"http://127.0.0.1:{port}/mcp"
        cls.proc = subprocess.Popen([BINARY], env={
            "CATHODE_REMOTE_MODE": "sidecar",
            "CATHODE_BIND": "127.0.0.1", "CATHODE_PORT": str(port), "CATHODE_TOKEN": TOKEN,
        })
        cls.addClassCleanup(cls.proc.wait, 5)
        cls.addClassCleanup(cls.proc.terminate)
        for _ in range(100):
            if cls.proc.poll() is not None:
                raise RuntimeError("gateway exited during startup")
            try:
                with socket.create_connection(("127.0.0.1", port), timeout=.1):
                    return
            except OSError:
                time.sleep(.02)
        raise RuntimeError("gateway never accepted connections")

    def setUp(self):
        self.tv.calls = []
        self.tv.unavailable = self.tv.stall = self.tv.legacy = False
        self.tv.entered = Event()
        self.tv.resume = Event()

    def rpc(self, method, params=None, **headers):
        body = dict(jsonrpc="2.0", method=method, params=params or {})
        if not method.startswith("notifications/"):
            body["id"] = 42
        request = Request(self.url, json.dumps(body).encode(), {
            "Content-Type": "application/json", "Accept": "application/json, text/event-stream",
            "Authorization": f"Bearer {TOKEN}", **headers,
        })
        with urlopen(request, timeout=4) as response:
            if "id" not in body:
                self.assertEqual(response.status, 202)
                return
            payload = json.load(response)
            self.assertEqual(payload["id"], 42)
            return payload["result"]

    def tool(self, name, **args):
        return self.rpc("tools/call", dict(name=name, arguments=args))

    def evaluate(self, code, **extra):
        output = self.tool("tv_eval", code=code, **extra)
        self.assertFalse(output.get("isError"), output)
        return output["structuredContent"]

    def test_auth_and_discovery(self):
        for headers in (dict(Authorization="Bearer wrong"), dict(Origin="https://example.org")):
            with self.assertRaises(HTTPError) as error:
                self.rpc("tools/list", **headers)
            self.assertIn(error.exception.code, (401, 403))
        response = self.rpc("initialize", dict(protocolVersion="2025-11-25",
                            capabilities={}, clientInfo={"name": "test", "version": "1"}))
        self.assertEqual(response["protocolVersion"], "2025-11-25")
        self.rpc("notifications/initialized")
        self.assertCountEqual([x["name"] for x in self.rpc("tools/list")["tools"]],
                              ["tv_state", "tv_eval", "tv_screenshot"])

    def test_cached_state_and_image(self):
        self.assertEqual(self.tool("tv_state")["structuredContent"], STATE)
        image = self.tool("tv_screenshot", max_width=640)["content"][0]
        self.assertEqual((image["type"], image["mimeType"], image["data"]),
                         ("image", "image/jpeg", "YWJj"))
        self.assertEqual(self.tv.calls[-1][0], "/screenshot?max_width=640")

    def test_single_turn(self):
        result = self.evaluate("""
            tv.launch("com.example.tv")
            tv.wait_for_app("com.example.tv", 500)
            tv.keys({"RIGHT", "CENTER"})
            tv.text("Severance", true)
            tv.sleep(1)
            local nodes = tv.wait_for_text("Severance", 500)
            assert(#nodes == 1 and nodes[1].focused == false)
            print(nodes[1].label)
            tv.click(nodes[1].ref)
            return {title=nodes[1].label, volume=tv.state().volume}
        """)
        self.assertEqual(result["result"], {"title": "Severance", "volume": 7})
        self.assertEqual(result["logs"], ["Severance"])
        self.assertGreaterEqual(result["elapsed_ms"], 0)
        self.assertEqual(self.tv.calls, [
            ("/state", {}),
            ("/launch", {"target": "com.example.tv"}), ("/state", {}),
            ("/keys", {"keys": ["RIGHT", "CENTER"], "delay_ms": 40}),
            ("/text", {"text": "Severance", "submit": True}), ("/tree", {}),
            ("/action", {"id": "native:42", "action": "focus"}),
            ("/action", {"id": "native:42", "action": "click"}),
            ("/keys", {"keys": ["DPAD_CENTER"], "delay_ms": 40}), ("/state", {}),
        ])

    def test_isolation_and_limits(self):
        self.assertTrue(self.evaluate("x=1; return not (io or os or debug or package or loadfile)")["result"])
        self.assertTrue(self.evaluate("return x == nil")["result"])
        for code in ("while true do end", "tv.sleep(500)", "local a=tv.snapshot(); tv.snapshot(); tv.focus(a[1].ref)"):
            out = self.tool("tv_eval", code=code, timeout_ms=200)
            self.assertTrue(out.get("isError"), out)
        self.assertFalse(any(path == "/action" for path, _ in self.tv.calls))
        self.assertEqual(self.evaluate("return 42")["result"], 42)

    def test_upstream_click_without_focus_support(self):
        self.tv.legacy = True
        value = self.evaluate("return tv.click(tv.snapshot()[1].ref)")
        self.assertTrue(value["result"]["ok"])
        self.assertEqual(self.tv.calls[-1][1]["action"], "click")

    def test_stalled_evaluation_keeps_state_available_and_excludes_another_eval(self):
        self.tv.stall = True
        with ThreadPoolExecutor(max_workers=1) as pool:
            try:
                start = time.monotonic()
                task = pool.submit(self.tool, "tv_eval", code="return tv.snapshot()", timeout_ms=600)
                self.assertTrue(self.tv.entered.wait(1))
                self.assertEqual(self.tool("tv_state")["structuredContent"], STATE)
                blocked = self.tool("tv_eval", code="return tv.keys({'HOME'})")
                self.assertTrue(blocked.get("isError"), blocked)
                self.assertFalse(task.done())
                self.assertTrue(task.result(timeout=1).get("isError"))
                self.assertLess(time.monotonic() - start, 1.3)
                self.assertNotIn("/keys", [p for p, _ in self.tv.calls])
            finally:
                self.tv.resume.set()
        self.assertEqual(self.evaluate("return 1")["result"], 1)

    def test_inspection_down(self):
        self.tv.unavailable = True
        result = self.tool("tv_eval", code="return tv.snapshot()")
        self.assertTrue(result.get("isError"), result)
        self.assertIn("inspection_unavailable", str(result))
        self.evaluate("tv.keys({'BACK'}); return true")


if __name__ == "__main__":
    unittest.main()
