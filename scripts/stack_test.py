"""Black-box exercise against the packaged app. Only paid inference is replaced."""
import hashlib
import json
import os
import secrets
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

BASE = "http://127.0.0.1:9090"
FACT = "项目会议决定延期发布"
SEEN = set()


def complete(request):
    prompt = request["messages"][-1]["content"]
    if "的 Planner" in prompt:
        return {"understoodGoal": "会议决定", "tasks": ["提取会议决定"]}
    if "的 Executor" in prompt:
        return {"title": "会议纪要", "conclusions": [FACT],
                "evidence": [{"timestampMs": 500, "claim": FACT, "content": FACT, "source": "ASR"}],
                "suggestions": ["重新确认日期"]}
    if "的 Critic" in prompt:
        return {"passed": True, "feedback": [], "missingRequirements": [],
                "unsupportedClaims": [], "requiredTimestamps": []}
    if "segmentSummary" in prompt:
        return {"segmentSummary": FACT, "keywords": ["会议", "延期"]}
    if "semanticQuery" in prompt:
        return {"semanticQuery": "延期发布", "keywords": ["延期"], "visualKeywords": []}
    if "GENERAL" in prompt:
        return {"mode": "GENERAL", "reason": "会议"}
    return {"answer": FACT}


class Models(BaseHTTPRequestHandler):
    def do_POST(self):
        payload = self.rfile.read(int(self.headers["Content-Length"]))
        SEEN.add(self.path)
        if self.path == "/transcribe":
            data = {"text": FACT}
        elif self.path == "/v1/embeddings":
            data = {"data": [{"index": 0, "embedding": [0.1, 0.8, 0.2]}]}
        else:
            reply = json.dumps(complete(json.loads(payload)), ensure_ascii=False)
            data = {"id": "fixture", "object": "chat.completion", "model": "fixture",
                    "created": int(time.time()), "usage": {"prompt_tokens": 80,
                    "completion_tokens": 40, "total_tokens": 120}, "choices": [
                        {"index": 0, "message": {"role": "assistant", "content": reply},
                         "finish_reason": "stop"}]}
        body = json.dumps(data).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)


def api(path, method="GET", body=None, *, file=None, **params):
    headers = {"Authorization": "Bearer " + token} if token else {}
    if path == "/analysis/ai":
        headers["traceparent"] = "00-" + "c" * 32 + "-" + "d" * 16 + "-01"
    if body is not None:
        headers["Content-Type"] = "application/json"
        body = json.dumps(body).encode()
    if file is not None:
        headers["Content-Type"] = "multipart/form-data; boundary=partBoundary"
        body = (b'--partBoundary\r\nContent-Disposition: form-data; name="file"; filename="video.mp4"\r\n'
                b'Content-Type: video/mp4\r\n\r\n' + file + b'\r\n--partBoundary--\r\n')
    url = BASE + path + "?" + urllib.parse.urlencode(params)
    print(method, path)
    with urllib.request.urlopen(urllib.request.Request(url, body, headers, method=method), timeout=95) as response:
        if path.endswith("-events"):
            for line in response:
                if line.startswith(b"data:"):
                    event = json.loads(line[5:])
                    print("event", event.get("stage"), event.get("sequence"))
                    if event["state"] == "FAILED":
                        raise AssertionError(event["message"])
                    if event["state"] == "COMPLETED":
                        return event
            raise AssertionError("no terminal event")
        if path.endswith("download"):
            return response.read()
        data = json.load(response)
        assert data["code"] == 0, data["message"]
        return data.get("data")


def wait_ready():
    for _ in range(100):
        if process.poll() is not None:
            raise RuntimeError("server exited before readiness")
        try:
            with urllib.request.urlopen(BASE + "/ready", timeout=4) as response:
                if response.status == 200:
                    return
        except OSError:
            time.sleep(1)
    raise TimeoutError("server not ready")


def docker(*args):
    return subprocess.run(["docker", "compose", *args], check=True, timeout=90)


