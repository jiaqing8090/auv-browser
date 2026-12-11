"""Per-task isolated language sandbox backed by Podman or Docker."""
import base64
import json
import os
import re
import shutil
import subprocess
import tempfile

ENABLED = True
IMAGE = os.environ.get("SANDBOX_IMAGE", "docker.io/library/python:3.12-alpine")
TIMEOUT = int(os.environ.get("SANDBOX_TIMEOUT", "30"))
MAX_CODE = 200 * 1024
MAX_FILES = 10
MAX_TOTAL = 20 * 1024 * 1024
MAX_ARTIFACTS = 20
MAX_OUTPUT = 64 * 1024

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
    runtime = str(runtime or "python").lower()
    spec = RUNTIMES.get(runtime)
    if spec is None:
        raise ValueError("不支持的运行环境")
    engine = runtime_command()
    if not engine:
        raise RuntimeError("服务器未安装 Podman 或 Docker")
    if not isinstance(code, str) or len(code.encode("utf-8")) > MAX_CODE:
        raise ValueError("代码不能为空或超过 200 KB")
    files = files or []
    if not isinstance(files, list) or len(files) > MAX_FILES:
        raise ValueError("最多允许 10 个输入文件")
    image = RUNTIMES[runtime]["image"]
    if runtime == "python":
        image = IMAGE
    try:
        check = subprocess.run([engine, "image", "inspect", image], stdout=subprocess.DEVNULL,
                               stderr=subprocess.DEVNULL, timeout=8, env=runtime_env(engine))
    except Exception as exc:
        raise RuntimeError("检查沙盒镜像失败：" + str(exc)[:180])
    if check.returncode:
        raise RuntimeError("运行镜像尚未下载：" + image)
    with tempfile.TemporaryDirectory(prefix="auv-task-") as task:
        work = os.path.join(task, "work")
        out = os.path.join(task, "out")
        os.makedirs(work)
        os.makedirs(out)
        with open(os.path.join(work, os.path.basename(spec["file"])), "w", encoding="utf-8") as fp:
            fp.write(code)
        total = len(code.encode("utf-8"))
        for item in files:
            if not isinstance(item, dict):
                raise ValueError("输入文件格式无效")
            try:
                data = base64.b64decode(item.get("data", ""), validate=True)
            except Exception:
                raise ValueError("输入文件编码无效")
            total += len(data)
            if total > MAX_TOTAL:
                raise ValueError("代码与附件总大小不能超过 20 MB")
            with open(os.path.join(work, _safe_name(item.get("name"))), "wb") as fp:
                fp.write(data)
        command = [engine, "run", "--rm", "--network=none", "--read-only", "--cap-drop=ALL",
                   "--security-opt=no-new-privileges", "--pids-limit=128", "--memory=512m",
                   "--cpus=1", "--tmpfs", "/tmp:rw,noexec,nosuid,size=128m",
                   "-v", work + ":/work:ro", "-v", out + ":/out:rw", "-w", "/work", image] + spec["cmd"]
        try:
            proc = subprocess.run(command, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                                  timeout=max(1, min(TIMEOUT, 120)), env=runtime_env(engine))
        except subprocess.TimeoutExpired:
            return {"exit_code": 124, "stdout": "", "stderr": "沙盒执行超时", "artifacts": []}
        artifacts = []
        for name in sorted(os.listdir(out))[:MAX_ARTIFACTS]:
            path = os.path.join(out, name)
            if not os.path.isfile(path) or os.path.getsize(path) > 8 * 1024 * 1024:
                continue
            with open(path, "rb") as fp:
                artifacts.append({"name": _safe_name(name), "data": base64.b64encode(fp.read()).decode("ascii")})
        return {"exit_code": proc.returncode,
                "stdout": proc.stdout[:MAX_OUTPUT].decode("utf-8", "replace"),
                "stderr": proc.stderr[:MAX_OUTPUT].decode("utf-8", "replace"),
                "artifacts": artifacts}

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
