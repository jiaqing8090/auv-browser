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
import threading

ENABLED = True
IMAGE = os.environ.get("SANDBOX_IMAGE", "localhost/auv/python-rich:3.12")
TIMEOUT = int(os.environ.get("SANDBOX_TIMEOUT", "30"))
MAX_CODE = 16 * 1024
MAX_OUTPUT = 16 * 1024
MAX_FILES = 10
MAX_FILE_BYTES = 20 * 1024 * 1024
MAX_ARTIFACT_BYTES = 20 * 1024 * 1024
MAX_TIMEOUT = 300
MAX_UPLOAD = 128 * 1024 * 1024


# --- 生命周期 / 自动清理 -------------------------------------------------
TASK_PREFIX = "auv-task-"          # 每次任务的工作目录前缀（在 tempfile.gettempdir() 下）
CONTAINER_LABEL = "auv.task=1"     # 任务容器统一标签，GC 只认这个，绝不碰别的容器
CONTAINER_MAX_AGE = 3600           # 停止态任务容器最多留 1 小时（正常路径结束即删）
KEEP_DAYS = 3                      # 崩溃遗留的工作目录保留天数（后台可配 sandbox.keep_days）
GC_INTERVAL = 1800                 # 后台维护线程间隔（秒）
_gc_lock = threading.Lock()
_gc_last = {"at": 0, "result": None}

