"""Black-box exercise against the packaged app. Only paid inference is replaced."""
import hashlib
import json
import math
import os
import secrets
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

BASE = "http://127.0.0.1:9090"
FACT = "项目会议决定延期发布"
SEEN = set()
DRAFTS = []
EMPTY_PLANNER_SENT = threading.Event()
PAUSE_ASR = threading.Event()
STARTED_ASR = threading.Event()
RESUME_ASR = threading.Event()


def complete(request):
    prompt = request["messages"][-1]["content"]
    if "的 Planner" in prompt:
        return {"understoodGoal": "会议决定", "tasks": ["提取会议决定"]}
    if "的 Executor" in prompt:
        claim = FACT if DRAFTS else "项目会议决定按期发布"
        DRAFTS.append(claim)
        return {"title": "会议纪要", "conclusions": [claim],
                "evidence": [{"timestampMs": 500, "claim": claim, "content": FACT, "source": "ASR"}],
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
            if PAUSE_ASR.is_set():
                STARTED_ASR.set()
                RESUME_ASR.wait(timeout=40)
            data = {"text": FACT}
        elif self.path == "/v1/embeddings":
            data = {"data": [{"index": 0, "embedding": [0.1, 0.8, 0.2]}]}
        else:
            request = json.loads(payload)
            if "的 Planner" in request["messages"][-1]["content"] and not EMPTY_PLANNER_SENT.is_set():
                # The provider charged for this turn even though its response was blank.
                EMPTY_PLANNER_SENT.set()
                reply = "   "
            else:
                reply = json.dumps(complete(request), ensure_ascii=False)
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


def api(path, method="GET", body=None, *, file=None, verbose=True, **params):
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
    if verbose:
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


def runs(query="SELECT run_id FROM analysis_runs;"):
    result = subprocess.run(
        ["docker", "compose", "exec", "-T", "mysql", "sh", "-c",
         'MYSQL_PWD="$MYSQL_PASSWORD" mysql -u "$MYSQL_USER" -N -B "$MYSQL_DATABASE"'],
        input=query, capture_output=True, text=True,
        check=True, timeout=15)
    return result.stdout.splitlines()


def scrape():
    req = urllib.request.Request(BASE + "/ops/metrics", headers={"Authorization": "Bearer " + os.environ["METRICS_TOKEN"]})
    with urllib.request.urlopen(req, timeout=5) as response:
        return dict(line.split() for line in response.read().decode().splitlines() if not line.startswith("#"))


def measure_library(media):
    """Exercise the packaged app on loopback. Check correctness, log timing without a flaky gate."""
    workers, samples = 4, 128

    def read_page(_):
        start = time.perf_counter()
        rows = api("/media/list", verbose=False)
        elapsed_ms = (time.perf_counter() - start) * 1000
        assert len(rows) == 1 and rows[0]["id"] == media
        assert rows[0].keys() <= {"id", "filename", "status", "coverUrl", "uploadTime"}
        return elapsed_ms

    with ThreadPoolExecutor(max_workers=workers) as pool:
        list(pool.map(read_page, range(workers)))
        start = time.perf_counter()
        timings = sorted(pool.map(read_page, range(samples)))
        duration = time.perf_counter() - start
    percentiles = " ".join(
        f"p{q}={timings[math.ceil(samples * q / 100) - 1]:.2f}ms" for q in (50, 95, 99)
    )
    print(f"BENCH GET /media/list rows=1 workers={workers} n={samples} {percentiles} rps={samples / duration:.1f}")


def exercise():
    global token, process
    wait_ready()
    account = {"username": "integration", "nickname": "Test", "password": secrets.token_hex(12)}
    api("/user/register", "POST", account)
    try:
        api("/analysis/active-tasks")
        raise AssertionError("task list must require authentication")
    except urllib.error.HTTPError as exc:
        assert exc.code == 401
    login = api("/user/login", "POST", account)
    token = login["token"]
    assert api("/analysis/active-tasks") == []
    video = Path("sample.mp4").read_bytes()
    digest = hashlib.sha256(hashlib.sha256(video).digest()).hexdigest()
    session = api("/media/init-upload", "POST", filename="sample.mp4", totalChunks=1,
                  fingerprint=digest, size=len(video))
    for _ in range(2):
        api("/media/upload-chunk", "POST", uploadId=session, chunkIndex=0, totalChunks=1, file=video)
    assert api("/media/upload-status", uploadId=session, fingerprint=digest) == [0]
    media = api("/media/complete-upload", "POST", uploadId=session)["id"]
    assert media == api("/media/complete-upload", "POST", uploadId=session)["id"]
    measure_library(media)
    assert api("/media/playback", id=media)
    assert len(api("/analysis/download", id=media)) > 100
    api("/analysis/transcribe", "POST", id=media)
    assert FACT in api("/analysis/transcription-events", id=media)["result"]
    goal = {"id": media, "goal": "会议决定", "mode": "GENERAL"}
    docker("stop", "-t", "5", "rmqbroker")
    try:
        start = time.perf_counter()
        api("/analysis/ai", "POST", **goal)
        print(f"BENCH broker-down admission={(time.perf_counter() - start) * 1000:.2f}ms")
        try:
            api("/analysis/ai", "POST", **dict(goal, goal="第二个任务"))
            raise AssertionError("admission exceeded queue capacity")
        except urllib.error.HTTPError as exc:
            assert exc.code == 429 and exc.headers["Retry-After"] == "15"
            assert json.load(exc)["code"] == 42901
        metrics = scrape()
        assert int(metrics["dovideo_analysis_rejections_total"]) == 1
        # A rejected queue insertion must not consume the user's or the global AI allowance.
        for key in ("global", "user:" + str(login["userInfo"]["id"])):
            count = subprocess.run(
                ["docker", "compose", "exec", "-T", "redis", "sh", "-c",
                 'REDISCLI_AUTH="$REDIS_PASSWORD" redis-cli --raw SCARD "$1"',
                 "sh", "limit:{ai}:" + key + ":tickets"],
                capture_output=True, text=True, check=True, timeout=10)
            assert count.stdout.strip() == "1", "unexpected AI reservation count"
        print("PASS: rejected submission refunded both AI quota tickets")
        assert int(metrics["dovideo_awaiting_consumer"]) == 1
        assert api("/analysis/analysis-status", **goal)["state"] in ("QUEUED", "PROCESSING")
        # Admission commits independently of the relay, even with the broker down.
        for _ in range(100):
            if int(scrape()["dovideo_dispatch_errors_total"]) > 0:
                break
            time.sleep(0.2)
        else:
            raise AssertionError("relay did not observe the broker outage")
        pending = runs()
        assert len(pending) == 1
        active = api("/analysis/active-tasks")
        assert len(active) == 1
        assert active[0]["runId"] == pending[0] and active[0]["state"] == "QUEUED"
        assert active[0]["goal"] == goal["goal"] and active[0]["mode"] == goal["mode"]
        assert active[0]["id"] == media and active[0]["type"] == "ai"
        assert set(active[0]) == {"id", "filename", "type", "goal", "mode", "runId", "state"}
        process.terminate()
        process.wait(timeout=65)
        assert runs() == pending
    finally:
        docker("start", "rmqbroker")
    process = subprocess.Popen(command, stdout=log, stderr=log)
    wait_ready()
    event = api("/analysis/analysis-events", **goal)
    assert FACT in event["result"] and event["runId"] == pending[0]
    snapshot = api("/analysis/analysis-status", **goal)
    assert snapshot["state"] == "COMPLETED" and snapshot["runId"] == pending[0]
    assert int(runs("SELECT tokens FROM analysis_latest")[0]) > 0
    assert api("/analysis/agent-plan", **goal)["tasks"]
    assert DRAFTS == ["项目会议决定按期发布", FACT], DRAFTS
    evaluation = api("/analysis/agent-evaluation", **goal)
    assert evaluation["criticPassed"] and evaluation["semanticStatus"] == "DIRECT_QUOTE"
    # SSE is published before the worker releases its record and lock.
    for _ in range(50):
        if not runs():
            break
        time.sleep(0.1)
    else:
        raise AssertionError("completed run retained after publication")
    assert api("/analysis/active-tasks") == []
    trace = api("/analysis/agent-trace", **goal)
    assert trace["traceId"] and trace["distributedTraceId"] == "c" * 32
    assert trace["counters"]["inputTokensReported"] >= 80
    try:
        urllib.request.urlopen(BASE + "/ops/metrics", timeout=5)
        raise AssertionError("metrics must require authentication")
    except urllib.error.HTTPError as exc:
        assert exc.code == 401
    metrics = scrape()
    assert EMPTY_PLANNER_SENT.is_set()
    assert int(metrics["dovideo_model_empty_responses_total"]) == 1
    counters = trace["counters"]
    assert counters["emptyModelResponses"] == 1
    assert counters["budgetTokens"] == counters["modelCalls"] * 120
    assert int(metrics["dovideo_model_tokens_total"]) >= counters["budgetTokens"]
    assert trace["counters"]["criticEvidenceRefreshes"] == 1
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
    revision = api("/analysis/analysis-events", **goal)
    assert FACT in revision["result"] and revision["runId"] != pending[0]
    assert FACT in api("/analysis/follow-up", "POST", {**goal, "question": "发布计划如何"})
    assert {"/transcribe", "/v1/embeddings", "/v1/chat/completions"} <= SEEN
    api("/media/delete", "DELETE", id=media)
    assert not api("/media/list")
    for table in ("analysis_runs", "analysis_latest", "agent_checkpoints", "failed_analysis_tasks"):
        assert runs(f"SELECT COUNT(*) FROM {table} WHERE media_id={int(media)}") == ["0"]
    assert "dovideo_expired_leases" in scrape()
    assert "dovideo_degraded_contexts_total" in scrape()
    count = urllib.request.Request(os.environ["QDRANT_URL"] + "/collections/video_chunks/points/count",
        headers={"api-key": os.environ["QDRANT_API_KEY"], "Content-Type": "application/json"},
        data=json.dumps({"exact": True, "filter": {"must": [{"key": "mediaId", "match": {"value": media}}]}}).encode())
    with urllib.request.urlopen(count, timeout=5) as response:
        assert json.load(response)["result"]["count"] == 0
    # Pause inference, delete the parent before the worker can save context, then let it finish.
    subprocess.run(["ffmpeg", "-v", "error", "-i", "sample.mp4", "-metadata", "title=race",
                    "-c", "copy", "race.mp4"], check=True)
    late = api("/media/upload", "POST", file=Path("race.mp4").read_bytes())["id"]
    playback = api("/media/playback", id=late)
    with urllib.request.urlopen(playback, timeout=10) as response:
        assert response.read(1)
    PAUSE_ASR.set()
    try:
        api("/analysis/ai", "POST", id=late, goal="删除期间的分析")
        assert STARTED_ASR.wait(timeout=40), "analysis did not start ASR"
        api("/media/delete", "DELETE", id=late)
    finally:
        RESUME_ASR.set()
    for _ in range(55):
        if not runs("SELECT media_id FROM media_cleanup"):
            break
        time.sleep(1)
    else:
        raise AssertionError("cleanup queue did not drain")
    try:
        urllib.request.urlopen(playback, timeout=5)
        raise AssertionError("deleted object remains readable")
    except urllib.error.HTTPError as exc:
        assert exc.code == 404
    for table in ("analysis_runs", "analysis_latest", "agent_checkpoints", "failed_analysis_tasks"):
        assert runs(f"SELECT COUNT(*) FROM {table} WHERE media_id={int(late)}") == ["0"]
    api("/user/logout", "POST")
    print("PASS: upload, broker outage, process restart, replay, false claim correction, SSE, vector search, revision, in-flight deletion, MinIO and vector cleanup")


if __name__ == "__main__":
    token = ""
    subprocess.run(["ffmpeg", "-v", "error", "-f", "lavfi", "-i", "color=s=320x240:r=10",
                    "-f", "lavfi", "-i", "sine=frequency=440", "-t", "2", "-c:v", "mpeg4",
                    "-c:a", "aac", "sample.mp4"], check=True)
    models = ThreadingHTTPServer(("127.0.0.1", 18997), Models)
    threading.Thread(target=models.serve_forever, daemon=True).start()
    agent = "-javaagent:" + os.environ["JACOCO_AGENT"] + "=includes=com.example.server.*,append=true,destfile=" + os.environ["COVERAGE"]
    with open("server.log", "wb") as log:
        command = ["java", agent, "-jar", sys.argv[1]]
        process = subprocess.Popen(command, stdout=log, stderr=log)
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
