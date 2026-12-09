"""模拟四种中转的协议，验证 MediaClient 的试探顺序能全部命中。"""
import json, re, threading, http.server, socketserver, urllib.request, urllib.error

IMG_PATHS = ["/images/generations", "/image/generations", "/images/generate", "/chat/completions", "/v1/images/generations"]
VID_PATHS = ["/videos", "/video/generations", "/videos/generations", "/video/create", "/v1/videos"]
POLLS = ["/videos/", "/video/generations/", "/videos/generations/", "/tasks/", "/video/", "/jobs/", "/v1/videos/"]

STATE = {"style": None, "tasks": {}, "calls": []}


class Handler(http.server.BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def _send(self, code, payload):
        body = json.dumps(payload).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_POST(self):
        n = int(self.headers.get("Content-Length", 0))
        body = json.loads(self.rfile.read(n) or b"{}")
        path = self.path
        STATE["calls"].append(("POST", path))
        style = STATE["style"]
        base = path[:-3] if path.endswith("/v1") else path

        if style == "openai":
            if path.endswith("/images/generations"):
                return self._send(200, {"data": [{"url": "https://cdn.test/a.png"}]})
            if path.endswith("/videos"):
                STATE["tasks"]["t1"] = "completed"
                return self._send(200, {"id": "t1", "status": "queued"})
            return self._send(404, {"error": {"message": "no route " + path}})

        if style == "chatmodality":
            if path.endswith("/chat/completions"):
                return self._send(200, {"choices": [{"message": {"images": [{"image_url": {"url": "https://cdn.test/b.png"}}]}}]})
            return self._send(404, {"error": {"message": "no route " + path}})

        if style == "kling":
            if path.endswith("/video/generations"):
                STATE["tasks"]["k1"] = "succeed"
                return self._send(200, {"code": 0, "data": {"task_id": "k1"}})
            if path.endswith("/images/generations"):
                return self._send(400, {"error": {"message": "model not found"}})
            return self._send(404, {"error": {"message": "no route " + path}})

        if style == "grok":
            if path.endswith("/images/generations"):
                return self._send(200, {"data": [{"b64_json": "aGVsbG8="}]})
            if path.endswith("/videos"):
                STATE["tasks"]["g1"] = "done"
                return self._send(200, {"id": "g1", "status": "queued"})
            return self._send(404, {"error": {"message": "no route " + path}})
        return self._send(404, {"error": {"message": "unknown"}})

    def do_GET(self):
        STATE["calls"].append(("GET", self.path))
        m = re.match(r"^(.*/)([A-Za-z0-9_\-]+)$", self.path)
        if not m:
            return self._send(404, {"error": {"message": "no route"}})
        task = m.group(2)
        style = STATE["style"]
        if style == "kling" and m.group(1) == "/v1/video/generations/":
            return self._send(200, {"code": 0, "data": {"status": "succeed", "url": "https://cdn.test/k.mp4"}})
        if style in ("openai", "grok") and m.group(1) in ("/v1/videos/", "/videos/"):
            return self._send(200, {"id": task, "status": "completed" if style == "openai" else "succeed"})
        return self._send(404, {"error": {"message": "no route " + self.path}})


def start():
    srv = socketserver.ThreadingTCPServer(("127.0.0.1", 0), Handler)
    srv.daemon_threads = True
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    return srv, "http://127.0.0.1:%d/v1" % srv.server_address[1]


def post(url, body):
    req = urllib.request.Request(url, data=json.dumps(body).encode(),
                                 headers={"Content-Type": "application/json"}, method="POST")
    try:
        return 200, json.loads(urllib.request.urlopen(req, timeout=5).read())
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read() or b"{}")


def get(url):
    try:
        return 200, json.loads(urllib.request.urlopen(url, timeout=5).read())
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read() or b"{}")


def pick(obj, keys):
    pools = []
    if isinstance(obj.get("data"), dict):
        pools.append(obj["data"])
    if isinstance(obj.get("result"), dict):
        pools.append(obj["result"])
    for arr in ("data", "images", "output", "videos"):
        if isinstance(obj.get(arr), list) and obj[arr] and isinstance(obj[arr][0], dict):
            pools.append(obj[arr][0])
    pools.append(obj)
    for pool in pools:
        for k in keys:
            v = pool.get(k)
            if isinstance(v, str) and v:
                return v
    return ""


def image(base, model="m"):
    bodies = [
        {"model": model, "prompt": "p", "n": 1, "size": "1024x1024"},
        {"model": model, "prompt": "p", "n": 1, "size": "1024x1024", "response_format": "b64_json"},
        {"model": model, "input": "p", "n": 1, "size": "1024x1024"},
        {"model": model, "prompt": "p", "generation_config": {"number_of_images": 1, "image_size": "1K"}},
        {"model": model, "prompt": "p", "num_images": 1, "aspect_ratio": "1:1"},
    ]
    tries = []
    for p in IMG_PATHS:
        if p == "/chat/completions":
            tries.append((p, {"model": model, "messages": [{"role": "user", "content": "p"}],
                              "modalities": ["image", "text"]}, "chat"))
            continue
        for b in bodies:
            tries.append((p, b, "img"))
    errs = []
    for p, b, kind in tries:
        code, reply = post(base + p, b)
        if code != 200:
            errs.append("%s→%s" % (p, code))
            continue
        if kind == "chat":
            try:
                url = reply["choices"][0]["message"]["images"][0]["image_url"]["url"]
                return "ok", p, url
            except Exception:
                pass
        url = pick(reply, ["url", "b64_json"])
        if url:
            return "ok", p, url
        errs.append("%s→no url" % p)
    return "fail", None, errs[:4]


def video(base, model="m"):
    bodies = [
        {"model": model, "prompt": "p", "seconds": "5", "size": "1280x720"},
        {"model": model, "prompt": "p", "aspect_ratio": "16:9", "video_length": "5", "resolution_name": "720p"},
        {"model": model, "prompt": "p", "duration": 5},
    ]
    errs = []
    for p in VID_PATHS:
        for b in bodies:
            code, reply = post(base + p, b)
            if code != 200:
                errs.append("%s→%s" % (p, code))
                continue
            tid = pick(reply, ["id", "task_id", "taskId"])
            if not tid:
                errs.append("%s→no id" % p)
                continue
            for poll in POLLS:
                c2, st = get(base + poll + tid)
                if c2 != 200:
                    continue
                raw = pick(st, ["status", "state"]) or pick(st.get("data", {}) or {}, ["status", "state"])
                url = pick(st, ["url", "video_url"])
                if url:
                    return "ok", p + " → " + poll, url, raw
                if raw and raw.lower() in ("completed", "succeed", "success", "done"):
                    return "ok(需取 content)", p + " → " + poll, "", raw
            errs.append("%s→poll fail" % p)
    return "fail", None, None, errs[:4]


if __name__ == "__main__":
    srv, base = start()
    for style in ["openai", "chatmodality", "kling", "grok"]:
        STATE["style"] = style
        STATE["tasks"] = {}
        STATE["calls"] = []
        img = image(base)
        vid = video(base)
        print("== %s" % style)
        print("   生图:", img)
        print("   视频:", vid)
    srv.shutdown()