def configure(values):
    global MAX_FILES, MAX_FILE_BYTES, MAX_ARTIFACT_BYTES, TIMEOUT, MAX_UPLOAD, KEEP_DAYS
    MAX_FILES = max(1, min(int(values.get("sandbox.max_files", MAX_FILES)), 50))
    MAX_FILE_BYTES = max(1, min(int(values.get("sandbox.max_upload_mb", MAX_FILE_BYTES // (1024 * 1024))), 100)) * 1024 * 1024
    MAX_ARTIFACT_BYTES = max(1, min(int(values.get("sandbox.max_artifact_mb", MAX_ARTIFACT_BYTES // (1024 * 1024))), 100)) * 1024 * 1024
    TIMEOUT = max(1, min(int(values.get("sandbox.timeout", TIMEOUT)), MAX_TIMEOUT))
    MAX_UPLOAD = min(MAX_FILE_BYTES * 2 + 2 * 1024 * 1024, 202 * 1024 * 1024)
    KEEP_DAYS = max(1, min(int(values.get("sandbox.keep_days", KEEP_DAYS)), 30))


configure({})
NAME_RE = re.compile(r"^[A-Za-z0-9_.-]{1,80}$")



RUNTIMES = {
    "python": {"image": "localhost/auv/python-rich:3.12", "file": "/work/main.py", "cmd": ["python", "-I", "/work/main.py"]},
    "node": {"image": "docker.io/library/node:22-alpine", "file": "/work/main.js", "cmd": ["node", "/work/main.js"]},
    "java": {"image": "docker.io/library/eclipse-temurin:17-jdk-alpine", "file": "/work/Main.java", "cmd": ["sh", "-c", "cp /work/Main.java /tmp/Main.java && javac -d /tmp /tmp/Main.java && java -cp /tmp Main"]},
    "go": {"image": "docker.io/library/golang:1.23-alpine", "file": "/work/main.go", "cmd": ["sh", "-c", "cp /work/main.go /tmp/main.go && GOTOOLCHAIN=local GOPROXY=off GOCACHE=/tmp/go-cache go run /tmp/main.go"]},
    "rust": {"image": "docker.io/library/rust:alpine", "file": "/work/main.rs", "cmd": ["sh", "-c", "cp /work/main.rs /tmp/main.rs && rustc /tmp/main.rs -o /tmp/main && /tmp/main"]},
    "php": {"image": "docker.io/library/php:8.3-cli-alpine", "file": "/work/main.php", "cmd": ["php", "/work/main.php"]},
}

def runtime_command():
    return shutil.which("podman") or shutil.which("docker") or ""

def engine_cmd(engine, *args):
    """统一构造容器运行时命令：podman 显式指定 cgroupfs，避免 rootless 无 user session 时刷一屏 warning。"""
    base = [engine]
    if os.path.basename(engine) == "podman":
        base.append("--cgroup-manager=cgroupfs")
    return base + list(args)


def runtime_env(runtime):
    env = os.environ.copy()
    if os.path.basename(runtime) == "podman":
        import pwd
        uid = os.getuid()
        if uid != 0:
            home = pwd.getpwuid(uid).pw_dir
            env["HOME"] = home
            env["XDG_CONFIG_HOME"] = os.path.join(home, ".config")
            env["XDG_DATA_HOME"] = os.path.join(home, ".local", "share")
            env["XDG_RUNTIME_DIR"] = "/run/user/%d" % uid
        elif env.get("SUDO_UID"):
            try:
                uid = int(env["SUDO_UID"])
                account = pwd.getpwuid(uid)
                env["HOME"] = account.pw_dir
                env["XDG_CONFIG_HOME"] = os.path.join(account.pw_dir, ".config")
                env["XDG_DATA_HOME"] = os.path.join(account.pw_dir, ".local", "share")
                env["XDG_RUNTIME_DIR"] = "/run/user/%d" % uid
            except (KeyError, ValueError):
                pass
        else:
            env.pop("XDG_RUNTIME_DIR", None)
    return env

def _safe_name(name):
    name = os.path.basename(str(name or "file"))
    name = re.sub(r"[^A-Za-z0-9_.-]", "_", name)
    return name if name not in ("", ".", "..") else "file"

class _TaskDir(tempfile.TemporaryDirectory):
    """临时任务目录：清理失败（容器产物可能是 root 所有）不抛异常，留给 GC 兜底。"""

    def cleanup(self):
        try:
            super().cleanup()
        except Exception:
            pass


def run(code, files=None, runtime="python"):
    if not ENABLED:
        raise RuntimeError("沙盒已由管理员关闭")
    if not isinstance(code, str) or not code.strip():
        raise ValueError("代码不能为空")
    if len(code.encode("utf-8")) > MAX_CODE:
        raise ValueError("代码不能超过 16 KB")
    runtime = str(runtime or "auto").lower()
    if runtime == "auto":
        runtime = detect_runtime(code)
        if runtime is None:
            raise ValueError("无法自动判断代码语言，请在沙盒运行环境中明确选择 Python、Node.js、Java、Go、Rust 或 PHP")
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
        check = subprocess.run(engine_cmd(engine, "image", "inspect", image), stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL, timeout=8, env=runtime_env(engine))
    except Exception:
        raise RuntimeError("沙盒运行时不可用")
    if check.returncode:
        raise RuntimeError("所选运行环境镜像未安装：" + image + "。请管理员在沙盒设置中下载镜像，或导入项目镜像归档")

    with _TaskDir(prefix=TASK_PREFIX) as work:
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
            command_in = ["sh", "-c", "cp /work/Main.java /tmp/Main.java && javac -d /tmp /tmp/Main.java && java -cp /tmp Main"]
        elif runtime == "go":
            command_in = ["sh", "-c", "cp /work/main.go /tmp/main.go && GOTOOLCHAIN=local GOPROXY=off GOCACHE=/tmp/go-cache go run /tmp/main.go"]
        elif runtime == "rust":
            command_in = ["sh", "-c", "cp /work/main.rs /tmp/main.rs && rustc /tmp/main.rs -o /tmp/main && /tmp/main"]
        elif runtime == "python":
            command_in = ["python", "-I", "/work/main.py"]
        else:
            command_in = spec["cmd"]
        cmd = engine_cmd(engine, "run", "--name", container, "--label", CONTAINER_LABEL,
               "--label", "auv.taskdir=" + work, "-i", "--network=none", "--ipc=none", "--read-only", "--pull=never",
               "--cap-drop=ALL", "--security-opt=no-new-privileges", "--pids-limit=64",
               "--memory=384m", "--memory-swap=384m", "--cpus=1", "--ulimit", "nofile=1024:1024",
               "--user=65534:65534", "--mount", "type=bind,src=" + work + ",dst=/work,readonly",
               "--tmpfs", "/out:rw,noexec,nosuid,size=%dm,mode=1777" % (MAX_ARTIFACT_BYTES // (1024 * 1024)),
               "--tmpfs", "/tmp:rw,nosuid,size=256m", "-w", "/work", image) + command_in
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
            remove_container(engine, container)
            raise RuntimeError("任务超时（最多 %d 秒）" % TIMEOUT)
        finally:
            selector.close()
            for stream in (proc.stdout, proc.stderr):
                if not stream.closed: stream.close()
            if proc.poll() is None: proc.kill(); proc.wait()
        artifacts = []
        used = 0
        try:
            copied = subprocess.run(engine_cmd(engine,"cp",container + ":/out/.",outdir),stdout=subprocess.DEVNULL,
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
            remove_container(engine, container)
        return {"exit_code":code_rc,"stdout":bytes(chunks["stdout"]).decode("utf-8","replace"),
            "stderr":bytes(chunks["stderr"]).decode("utf-8","replace"),"truncated":exceeded,"artifacts":artifacts}

def detect_runtime(code):
    """Conservative language detection for explicit syntax; ambiguous code stays unresolved."""
    text = code.lstrip()
    checks = (
        ("php", r"<\?php\b|\$[A-Za-z_][A-Za-z0-9_]*\s*="),
        ("java", r"\bpublic\s+class\s+\w+|\bclass\s+\w+\s*\{[\s\S]*\bstatic\s+void\s+main\b"),
        ("go", r"\bpackage\s+main\b[\s\S]*\bfunc\s+main\s*\("),
        ("rust", r"\bfn\s+main\s*\("),
        ("node", r"\b(?:const|let|var)\s+\w+\s*=|\bconsole\.(?:log|error)\s*\(|\brequire\s*\("),
    )
    for runtime, pattern in checks:
        if re.search(pattern, text):
            return runtime
    if re.search(r"\b(?:def|import|from|print)\b", text):
        return "python"
    return None


# ---------------------------------------------------------------- 生命周期
def remove_container(engine, name, timeout=10):
    """删容器。失败不抛异常 —— 残留交给 GC。"""
    try:
        subprocess.run(engine_cmd(engine, "rm", "-f", name), stdout=subprocess.DEVNULL,
                       stderr=subprocess.DEVNULL, timeout=timeout, env=runtime_env(engine))
        return True
    except Exception:
        return False


def _call(engine, args, timeout=20):
    try:
        return subprocess.run(engine_cmd(engine, *args), stdout=subprocess.PIPE,
                              stderr=subprocess.DEVNULL, timeout=timeout, env=runtime_env(engine))
    except Exception:
        return None


def _dir_size(path):
    total = 0
    for root, _dirs, files in os.walk(path, onerror=lambda err: None):
        for name in files:
            try:
                info = os.lstat(os.path.join(root, name))
            except OSError:
                continue
            if stat.S_ISREG(info.st_mode):
                total += info.st_size
    return total


def _task_dirs(root):
    """只认 tempdir 下形如 auv-task-xxxx 的真实目录，不跟随软链接。"""
    try:
        names = os.listdir(root)
    except OSError:
        return []
    found = []
    for name in names:
        if not re.fullmatch(r"auv-task-[A-Za-z0-9_]{6,64}", name):
            continue
        path = os.path.join(root, name)
        try:
            info = os.lstat(path)
        except OSError:
            continue
        if stat.S_ISDIR(info.st_mode):
            found.append((path, info.st_mtime))
    return found


def _rmtree(path, engine=""):
    root = os.path.realpath(tempfile.gettempdir()) + os.sep
    if not os.path.realpath(path).startswith(root):
        return False
    try:
        shutil.rmtree(path)
        return True
    except Exception:
        pass
    # 容器产物可能落在 root 属主下，用 userns 里的 root 再删一次
    if not engine:
        return False
    try:
        subprocess.run([engine, "unshare", "rm", "-rf", path], stdout=subprocess.DEVNULL,
                       stderr=subprocess.DEVNULL, timeout=30, env=runtime_env(engine))
        return not os.path.exists(path)
    except Exception:
        return False


def usage():
    root = tempfile.gettempdir()
    dirs = _task_dirs(root)
    return {"dirs": len(dirs), "bytes": sum(_dir_size(path) for path, _ in dirs), "root": root}


def gc(keep_days=None, reason="periodic"):
    """清除沙盒残留：停止态任务容器 + 超过保留期的工作目录。"""
    days = KEEP_DAYS if keep_days is None else int(keep_days)
    days = max(1, min(days, 30))
    if not _gc_lock.acquire(blocking=False):
        return {"busy": True, "message": "清理正在进行"}
    started = time.time()
    result = {"keep_days": days, "reason": reason, "containers": [], "dirs": [],
              "bytes_freed": 0, "errors": [], "started": int(started)}
    try:
        engine = runtime_command()
        if engine:
            proc = _call(engine, ["ps", "-a", "--filter", "label=" + CONTAINER_LABEL,
                                  "--filter", "status=exited", "--format", "{{.Names}}"])
            names = []
            if proc and proc.returncode == 0:
                names = [line.strip() for line in proc.stdout.decode("utf-8", "replace").splitlines()
                         if line.strip().startswith(TASK_PREFIX)]
            for name in names:
                if remove_container(engine, name, timeout=25):
                    result["containers"].append(name)
                else:
                    result["errors"].append("容器 " + name + " 删除失败")
        cutoff = time.time() - days * 86400
        for path, mtime in _task_dirs(tempfile.gettempdir()):
            if mtime > cutoff:
                continue
            size = _dir_size(path)
            if _rmtree(path, engine):
                result["dirs"].append(os.path.basename(path))
                result["bytes_freed"] += size
            else:
                result["errors"].append("目录 " + os.path.basename(path) + " 删除失败")
        result["ok"] = not result["errors"]
        result["elapsed_ms"] = int((time.time() - started) * 1000)
        _gc_last["at"] = int(time.time())
        _gc_last["result"] = result
        return result
    finally:
        _gc_lock.release()


def startup_reap():
    """进程刚起来时不可能有自己的任务，先把上一轮遗留的停止态容器收掉。"""
    try:
        return gc(reason="startup")
    except Exception:
        return {"errors": ["startup reap failed"]}


def start_maintenance():
    def loop():
        while True:
            time.sleep(GC_INTERVAL)
            try:
                gc(reason="periodic")
            except Exception:
                pass

    threading.Thread(target=loop, name="sandbox-gc", daemon=True).start()


def gc_state():
    return {"last": _gc_last["at"], "result": _gc_last["result"], "interval": GC_INTERVAL,
            "container_label": CONTAINER_LABEL}

# Admin-compatible environment management helpers.
def catalog():
    return [{"id": key, "image": value["image"], "present": False} for key, value in RUNTIMES.items()]


def image_present(image):
    engine = runtime_command()
    if not engine:
        return False
    try:
        return subprocess.run(engine_cmd(engine, "image", "inspect", image), stdout=subprocess.DEVNULL,
                              stderr=subprocess.DEVNULL, timeout=8, env=runtime_env(engine)).returncode == 0
    except Exception:
        return False


def pull_image(image):
    if image not in {spec["image"] for spec in RUNTIMES.values()} and image != IMAGE:
        raise ValueError("镜像不在允许列表中")
    engine = runtime_command()
    if not engine:
        raise RuntimeError("服务器未安装 Podman 或 Docker")
    proc = subprocess.run(engine_cmd(engine, "pull", image), stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                          timeout=1800, env=runtime_env(engine))
    if proc.returncode:
        raise RuntimeError("镜像拉取失败：" + proc.stdout.decode("utf-8", "replace")[-700:])
    return proc.stdout.decode("utf-8", "replace")[-700:]
