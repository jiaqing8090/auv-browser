"""Per-task isolated language sandbox backed by Podman or Docker."""
import base64
import json
import os
import re
import selectors
import shutil
import stat
import time
import uuid
import subprocess
import tempfile

ENABLED = True
IMAGE = os.environ.get("SANDBOX_IMAGE", "docker.io/library/python:3.12-alpine")
TIMEOUT = int(os.environ.get("SANDBOX_TIMEOUT", "30"))
MAX_CODE = 16 * 1024
MAX_OUTPUT = 16 * 1024
MAX_FILES = 10
MAX_FILE_BYTES = 20 * 1024 * 1024
MAX_ARTIFACT_BYTES = 20 * 1024 * 1024
MAX_TIMEOUT = 300
MAX_UPLOAD = 128 * 1024 * 1024


def configure(values):
    global MAX_FILES, MAX_FILE_BYTES, MAX_ARTIFACT_BYTES, TIMEOUT, MAX_UPLOAD
    MAX_FILES = max(1, min(int(values.get("sandbox.max_files", MAX_FILES)), 50))
    MAX_FILE_BYTES = max(1, min(int(values.get("sandbox.max_upload_mb", MAX_FILE_BYTES // (1024 * 1024))), 100)) * 1024 * 1024
    MAX_ARTIFACT_BYTES = max(1, min(int(values.get("sandbox.max_artifact_mb", MAX_ARTIFACT_BYTES // (1024 * 1024))), 100)) * 1024 * 1024
    TIMEOUT = max(1, min(int(values.get("sandbox.timeout", TIMEOUT)), MAX_TIMEOUT))
    MAX_UPLOAD = min(MAX_FILE_BYTES * 2 + 2 * 1024 * 1024, 202 * 1024 * 1024)


configure({})
NAME_RE = re.compile(r"^[A-Za-z0-9_.-]{1,80}$")

RUNTIMES = {
    "python": {"image": "docker.io/library/python:3.12-alpine", "file": "/work/main.py", "cmd": ["python", "/work/main.py"]},
    "node": {"image": "docker.io/library/node:22-alpine", "file": "/work/main.js", "cmd": ["node", "/work/main.js"]},
    "java": {"image": "docker.io/library/eclipse-temurin:17-jdk-alpine", "file": "/work/Main.java", "cmd": ["sh", "-lc", "javac -d /tmp /work/Main.java && java -cp /tmp Main"]},
    "go": {"image": "docker.io/library/golang:1.23-alpine", "file": "/work/main.go", "cmd": ["sh", "-lc", "GOTOOLCHAIN=local GOPROXY=off GOCACHE=/tmp/go-cache go run /work/main.go"]},
    "rust": {"image": "docker.io/library/rust:alpine", "file": "/work/main.rs", "cmd": ["sh", "-lc", "rustc /work/main.rs -o /tmp/main && /tmp/main"]},
    "php": {"image": "docker.io/library/php:8.3-cli-alpine", "file": "/work/main.php", "cmd": ["php", "/work/main.php"]},
}

def runtime_command():
    return shutil.which("podman") or shutil.which("docker") or ""

def runtime_env(runtime):
    env = os.environ.copy()
    if os.path.basename(runtime) == "podman" and os.getuid() != 0:
        env.setdefault("XDG_RUNTIME_DIR", "/run/user/%d" % os.getuid())
    return env

def _safe_name(name):
    name = os.path.basename(str(name or "file"))
    name = re.sub(r"[^A-Za-z0-9_.-]", "_", name)
    return name if name not in ("", ".", "..") else "file"

def run(code, files=None, runtime="python"):
    if not ENABLED:
        raise RuntimeError("沙盒已由管理员关闭")
    if not isinstance(code, str) or not code.strip():
        raise ValueError("代码不能为空")
    if len(code.encode("utf-8")) > MAX_CODE:
        raise ValueError("代码不能超过 16 KB")
    runtime = str(runtime or "python").lower()
    spec = RUNTIMES.get(runtime)
    if spec is None:
        raise ValueError("不支持的运行环境")
    files = files or []
    if not isinstance(files, list) or len(files) > MAX_FILES:
        raise ValueError("最多附加 %d 个文件" % MAX_FILES)
    for item in files:
        if not isinstance(item, dict) or not isinstance(item.get("name"), str) or not isinstance(item.get("data"), str):
            raise ValueError("附件格式无效")
    engine = runtime_command()
    if not engine:
        raise RuntimeError("沙盒运行时不可用，请安装 Podman 或 Docker")
    image = IMAGE if runtime == "python" else spec["image"]
    try:
        check = subprocess.run([engine, "image", "inspect", image], stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL, timeout=8, env=runtime_env(engine))
    except Exception:
        raise RuntimeError("沙盒运行时不可用")
    if check.returncode:
        raise RuntimeError("沙盒镜像未安装：" + image)

    with tempfile.TemporaryDirectory(prefix="auv-task-") as work:
        total = 0
        for item in files:
            name = item["name"]
            if not NAME_RE.fullmatch(name) or name in (".", ".."):
                raise ValueError("附件文件名仅支持英文、数字、点、下划线和短横线")
            try:
                data = base64.b64decode(item["data"], validate=True)
            except Exception:
                raise ValueError("附件编码无效")
            total += len(data)
            if total > MAX_FILE_BYTES:
                raise ValueError("附件总大小不能超过 %d MB" % (MAX_FILE_BYTES // (1024 * 1024)))
            with open(os.path.join(work, name), "xb") as fp:
                fp.write(data)
        os.chmod(work, 0o755)
        outdir = os.path.join(work, "artifacts")
        os.mkdir(outdir)
        for item in files:
            os.chmod(os.path.join(work, item["name"]), 0o444)
        container = "auv-task-" + uuid.uuid4().hex
        script = os.path.join(work, os.path.basename(spec["file"]))
        with open(script, "w", encoding="utf-8") as fp:
            fp.write(code)
        os.chmod(script, 0o444)
        if runtime == "java":
            command_in = ["sh", "-lc", "cp /work/Main.java /tmp/Main.java && javac -d /tmp /tmp/Main.java && java -cp /tmp Main"]
        elif runtime == "go":
            command_in = ["sh", "-lc", "cp /work/main.go /tmp/main.go && GOTOOLCHAIN=local GOPROXY=off GOCACHE=/tmp/go-cache go run /tmp/main.go"]
        elif runtime == "rust":
            command_in = ["sh", "-lc", "cp /work/main.rs /tmp/main.rs && rustc /tmp/main.rs -o /tmp/main && /tmp/main"]
        elif runtime == "python":
            command_in = ["python", "-I", "/work/main.py"]
        else:
            command_in = spec["cmd"]
        cmd = [engine, "run", "--name", container, "-i", "--network=none", "--ipc=none", "--read-only", "--pull=never",
               "--cap-drop=ALL", "--security-opt=no-new-privileges", "--pids-limit=64",
               "--memory=384m", "--memory-swap=384m", "--cpus=1", "--ulimit", "nofile=64:64",
               "--user=65534:65534", "--mount", "type=bind,src=" + work + ",dst=/work,readonly",
               "--tmpfs", "/out:rw,noexec,nosuid,size=%dm,mode=1777" % (MAX_ARTIFACT_BYTES // (1024 * 1024)),
               "--tmpfs", "/tmp:rw,noexec,nosuid,size=256m", "-w", "/work", image] + command_in
        try:
            proc = subprocess.Popen(cmd, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                stderr=subprocess.PIPE, close_fds=True, env=runtime_env(engine))
        except OSError:
            raise RuntimeError("无法启动隔离容器")
        selector = selectors.DefaultSelector()
        for stream, name in ((proc.stdout, "stdout"), (proc.stderr, "stderr")):
            os.set_blocking(stream.fileno(), False)
            selector.register(stream, selectors.EVENT_READ, name)
        chunks = {"stdout": bytearray(), "stderr": bytearray()}
        deadline = time.monotonic() + TIMEOUT
        exceeded = False
        try:
            while selector.get_map():
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    raise TimeoutError
                for key, _ in selector.select(min(remaining, 0.2)):
                    data = os.read(key.fileobj.fileno(), 4096)
                    if not data:
                        selector.unregister(key.fileobj)
                        key.fileobj.close()
                        continue
                    room = MAX_OUTPUT - len(chunks[key.data])
                    chunks[key.data].extend(data[:max(0, room)])
                    exceeded |= len(data) > room
                if sum(map(len, chunks.values())) >= MAX_OUTPUT:
                    exceeded = True
            code_rc = proc.wait(timeout=max(0.1, deadline - time.monotonic()))
        except TimeoutError:
            proc.kill(); proc.wait()
            subprocess.run([engine,"rm","-f",container],stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL,timeout=4)
            raise RuntimeError("任务超时（最多 %d 秒）" % TIMEOUT)
        finally:
            selector.close()
            for stream in (proc.stdout, proc.stderr):
                if not stream.closed: stream.close()
            if proc.poll() is None: proc.kill(); proc.wait()
        artifacts = []
        used = 0
        try:
            copied = subprocess.run([engine,"cp",container + ":/out/.",outdir],stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,timeout=5,env=runtime_env(engine))
            if copied.returncode == 0:
                for name in os.listdir(outdir):
                    path = os.path.join(outdir,name)
                    if not NAME_RE.fullmatch(name): continue
                    info = os.lstat(path)
                    if not stat.S_ISREG(info.st_mode): continue
                    used += info.st_size
                    if used > MAX_ARTIFACT_BYTES:
                        raise ValueError("产物总大小不能超过 %d MB" % (MAX_ARTIFACT_BYTES // (1024 * 1024)))
                    with open(path,"rb") as fp:
                        artifacts.append({"name":name,"data":base64.b64encode(fp.read()).decode("ascii")})
        finally:
            subprocess.run([engine,"rm","-f",container],stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL,timeout=5)
        return {"exit_code":code_rc,"stdout":bytes(chunks["stdout"]).decode("utf-8","replace"),
            "stderr":bytes(chunks["stderr"]).decode("utf-8","replace"),"truncated":exceeded,"artifacts":artifacts}

# Admin-compatible environment management helpers.
def catalog():
    return [{"id": key, "image": value["image"], "present": False} for key, value in RUNTIMES.items()]


def image_present(image):
    engine = runtime_command()
    if not engine:
        return False
    try:
        return subprocess.run([engine, "image", "inspect", image], stdout=subprocess.DEVNULL,
                              stderr=subprocess.DEVNULL, timeout=8, env=runtime_env(engine)).returncode == 0
    except Exception:
        return False


def pull_image(image):
    if image not in {spec["image"] for spec in RUNTIMES.values()} and image != IMAGE:
        raise ValueError("镜像不在允许列表中")
    engine = runtime_command()
    if not engine:
        raise RuntimeError("服务器未安装 Podman 或 Docker")
    proc = subprocess.run([engine, "pull", image], stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                          timeout=1800, env=runtime_env(engine))
    if proc.returncode:
        raise RuntimeError("镜像拉取失败：" + proc.stdout.decode("utf-8", "replace")[-700:])
    return proc.stdout.decode("utf-8", "replace")[-700:]