def exercise():
    global token
    wait_ready()
    account = {"username": "integration", "nickname": "Test", "password": secrets.token_hex(12)}
    api("/user/register", "POST", account)
    token = api("/user/login", "POST", account)["token"]
    video = Path("sample.mp4").read_bytes()
    digest = hashlib.sha256(hashlib.sha256(video).digest()).hexdigest()
    session = api("/media/init-upload", "POST", filename="sample.mp4", totalChunks=1,
                  fingerprint=digest, size=len(video))
    for _ in range(2):
        api("/media/upload-chunk", "POST", uploadId=session, chunkIndex=0, totalChunks=1, file=video)
    assert api("/media/upload-status", uploadId=session, fingerprint=digest) == [0]
    media = api("/media/complete-upload", "POST", uploadId=session)["id"]
    assert media == api("/media/complete-upload", "POST", uploadId=session)["id"]
    assert len(api("/media/list")) == 1
    assert api("/media/playback", id=media)
    assert len(api("/analysis/download", id=media)) > 100
    api("/analysis/transcribe", "POST", id=media)
    assert FACT in api("/analysis/transcription-events", id=media)["result"]
    goal = {"id": media, "goal": "会议决定", "mode": "GENERAL"}
    docker("stop", "-t", "5", "rmqbroker")
    try:
        api("/analysis/ai", "POST", **goal)
        assert api("/analysis/analysis-status", **goal)["state"] in ("QUEUED", "PROCESSING")
    finally:
        docker("start", "rmqbroker")
    wait_ready()
    assert FACT in api("/analysis/analysis-events", **goal)["result"]
    assert api("/analysis/analysis-status", **goal)["state"] == "COMPLETED"
    assert api("/analysis/agent-plan", **goal)["tasks"]
    assert api("/analysis/agent-evaluation", **goal)["criticPassed"]
    trace = api("/analysis/agent-trace", **goal)
    assert trace["traceId"] and trace["distributedTraceId"] == "c" * 32
    assert trace["counters"]["inputTokensReported"] >= 80
    try:
        urllib.request.urlopen(BASE + "/ops/metrics", timeout=5)
        raise AssertionError("metrics must require authentication")
    except urllib.error.HTTPError as exc:
        assert exc.code == 401
    req = urllib.request.Request(BASE + "/ops/metrics", headers={"Authorization": "Bearer " + os.environ["METRICS_TOKEN"]})
    with urllib.request.urlopen(req, timeout=5) as response:
        metrics = dict(line.split() for line in response.read().decode().splitlines() if not line.startswith("#"))
        assert int(metrics["dovideo_model_tokens_total"]) > 0
        assert int(metrics["dovideo_dispatch_errors_total"]) > 0
    assert api("/analysis/evidence-search", id=media, query="延期发布")
    assert FACT in api("/analysis/evidence-detail", id=media, startMs=0)["transcript"]
    vector = urllib.request.Request(os.environ["QDRANT_URL"] + "/collections/video_chunks",
                                    headers={"api-key": os.environ["QDRANT_API_KEY"]})
    with urllib.request.urlopen(vector, timeout=5) as response:
        assert json.load(response)["result"]["points_count"] > 0
    feedback = {"mediaId": media, "goal": goal["goal"], "rating": 1}
    api("/analysis/agent-feedback", "POST", feedback)
    assert api("/analysis/agent-feedback", id=media)
    api("/analysis/agent-revise", "POST", {**feedback, "correctedTasks": ["核对发布日期"]})
    assert FACT in api("/analysis/analysis-events", **goal)["result"]
    assert FACT in api("/analysis/follow-up", "POST", {**goal, "question": "发布计划如何"})
    assert {"/transcribe", "/v1/embeddings", "/v1/chat/completions"} <= SEEN
    api("/media/delete", "DELETE", id=media)
    assert not api("/media/list")
    api("/user/logout", "POST")
    print("PASS: upload, broker outage, replay, SSE, vector search, revision, deletion")


if __name__ == "__main__":
    token = ""
    subprocess.run(["ffmpeg", "-v", "error", "-f", "lavfi", "-i", "color=s=320x240:r=10",
                    "-f", "lavfi", "-i", "sine=frequency=440", "-t", "2", "-c:v", "mpeg4",
                    "-c:a", "aac", "sample.mp4"], check=True)
    models = ThreadingHTTPServer(("127.0.0.1", 18997), Models)
    threading.Thread(target=models.serve_forever, daemon=True).start()
    agent = "-javaagent:" + os.environ["JACOCO_AGENT"] + "=includes=com.example.server.*,append=true,destfile=" + os.environ["COVERAGE"]
    with open("server.log", "wb") as log:
        process = subprocess.Popen(["java", agent, "-jar", sys.argv[1]], stdout=log, stderr=log)
        try:
            exercise()
        except Exception:
            for line in Path("server.log").read_text(errors="replace").splitlines()[-180:]:
                if "WARN" in line or "ERROR" in line or "Caused by:" in line or "Exception" in line:
                    print(line.split("?")[0][:350])
            raise
        finally:
            process.terminate()
            process.wait(timeout=65)
            models.shutdown()
