"""Exercise the opt-in model evaluator without a provider account."""
import json
import os
from pathlib import Path
import subprocess
import sys
import threading
import unittest
from http.server import BaseHTTPRequestHandler, HTTPServer

CLI = Path(__file__).with_name("evaluate-claims.py")


class ModelFixture(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_POST(self):
        if self.path != "/v1/chat/completions" or self.headers.get("Authorization") != "Bearer fixture":
            self.send_error(400)
            return
        payload = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        item = json.loads(payload["messages"][-1]["content"])
        self.server.calls.append(item)
        accept = item["source"] == item["claim"] or self.server.always_accept
        verdict = "SUPPORTED" if accept else "CONTRADICTED"
        if getattr(self.server, "semantic", False):
            verdict = ["SUPPORTED", "CONTRADICTED", "INSUFFICIENT"][(len(self.server.calls) - 1) % 3]
            if self.server.conflate and verdict == "INSUFFICIENT":
                verdict = "CONTRADICTED"
        body = json.dumps({"choices": [{"message": {"content": verdict}}],
                           "usage": {"total_tokens": 25}}).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)


class EvaluateClaimsTest(unittest.TestCase):
    def test_opt_in_budget_and_false_accept(self):
        with HTTPServer(("127.0.0.1", 0), ModelFixture) as server:
            server.calls = []
            server.always_accept = False
            worker = threading.Thread(target=server.serve_forever, daemon=True)
            worker.start()
            try:
                env = dict(os.environ, SILICONFLOW_API_KEY="fixture", NO_PROXY="127.0.0.1",
                           no_proxy="127.0.0.1", PYTHONUTF8="1",
                           SILICONFLOW_BASE_URL=f"http://127.0.0.1:{server.server_port}/v1")
                def evaluate(*args):
                    return subprocess.run([sys.executable, str(CLI), "--limit", "1", *args],
                                          env=env, capture_output=True, timeout=10, encoding="utf8")

                dry = evaluate()
                self.assertEqual(dry.returncode, 0, dry.stderr)
                self.assertEqual(json.loads(dry.stdout)["requests"], 0)
                self.assertEqual(server.calls, [])
                good = evaluate("--live")
                self.assertEqual(good.returncode, 0, good.stderr)
                self.assertEqual(len(server.calls), 2)
                result = next(iter(json.loads(good.stdout.partition("\n")[2]).values()))
                self.assertEqual(result["correct"], 2)
                self.assertEqual(result["reported_tokens"], 50)
                server.always_accept = True
                bad = evaluate("--live")
                self.assertEqual(bad.returncode, 1)
                self.assertIn('"false_accept": 1', bad.stdout)

                server.calls.clear()
                server.semantic = True
                server.conflate = False
                dry = evaluate("--semantic", "--limit", "8")
                self.assertEqual(dry.returncode, 0, dry.stderr)
                manifest = json.loads(dry.stdout)
                self.assertEqual(len(manifest["categories"]), 8)
                self.assertEqual(manifest["claims"], 24)
                self.assertEqual(server.calls, [])
                run = evaluate("--semantic", "--live")
                self.assertEqual(run.returncode, 0, run.stderr)
                self.assertEqual(len(server.calls), 3)
                self.assertTrue(all(item["source"] != item["claim"] for item in server.calls))
                server.conflate = True
                bad = evaluate("--semantic", "--live")
                self.assertEqual(bad.returncode, 1)
                self.assertIn('"wrong_negative_reason": 1', bad.stdout)
                self.assertEqual(server.calls[:3], server.calls[3:])
            finally:
                server.shutdown()
                worker.join()


if __name__ == "__main__":
    unittest.main()
