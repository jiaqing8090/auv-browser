#!/usr/bin/env python3
"""auv-cloud —— auv 浏览器的账号、书签同步与 AI 授权服务。

单文件，只用标准库（sqlite3 + http.server），可直接扔宝塔跑。
  ADMIN_TOKEN=xxx PORT=8770 sh run.sh

接口：
  POST /api/register   {username, password}          → {token, user}
  POST /api/login      {username, password}          → {token, user}
  POST /api/logout     Bearer                         → {}
  GET  /api/me         Bearer                         → {user, ai}
  POST /api/sync       Bearer {bookmarks:[...], since} → {bookmarks:[...], server_time}
  GET  /api/ping                                      → {ok}
  GET  /api/version                                   → {version, url, notes} 后台配置的更新信息
  POST /jiaq/meta     Bearer ADMIN_TOKEN {version,url,notes} → 设置更新信息
  POST /jiaq/users    Bearer ADMIN_TOKEN {action}    → 用户管理
"""
import base64
import hashlib
import hmac
import json
import os
import re
import secrets
import sqlite3
import threading
import time
import shutil
import subprocess
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import sandbox
import rootfs_env

PORT = int(os.environ.get("PORT", "8770"))
ADMIN_TOKEN = os.environ.get("ADMIN_TOKEN", "")
DB_PATH = os.path.abspath(os.environ.get(
    "DB_PATH",
    os.path.join(os.path.dirname(os.path.abspath(__file__)), "data", "auv.db")))
DL_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "dl")
RELEASE = "0.7.12"
RELEASE_URL = "https://auv.1108.top/dl/auv-" + RELEASE + ".apk"
SPONSOR_QR_PATH = os.environ.get("SPONSOR_QR_PATH", os.path.join(os.path.dirname(DB_PATH), "sponsor-qr.img"))
TOKEN_DAYS = int(os.environ.get("TOKEN_DAYS", "30"))
MAX_BOOKMARKS = int(os.environ.get("MAX_BOOKMARKS", "5000"))
AI_ENABLED = os.environ.get("AI_ENABLED", "1") == "1"
AI_ENDPOINT = os.environ.get("AI_ENDPOINT", "")
AI_MODEL = os.environ.get("AI_MODEL", "")

_db_lock = threading.Lock()
_rate = {}
_rate_lock = threading.Lock()
_sandbox_pull_lock = threading.Lock()
_sandbox_pull = {"running": False, "message": "", "started": 0, "finished": 0}
_sandbox_image_jobs = {}
_SANDBOX_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "sandbox")
_SANDBOX_IMAGES = os.path.join(_SANDBOX_DIR, "images")
_sandbox_job = {"running": False, "action": "", "message": "", "started": 0, "finished": 0}


# ---------------------------------------------------------------- 存储

def db():
    # 首次部署时 data/ 目录不存在，sqlite 会直接打不开，先建好
    parent = os.path.dirname(DB_PATH)
    if parent and not os.path.isdir(parent):
        os.makedirs(parent, exist_ok=True)
    conn = sqlite3.connect(DB_PATH, timeout=15)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA journal_mode=WAL")
    return conn


def init_db():
    with _db_lock, db() as conn:
        conn.executescript("""
        CREATE TABLE IF NOT EXISTS users(
          id INTEGER PRIMARY KEY AUTOINCREMENT,
          username TEXT UNIQUE NOT NULL,
          salt TEXT NOT NULL,
          pw_hash TEXT NOT NULL,
          created INTEGER NOT NULL,
          disabled INTEGER DEFAULT 0,
          plan TEXT DEFAULT 'free'
        );
        CREATE TABLE IF NOT EXISTS tokens(
          token_sha TEXT PRIMARY KEY,
          user_id INTEGER NOT NULL,
          created INTEGER NOT NULL,
          expires INTEGER NOT NULL,
          device TEXT DEFAULT ''
        );
        CREATE TABLE IF NOT EXISTS bookmarks(
          user_id INTEGER NOT NULL,
          uid TEXT NOT NULL,
          url TEXT NOT NULL,
          title TEXT DEFAULT '',
          at INTEGER NOT NULL,
          deleted INTEGER DEFAULT 0,
          PRIMARY KEY(user_id, uid)
        );
        CREATE INDEX IF NOT EXISTS idx_bm_user ON bookmarks(user_id, at);
        CREATE TABLE IF NOT EXISTS app_meta(
          k TEXT PRIMARY KEY,
          v TEXT NOT NULL,
          updated INTEGER NOT NULL
        );
        CREATE TABLE IF NOT EXISTS sponsor_qr(
          id INTEGER PRIMARY KEY CHECK(id=1),
          image BLOB NOT NULL
        );
        CREATE TABLE IF NOT EXISTS admins(
          id INTEGER PRIMARY KEY CHECK(id=1),
          salt TEXT NOT NULL,
          pw_hash TEXT NOT NULL,
          updated INTEGER NOT NULL
        );
        """)
        conn.execute("INSERT OR IGNORE INTO app_meta(k,v,updated) VALUES('sandbox.enabled','1',?)", (int(time.time()),))
        conn.execute("INSERT OR IGNORE INTO app_meta(k,v,updated) VALUES('sandbox.image',?,?)",
                     (sandbox.IMAGE, int(time.time())))
        for key, value in (("sandbox.max_files", "10"), ("sandbox.max_upload_mb", "20"),
                           ("sandbox.timeout", "60"), ("sandbox.max_artifact_mb", "20"),
                           ("sandbox.keep_days", "3")):
            conn.execute("INSERT OR IGNORE INTO app_meta(k,v,updated) VALUES(?,?,?)",
                         (key, value, int(time.time())))


def hash_pw(password, salt):
    return hashlib.pbkdf2_hmac("sha256", password.encode(), bytes.fromhex(salt), 120000).hex()


def make_token():
    return base64.urlsafe_b64encode(secrets.token_bytes(32)).decode().rstrip("=")


def token_sha(token):
    return hashlib.sha256(token.encode()).hexdigest()


def user_by_token(token):
    if not token:
        return None
    with _db_lock, db() as conn:
        row = conn.execute(
            "SELECT u.* FROM tokens t JOIN users u ON u.id=t.user_id "
            "WHERE t.token_sha=? AND t.expires>? AND u.disabled=0",
            (token_sha(token), int(time.time()))).fetchone()
        return dict(row) if row else None


def public_user(row):
    return {"id": row["id"], "username": row["username"], "plan": row["plan"],
            "created": row["created"]}


META_KEYS = ("version", "url", "notes", "about", "sponsor_url", "sponsor_qr_url")

def get_meta():
    """最新版本元数据：version/url/notes。没有记录时返回空串，客户端据此视为未配置。"""
    out = {k: "" for k in META_KEYS}
    with _db_lock, db() as conn:
        rows = conn.execute("SELECT k,v FROM app_meta").fetchall()
        for r in rows:
            if r["k"] in out:
                out[r["k"]] = r["v"]
    if not out["version"] and os.path.isfile(release_file(RELEASE)):
        out.update(version="v" + RELEASE, url=RELEASE_URL, notes="新增关于我们和赞助我们。")
    return out

def release_file(version):
    return os.path.join(DL_DIR, "auv-" + version + ".apk")

def qr_type(data):
    if data.startswith(b"\x89PNG\r\n\x1a\n"):
        return "image/png"
    if data.startswith(b"\xff\xd8\xff"):
        return "image/jpeg"
    if data.startswith((b"GIF87a", b"GIF89a")):
        return "image/gif"
    if data.startswith(b"RIFF") and data[8:12] == b"WEBP":
        return "image/webp"
    return None

SPONSOR_QR_URL = "/api/sponsor-qr"


def decode_sponsor_qr(raw):
    if not isinstance(raw, str):
        raise ValueError("二维码图片格式无效")
    if "," in raw:
        raw = raw.split(",", 1)[1]
    try:
        data = base64.b64decode(raw, validate=True)
    except Exception:
        raise ValueError("二维码图片格式无效")
    if not data or len(data) > 2 * 1024 * 1024:
        raise ValueError("二维码图片不能超过 2MB")
    if not qr_type(data):
        raise ValueError("只支持 PNG、JPG、GIF、WEBP 图片")
    return data


def _bounded_int(value, minimum, maximum, label):
    try:
        number = int(value)
    except (TypeError, ValueError):
        raise ValueError(label + "必须为整数")
    if not minimum <= number <= maximum:
        raise ValueError(label + "必须在 %d 到 %d 之间" % (minimum, maximum))
    return number


def sandbox_settings():
    with _db_lock, db() as conn:
        rows = dict(conn.execute("SELECT k,v FROM app_meta WHERE k LIKE 'sandbox.%'").fetchall())
    enabled = rows.get("sandbox.enabled", "1") == "1"
    image = rows.get("sandbox.image", sandbox.IMAGE)
    sandbox.ENABLED = enabled
    sandbox.IMAGE = image
    sandbox.configure(rows)
    runtime = sandbox.runtime_command()
    image_present = False
    error = ""
    if runtime:
        try:
            image_present = subprocess.run(sandbox.engine_cmd(runtime, "image", "inspect", image), stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL, timeout=5, check=False,
                env=sandbox.runtime_env(runtime)).returncode == 0
        except Exception as exc:
            error = str(exc)[:180]
    else:
        error = "服务器未安装 Podman 或 Docker"
    return {"enabled": enabled, "image": image, "runtime": runtime or "", "image_present": image_present,
            "max_files": sandbox.MAX_FILES, "max_upload_mb": sandbox.MAX_FILE_BYTES // (1024 * 1024),
            "timeout": sandbox.TIMEOUT, "max_artifact_mb": sandbox.MAX_ARTIFACT_BYTES // (1024 * 1024),
            "keep_days": sandbox.KEEP_DAYS, "available": enabled and image_present and bool(runtime),
            "error": error}


def save_sandbox_settings(body):
    enabled = bool(body.get("enabled"))
    image = str(body.get("image", "")).strip()
    if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._/:@-]{0,180}", image):
        raise ValueError("镜像名称格式无效")
    limits = {
        "sandbox.max_files": _bounded_int(body.get("max_files", sandbox.MAX_FILES), 1, 50, "文件数量"),
        "sandbox.max_upload_mb": _bounded_int(body.get("max_upload_mb", sandbox.MAX_FILE_BYTES // (1024 * 1024)), 1, 100, "附件总量（MB）"),
        "sandbox.timeout": _bounded_int(body.get("timeout", sandbox.TIMEOUT), 1, sandbox.MAX_TIMEOUT, "运行秒数"),
        "sandbox.max_artifact_mb": _bounded_int(body.get("max_artifact_mb", sandbox.MAX_ARTIFACT_BYTES // (1024 * 1024)), 1, 100, "产物总量（MB）"),
        "sandbox.keep_days": _bounded_int(body.get("keep_days", sandbox.KEEP_DAYS), 1, 30, "残留保留天数"),
    }
    now = int(time.time())
    values = {"sandbox.enabled": "1" if enabled else "0", "sandbox.image": image}
    values.update({key: str(value) for key, value in limits.items()})
    with _db_lock, db() as conn:
        for key, value in values.items():
            conn.execute("INSERT INTO app_meta(k,v,updated) VALUES(?,?,?) "
                         "ON CONFLICT(k) DO UPDATE SET v=excluded.v,updated=excluded.updated", (key, value, now))
    sandbox.ENABLED = enabled
    sandbox.IMAGE = image
    sandbox.configure({key: str(value) for key, value in limits.items()})
    return sandbox_settings()


def pull_sandbox_image():
    """Pull the configured image asynchronously; tasks never run on the host."""
    with _sandbox_pull_lock:
        if _sandbox_pull["running"]:
            return {"started": False, **_sandbox_pull}
        _sandbox_pull.update(running=True, message="正在拉取镜像", started=int(time.time()), finished=0)

    def worker():
        runtime = sandbox.runtime_command()
        try:
            if not runtime:
                raise RuntimeError("服务器未安装 Podman 或 Docker")
            proc = subprocess.Popen(sandbox.engine_cmd(runtime, "pull", sandbox.IMAGE), stdout=subprocess.PIPE,
                                    stderr=subprocess.STDOUT, text=True, env=sandbox.runtime_env(runtime))
            tail = []
            for line in proc.stdout:
                if line.strip():
                    tail.append(line.strip()[-240:])
                    del tail[:-4]
            code = proc.wait()
            if code:
                raise RuntimeError("镜像拉取失败：" + "；".join(tail)[-700:])
            message = "镜像拉取完成：" + sandbox.IMAGE
        except Exception as exc:
            message = str(exc)[:800]
        with _sandbox_pull_lock:
            _sandbox_pull.update(running=False, message=message, finished=int(time.time()))

    threading.Thread(target=worker, name="auv-sandbox-pull", daemon=True).start()
    return {"started": True, **_sandbox_pull}


def runtime_image_action(action, runtime_id):
    spec = sandbox.RUNTIMES.get(str(runtime_id or ""))
    if spec is None:
        raise ValueError("未知沙盒运行环境")
    image = spec["image"]
    if action == "runtime-pull":
        with _sandbox_pull_lock:
            current = _sandbox_image_jobs.get(runtime_id)
            if current and current.get("running"):
                return dict(current)
            job = {"running": True, "message": "正在拉取 " + image, "started": int(time.time()), "finished": 0}
            _sandbox_image_jobs[runtime_id] = job
        def worker():
            try:
                message = sandbox.pull_image(image)
            except Exception as exc:
                message = str(exc)[:800]
            with _sandbox_pull_lock:
                _sandbox_image_jobs[runtime_id] = {"running": False, "message": message,
                    "started": job["started"], "finished": int(time.time())}
        threading.Thread(target=worker, name="auv-image-" + runtime_id, daemon=True).start()
        return dict(job)
    if action == "runtime-image-state":
        with _sandbox_pull_lock:
            job = dict(_sandbox_image_jobs.get(runtime_id, {}))
        return {"id": runtime_id, "image": image, "present": sandbox.image_present(image), "job": job}
    raise ValueError("未知镜像操作")


def sandbox_admin_state():
    state = sandbox_settings()
    state["runtimes"] = [{"id": key, "image": spec["image"],
        "present": sandbox.image_present(spec["image"]),
        "job": dict(_sandbox_image_jobs.get(key, {}))} for key, spec in sandbox.RUNTIMES.items()]
    image_key = hashlib.sha256(state["image"].encode()).hexdigest()[:20]
    archive = os.path.join(_SANDBOX_IMAGES, image_key + ".oci.tar")
    state["archive"] = {"present": os.path.isfile(archive),
                         "size": os.path.getsize(archive) if os.path.isfile(archive) else 0,
                         "path": "sandbox/images/" + image_key + ".oci.tar"}
    with _sandbox_pull_lock:
        state["pull"] = dict(_sandbox_pull)
    with _sandbox_pull_lock:
        state["job"] = dict(_sandbox_job)
    state["runtime_install"] = "目标服务器宿主机需安装 Podman（推荐）或 Docker。镜像归档保存在本项目 sandbox/images/，搬迁时可随项目目录打包。"
    state["tasks"] = sandbox.usage()
    state["gc"] = sandbox.gc_state()
    return state


def sandbox_project_action(action):
    with _sandbox_pull_lock:
        if _sandbox_job["running"]:
            return {"started": False, **_sandbox_job}
        _sandbox_job.update(running=True, action=action, message="正在执行项目镜像操作", started=int(time.time()), finished=0)
    image = sandbox.IMAGE
    image_key = hashlib.sha256(image.encode()).hexdigest()[:20]
    archive = os.path.join(_SANDBOX_IMAGES, image_key + ".oci.tar")

    def worker():
        message = ""
        try:
            runtime = sandbox.runtime_command()
            if not runtime:
                raise RuntimeError("目标服务器宿主机未安装 Podman 或 Docker")
            os.makedirs(_SANDBOX_IMAGES, exist_ok=True)
            if action == "export":
                check = subprocess.run(sandbox.engine_cmd(runtime, "image", "inspect", image), stdout=subprocess.DEVNULL,
                                       stderr=subprocess.DEVNULL, timeout=10, env=sandbox.runtime_env(runtime))
                if check.returncode:
                    raise RuntimeError("当前镜像尚未下载，请先点击下载 / 更新镜像")
                tmp = archive + ".part"
                with open(tmp, "wb") as f:
                    proc = subprocess.run(sandbox.engine_cmd(runtime, "save", "--format", "oci-archive", "-o", tmp, image),
                                          stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=1800,
                                          env=sandbox.runtime_env(runtime))
                if proc.returncode:
                    raise RuntimeError("镜像归档失败：" + proc.stdout.decode("utf-8", "replace")[-700:])
                os.replace(tmp, archive)
                message = "镜像已归档到项目：" + os.path.relpath(archive, os.path.dirname(os.path.abspath(__file__)))
            elif action == "import":
                if not os.path.isfile(archive):
                    raise RuntimeError("项目目录中没有该镜像归档：" + os.path.relpath(archive, os.path.dirname(os.path.abspath(__file__))))
                proc = subprocess.run(sandbox.engine_cmd(runtime, "load", "-i", archive), stdout=subprocess.PIPE,
                                      stderr=subprocess.STDOUT, timeout=1800, env=sandbox.runtime_env(runtime))
                if proc.returncode:
                    raise RuntimeError("镜像载入失败：" + proc.stdout.decode("utf-8", "replace")[-700:])
                message = "项目镜像已载入：" + proc.stdout.decode("utf-8", "replace")[-300:].strip()
            else:
                raise RuntimeError("未知项目镜像操作")
        except Exception as exc:
            message = str(exc)[:900]
        with _sandbox_pull_lock:
            _sandbox_job.update(running=False, message=message, finished=int(time.time()))

    threading.Thread(target=worker, name="auv-sandbox-project-image", daemon=True).start()
    return {"started": True, **_sandbox_job}


def set_meta(body):
    """管理员更新版本号与下载直链。version 必须 v{1-4}.{1-2}.{1-2}，url 必须 http(s)。"""
    version = str(body.get("version", "")).strip()
    url = str(body.get("url", "")).strip()
    notes = str(body.get("notes", "")).strip()
    about = str(body.get("about", "")).strip()[:10000]
    sponsor_url = str(body.get("sponsor_url", "")).strip()
    sponsor_qr_url = str(body.get("sponsor_qr_url", "")).strip()
    if version and not re.match(r"^v[0-9]{1,4}\.[0-9]{1,2}\.[0-9]{1,2}$", version):
        raise ValueError("版本号格式应为 v0.7.9")
    if url and not re.match(r"^https?://", url):
        raise ValueError("下载链接必须以 http:// 或 https:// 开头")
    if ("version" in body or "url" in body) and not version:
        raise ValueError("版本号必填（形如 v0.7.9）")
    for value in (sponsor_url, sponsor_qr_url):
        if value and not (re.match(r"^https?://", value) or (value.startswith("/") and not value.startswith("//"))):
            raise ValueError("赞助链接必须是 http://、https:// 或站内绝对路径")
    image = None
    if "image_base64" in body:
        image = decode_sponsor_qr(body["image_base64"])
        sponsor_qr_url = SPONSOR_QR_URL
    now = int(time.time())
    with _db_lock, db() as conn:
        if image is not None:
            conn.execute("INSERT INTO sponsor_qr(id,image) VALUES(1,?) "
                         "ON CONFLICT(id) DO UPDATE SET image=excluded.image", (image,))
        for k, v in (("version", version), ("url", url), ("notes", notes),
                     ("about", about), ("sponsor_url", sponsor_url), ("sponsor_qr_url", sponsor_qr_url)):
            if k not in body and (k != "sponsor_qr_url" or image is None):
                continue
            conn.execute(
                "INSERT INTO app_meta(k,v,updated) VALUES(?,?,?) "
                "ON CONFLICT(k) DO UPDATE SET v=excluded.v, updated=excluded.updated",
                (k, v, now))
    return get_meta()

def admin_count():
    """返回已设置的管理口令条数（0 或 1），前端据此决定显示「设置」还是「登录」。"""
    with _db_lock, db() as conn:
        return 1 if conn.execute("SELECT 1 FROM admins WHERE id=1").fetchone() else 0


def set_admin_password(password):
    """设置/重置管理员口令。返回是否首次设置。"""
    if len(password) < 8:
        raise ValueError("管理员口令至少 8 位")
    salt = secrets.token_hex(16)
    first = admin_count() == 0
    with _db_lock, db() as conn:
        conn.execute(
            "INSERT INTO admins(id,salt,pw_hash,updated) VALUES(1,?,?,?) "
            "ON CONFLICT(id) DO UPDATE SET salt=excluded.salt, pw_hash=excluded.pw_hash, "
            "updated=excluded.updated",
            (salt, hash_pw(password, salt), int(time.time())))
    return first


def ai_config(row):
    return {"enabled": AI_ENABLED and not row["disabled"],
            "endpoint": AI_ENDPOINT, "model": AI_MODEL}


# ---------------------------------------------------------------- 限流

def allow(key, limit, window=60):
    now = time.time()
    with _rate_lock:
        bucket = _rate.setdefault(key, [])
        bucket[:] = [t for t in bucket if now - t < window]
        if len(bucket) >= limit:
            return False
        bucket.append(now)
        return True


# ---------------------------------------------------------------- 业务

USERNAME_RE = re.compile(r"^[A-Za-z0-9_.\-\u4e00-\u9fff]{3,24}$")


def do_register(body, ip):
    username = str(body.get("username", "")).strip()
    password = str(body.get("password", ""))
    if not USERNAME_RE.match(username):
        raise ValueError("用户名限 3-24 位，可用字母数字下划线中文")
    if len(password) < 6:
        raise ValueError("密码至少 6 位")
    salt = secrets.token_hex(16)
    with _db_lock, db() as conn:
        if conn.execute("SELECT 1 FROM users WHERE username=?", (username,)).fetchone():
            raise ValueError("用户名已被占用")
        if not allow("reg:" + ip, 20):
            raise ValueError("注册太频繁，等一分钟再试")
        conn.execute("INSERT INTO users(username,salt,pw_hash,created) VALUES(?,?,?,?)",
                     (username, salt, hash_pw(password, salt), int(time.time())))
        row = conn.execute("SELECT * FROM users WHERE username=?", (username,)).fetchone()
        return issue_token(conn, dict(row), body.get("device", ""))


def do_login(body, ip):
    username = str(body.get("username", "")).strip()
    password = str(body.get("password", ""))
    if not allow("login:" + ip, 30):
        raise ValueError("登录尝试太多，等一分钟")
    with _db_lock, db() as conn:
        row = conn.execute("SELECT * FROM users WHERE username=?", (username,)).fetchone()
        if not row:
            raise ValueError("用户名或密码不对")
        if row["disabled"]:
            raise ValueError("这个账号已被停用")
        if not hmac.compare_digest(row["pw_hash"], hash_pw(password, row["salt"])):
            raise ValueError("用户名或密码不对")
        return issue_token(conn, dict(row), body.get("device", ""))


def issue_token(conn, row, device):
    token = make_token()
    now = int(time.time())
    conn.execute("INSERT INTO tokens(token_sha,user_id,created,expires,device) VALUES(?,?,?,?,?)",
                 (token_sha(token), row["id"], now, now + TOKEN_DAYS * 86400, str(device)[:60]))
    conn.execute("DELETE FROM tokens WHERE expires<?", (now,))
    return {"token": token, "user": public_user(row), "ai": ai_config(row)}


def do_sync(user, body):
    incoming = body.get("bookmarks") or []
    if not isinstance(incoming, list):
        raise ValueError("bookmarks 必须是数组")
    cursor = body.get("cursor")
    if cursor is not None and (not isinstance(cursor, str) or len(cursor) > 64):
        raise ValueError("无效的书签同步游标")
    now = int(time.time() * 1000)
    with _db_lock, db() as conn:
        # 同一 uid 在本次请求里出现多次时，只留 at 最大的那条，避免删除被同批旧条目盖回去
        merged = {}
        for item in incoming[:MAX_BOOKMARKS]:
            try:
                uid = str(item.get("uid", ""))[:64]
                if not uid:
                    continue
                at = int(item.get("at") or now)
                if at > now + 86400000:
                    at = now
                prev = merged.get(uid)
                if prev is None or at >= prev[2]:
                    merged[uid] = (str(item.get("url", ""))[:2000], str(item.get("title", ""))[:300],
                                   at, 1 if item.get("deleted") else 0)
            except Exception:
                continue
        for uid, (url, title, at, deleted) in merged.items():
            conn.execute(
                "INSERT INTO bookmarks(user_id,uid,url,title,at,deleted) VALUES(?,?,?,?,?,?) "
                "ON CONFLICT(user_id,uid) DO UPDATE SET url=excluded.url, title=excluded.title, "
                "at=excluded.at, deleted=excluded.deleted WHERE excluded.at >= bookmarks.at",
                (user["id"], uid, url, title, at, deleted))
        next_cursor = None
        if body.get("sync_only"):
            rows = []
        else:
            rows = conn.execute(
                "SELECT uid,url,title,at,deleted FROM bookmarks WHERE user_id=? AND uid>? "
                "ORDER BY uid LIMIT 101", (user["id"], cursor or "")).fetchall()
            if len(rows) > 100:
                rows = rows[:100]
                next_cursor = rows[-1]["uid"]
        active_count = conn.execute(
            "SELECT COUNT(*) FROM bookmarks WHERE user_id=? AND deleted=0", (user["id"],)
        ).fetchone()[0]
    return {"bookmarks": [dict(r, deleted=bool(r["deleted"])) for r in rows],
            "bookmark_count": active_count, "next_cursor": next_cursor,
            "server_time": now, "ai": ai_config(user)}


def admin(action, body):
    with _db_lock, db() as conn:
        if action == "list":
            rows = conn.execute("SELECT id,username,created,disabled,plan FROM users ORDER BY id").fetchall()
            out = []
            for r in rows:
                count = conn.execute("SELECT COUNT(*) c FROM bookmarks WHERE user_id=? AND deleted=0",
                                     (r["id"],)).fetchone()["c"]
                out.append(dict(r, bookmarks=count))
            return {"users": out}
        if action == "disable":
            conn.execute("UPDATE users SET disabled=1 WHERE username=?", (body["username"],))
            return {"ok": True}
        if action == "enable":
            conn.execute("UPDATE users SET disabled=0 WHERE username=?", (body["username"],))
            return {"ok": True}
        if action == "delete":
            row = conn.execute("SELECT id FROM users WHERE username=?", (body["username"],)).fetchone()
            if row:
                conn.execute("DELETE FROM bookmarks WHERE user_id=?", (row["id"],))
                conn.execute("DELETE FROM tokens WHERE user_id=?", (row["id"],))
                conn.execute("DELETE FROM users WHERE id=?", (row["id"],))
            return {"ok": True}
        if action == "reset":
            salt = secrets.token_hex(16)
            conn.execute("UPDATE users SET salt=?, pw_hash=? WHERE username=?",
                         (salt, hash_pw(str(body["password"]), salt), body["username"]))
            conn.execute("DELETE FROM tokens WHERE user_id=(SELECT id FROM users WHERE username=?)",
                         (body["username"],))
            return {"ok": True}
        raise ValueError("未知操作")


# ---------------------------------------------------------------- HTTP

ADMIN_PAGE = r"""<!doctype html>
<html lang="zh-CN"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>auv 后台</title>
<style>
:root{--ink:#182a27;--mut:#7b8a86;--line:#e3eae6;--bg:#f6faf8;--ac:#235e51;--bad:#a52630}
*{box-sizing:border-box}
body{margin:0;font:14px/1.6 -apple-system,"PingFang SC","Microsoft YaHei",sans-serif;background:var(--bg);color:var(--ink)}
.wrap{min-height:100vh;padding:0}
h1{font-size:19px;margin:0 0 4px}
.sub{color:var(--mut);font-size:12px;margin-bottom:16px}
.card{background:#fff;border:1px solid var(--line);border-radius:8px;padding:16px;margin-bottom:14px}
#setup,#login{max-width:440px;margin:10vh auto;padding:22px}
.layout{display:grid;grid-template-columns:228px minmax(0,1fr);min-height:100vh}
.sidebar{background:#fff;border-right:1px solid var(--line);padding:22px 14px;display:flex;flex-direction:column}
.brand{padding:0 12px 20px;border-bottom:1px solid var(--line);margin-bottom:14px}
.brand strong{font-size:18px}.brand small{display:block;color:var(--mut);font-size:12px}
.nav{display:grid;gap:4px}
.nav button{width:100%;margin:0;text-align:left;background:transparent;color:var(--ink);border:0;border-radius:6px;padding:10px 12px;font-size:14px}
.nav button:hover{background:#f2f6f3}.nav button.active{background:#eaf2ed;color:var(--ac);font-weight:600}
.side-bottom{margin-top:auto;padding:14px 8px 0;border-top:1px solid var(--line)}
.main{min-width:0;padding:28px clamp(18px,4vw,54px)}
.topbar{display:flex;align-items:flex-start;justify-content:space-between;gap:16px;border-bottom:1px solid var(--line);padding-bottom:16px;margin-bottom:22px}
.page-title{margin:0;font-size:22px;font-weight:650}.page-content{max-width:940px}
.page-view{display:none}.page-view.active{display:block}
.mobile-head{display:none}
@media(max-width:760px){.layout{display:block}.mobile-head{display:flex;align-items:center;gap:12px;background:#fff;border-bottom:1px solid var(--line);padding:10px 14px;position:sticky;top:0;z-index:3}.mobile-head button{width:auto;margin:0;padding:7px 10px}.sidebar{position:fixed;z-index:5;inset:0 auto 0 0;width:260px;transform:translateX(-105%);transition:transform .18s ease;box-shadow:none}.sidebar.open{transform:translateX(0);box-shadow:12px 0 28px #182a2726}.main{padding:20px 14px}.topbar{align-items:center}.page-title{font-size:20px}}
.wrap{min-height:100vh;padding:0}
h1{font-size:19px;margin:0 0 4px}
.sub{color:var(--mut);font-size:12px;margin-bottom:16px}
.card{background:#fff;border:1px solid var(--line);border-radius:8px;padding:16px;margin-bottom:14px}
#setup,#login{max-width:440px;margin:10vh auto;padding:22px}
label{display:block;font-size:12px;color:var(--mut);margin:10px 0 4px}
input,textarea{width:100%;padding:11px 12px;border:1px solid var(--line);border-radius:10px;font:inherit;background:#fbfdfc;outline:none;resize:vertical}
input:focus,textarea:focus{border-color:var(--ac)}
button{border:0;border-radius:10px;padding:11px 18px;font-size:15px;background:var(--ac);color:#fff;margin-top:14px;width:100%}
button:disabled{opacity:.5}
.ghost{background:#fff;color:var(--ac);border:1px solid var(--ac);width:auto;padding:7px 12px;font-size:12px;margin:0}
.ghost.bad{color:var(--bad);border-color:var(--bad)}
table{width:100%;border-collapse:collapse;font-size:13px}
th,td{text-align:left;padding:9px 6px;border-bottom:1px solid var(--line);vertical-align:middle}
th{color:var(--mut);font-weight:500;font-size:12px}
td.url{color:var(--mut);word-break:break-all;font-size:12px}
.row{display:flex;gap:8px;align-items:center}
.tag{display:inline-block;padding:1px 7px;border-radius:6px;background:#eef4f0;color:var(--ac);font-size:11px}
.tag.off{background:#fdeeee;color:var(--bad)}
.err{color:var(--bad);font-size:12px;margin-top:8px}
.hide{display:none}
</style></head><body><div class="wrap">
<div id="authHeader"><h1>auv 后台</h1>
<div class="sub" id="authSub">—</div></div>

<div class="card" id="setup">
  <div class="err" id="authErr"></div>
  <div style="font-size:15px;margin-bottom:2px">首次设置管理员口令</div>
  <div style="color:var(--mut);font-size:12px">以后登录后台用它，口令只存 PBKDF2 哈希，丢了改数据库或设 ADMIN_TOKEN 环境变量。</div>
  <label>口令（至少 8 位）</label><input id="p1" type="password" placeholder="设一个只有你知道的口令">
  <label>再输一次</label><input id="p2" type="password" placeholder="重复输入">
  <button onclick="setup()">设置并登录</button>
</div>

<div class="card" id="login">
  <div style="font-size:15px;margin-bottom:12px">管理员登录</div>
  <label>管理员口令</label><input id="pw" type="password" placeholder="输入后台口令">
  <button onclick="doLogin()">登录</button>
</div>

<div id="panel" class="hide">
<div class="layout">
  <aside class="sidebar" id="sidebar">
    <div class="brand"><strong>auv 管理</strong><small>控制台</small></div>
    <nav class="nav" aria-label="管理菜单">
      <button data-page="overview" onclick="goPage('overview')">概览</button>
      <button data-page="users" onclick="goPage('users')">用户管理</button>
      <button data-page="updates" onclick="goPage('updates')">版本与更新</button>
      <button data-page="content" onclick="goPage('content')">关于与赞助</button>
      <button data-page="sandbox" onclick="goPage('sandbox')">沙盒设置</button>
      <button data-page="security" onclick="goPage('security')">管理员安全</button>
    </nav>
    <div class="side-bottom"><button class="ghost bad" onclick="out()">退出登录</button></div>
  </aside>
  <main class="main">
    <div class="mobile-head"><button class="ghost" onclick="toggleMenu()" aria-label="打开菜单">☰</button><b>auv 管理</b></div>
    <div class="topbar"><div><h1 class="page-title" id="pageTitle">概览</h1><div class="sub" id="sub">—</div></div></div>
    <div class="page-content">
    <section class="page-view" id="page-overview"><div class="card"><b>管理概览</b><p>用户总数：<span class="tag" id="overviewCount">0</span></p><p>当前发布版本：<span class="tag" id="overviewVersion">未设置</span></p></div></section>
    <section class="page-view" id="page-users"><div class="card">
    <div class="row" style="justify-content:space-between"><div><b>用户列表</b> <span class="tag" id="cnt">0</span></div><button class="ghost" onclick="loadUsers()">刷新</button></div>
    <table><thead><tr><th>用户名</th><th>书签</th><th>状态</th><th>操作</th></tr></thead><tbody id="rows"></tbody></table>
    </div></section>
    <section class="page-view" id="page-updates"><div class="card">
    <div><b>版本与更新</b> <span class="tag" id="verTag">未设置</span></div>
    <div style="color:var(--mut);font-size:12px;margin-top:4px">客户端从这里取最新版本号与下载直链，仓库转私也能更新。</div>
    <label>版本号（形如 v0.7.9）</label><input id="mver" placeholder="v0.7.9">
    <label>APK 下载直链</label><input id="murl" placeholder="https://你的服务器/auv.apk">
    <label>更新说明（可空）</label><input id="mnote" placeholder="修了什么"><button onclick="saveMeta()">保存版本与更新</button>
  </div></section>
  <section class="page-view" id="page-content"><div class="card">
    <div><b>关于与赞助</b></div>
    <label>关于我们（可填写多行）</label><textarea id="mabout" rows="4" placeholder="介绍 auv 浏览器"></textarea>
    <label>赞助链接（可选）</label><input id="msponsor" placeholder="https://...">
    <label for="mqrfile">赞助二维码图片（选图后点保存，最大 2 MB）</label><input id="mqrfile" type="file" accept="image/png,image/jpeg,image/gif,image/webp">
    <label for="mqr">二维码图片地址（也可手动填写）</label><input id="mqr" placeholder="https://.../sponsor.png">
    <button id="saveContentButton" onclick="saveContent()" disabled>保存关于与赞助</button><div id="contentStatus" class="err" role="status"></div>
  </div></section>
  <section class="page-view" id="page-sandbox"><div class="card">
    <div><b>隔离沙盒</b> <span class="tag" id="sandboxStatus">检测中</span></div>
    <p id="sandboxRuntime" style="color:var(--mut);font-size:12px">运行环境状态读取中</p>
    <label><input id="sandboxEnabled" type="checkbox" style="width:auto"> 允许已登录用户调用隔离沙盒</label>
    <label>执行镜像</label><input id="sandboxImage" value="docker.io/library/python:3.12-alpine">
    <div class="row"><div style="flex:1"><label>最多附件数（1-50）</label><input id="sandboxMaxFiles" type="number" min="1" max="50"></div><div style="flex:1"><label>附件总量 MB（1-100）</label><input id="sandboxUploadMb" type="number" min="1" max="100"></div></div>
    <div class="row"><div style="flex:1"><label>单次运行秒数（1-300）</label><input id="sandboxTimeout" type="number" min="1" max="300"></div><div style="flex:1"><label>产物总量 MB（1-100）</label><input id="sandboxArtifactMb" type="number" min="1" max="100"></div></div>
    <div class="row"><div style="flex:1"><label>残留自动清理（天，1-30）</label><input id="sandboxKeepDays" type="number" min="1" max="30"></div><div style="flex:1"><label>任务目录残留</label><div id="sandboxUsage" style="color:var(--mut);font-size:12px">读取中</div></div></div>
    <div class="row"><button onclick="saveSandbox()">保存执行设置</button><button class="ghost" onclick="saveSandbox()">应用镜像</button><button class="ghost" onclick="runSandboxGc()">立即清理残留</button></div>
    <p id="sandboxGcStatus" role="status"></p>
    <p id="sandboxPullStatus" role="status"></p>
    <button class="ghost" onclick="pullSandboxPython()">下载 / 更新 Python 镜像</button>
    <b>语言运行时镜像</b><p style="color:var(--mut);font-size:12px">每种语言单独拉取。任务仍使用独立容器、禁网和资源限额；Go、Rust、Java 编译运行需要额外存储空间。</p>
    <div id="runtimeRows"></div>
  </div><div class="card">
    <div><b>Alpine Rootfs 环境</b> <span class="tag" id="rootfsStatus">读取中</span></div>
    <p id="rootfsInfo" style="color:var(--mut);font-size:12px"></p>
    <div class="row"><button class="ghost" onclick="rootfsAction('download')">下载 / 更新 Rootfs</button><button class="ghost" onclick="rootfsAction('import')">从项目载入</button><button class="ghost" onclick="rootfsAction('export')">归档到项目</button><button class="ghost" onclick="loadSandbox()">刷新</button></div>
    <p id="rootfsJob" role="status"></p>
  </div><div class="card">
    <b>软件源（OpenMinis Rootfs 配置）</b>
    <p style="color:var(--mut);font-size:12px">选择并测速；保存后写入已安装 Rootfs 的 APK、pip、npm 配置。镜像源配置随项目配置文件迁移。</p>
    <div id="mirrorRows"></div><button onclick="saveMirrors()">保存软件源配置</button>
  </div><div class="card">
    <b>项目数据目录</b><p style="color:var(--mut);font-size:12px">Rootfs 与压缩归档保存在 AUV/sandbox/rootfs/，打包项目时一并迁移。Rootfs 是运行环境文件，不替代当前容器隔离执行器。</p>
    <p id="rootfsPath" style="color:var(--mut);font-size:12px;word-break:break-all"></p>
  </div></section>
  <section class="page-view" id="page-security"><div class="card">
    <div><b>改管理员口令</b></div><label>新口令</label><input id="np" type="password" placeholder="至少 8 位"><button onclick="changePw()">改口令</button>
  </div></section>
  </div>
  <div class="err" id="panelErr"></div>
  </main>
</div>
</div>
<script>
let pw = sessionStorage.getItem('auvpw') || '';
const A = '/jiaq/';
function show(id){document.getElementById(id).classList.remove('hide')}
function hide(id){document.getElementById(id).classList.add('hide')}
function err(t){const el=document.getElementById('panel').classList.contains('hide')?document.getElementById('authErr'):document.getElementById('panelErr');if(el)el.textContent=t||''}
const pageNames={overview:'概览',users:'用户管理',updates:'版本与更新',content:'关于与赞助',sandbox:'沙盒设置',security:'管理员安全'};
function goPage(name,push=true){
  if(!pageNames[name]) name='overview';
  document.querySelectorAll('.page-view').forEach(v=>v.classList.toggle('active',v.id==='page-'+name));
  document.querySelectorAll('.nav button').forEach(b=>b.classList.toggle('active',b.dataset.page===name));
  document.getElementById('pageTitle').textContent=pageNames[name];
  if(push) history.pushState({page:name},'', '#'+name);
  document.getElementById('sidebar').classList.remove('open');
  if(name==='users') loadUsers();
  if(name==='updates'||name==='content') loadMeta();
  if(name==='sandbox') loadSandbox();
}
function toggleMenu(){document.getElementById('sidebar').classList.toggle('open')}
window.addEventListener('popstate',()=>goPage(location.hash.slice(1),false));
async function call(path, body){
  const r = await fetch(A + path, {method:'POST', headers:{'Content-Type':'application/json','Authorization':'Bearer '+pw}, body: JSON.stringify(body||{})});
  const d = await r.json().catch(()=>({}));
  if(!r.ok) throw new Error(d.error || ('HTTP '+r.status));
  return d;
}
async function boot(){
  const r = await fetch('/jiaq/state'); const d = await r.json();
  document.getElementById('authSub').textContent = d.admins ? '管理口令已设置 · 接口 /jiaq/login · 数据库本地 sqlite' : '首次使用，先设置管理员口令';
  if(d.admins){ hide('setup'); show('login'); if(pw) tryLogin(); }
  else { show('setup'); hide('login'); }
}
async function tryLogin(){ try{ await call('login'); enter(); }catch(e){ err(e.message); } }
function enter(){
  sessionStorage.setItem('auvpw', pw);
  hide('setup'); hide('login'); show('panel'); hide('authHeader'); err('');
  document.getElementById('sub').textContent = '管理口令已设置 · 已登录 · 数据库本地 sqlite';
  goPage(location.hash.slice(1)||'overview', false);
  loadUsers();
  loadMeta();
}
document.getElementById('pw').addEventListener('keydown', e=>{ if(e.key==='Enter') doLogin(); });
async function doLogin(){ pw = document.getElementById('pw').value; err(''); try{ await call('login'); enter(); }catch(e){ err(e.message); } }
async function setup(){
  const a = document.getElementById('p1').value, b = document.getElementById('p2').value;
  if(a.length < 8) return err('口令至少 8 位');
  if(a !== b) return err('两次输入不一致');
  pw = a; err('');
  try{ await call('password', {password:a}); enter(); }catch(e){ err(e.message); }
}
let rootfsState=null;
function fmtBytes(n){n=+n||0;if(n<1024)return n+' B';if(n<1048576)return (n/1024).toFixed(1)+' KB';if(n<1073741824)return (n/1048576).toFixed(1)+' MB';return (n/1073741824).toFixed(2)+' GB';}
async function runSandboxGc(){
 try{
  document.getElementById('sandboxGcStatus').textContent='清理中…';
  const d=await call('sandbox',{action:'gc'});
  document.getElementById('sandboxGcStatus').textContent=d.busy?d.message:('清理完成：删除 '+d.containers.length+' 个残留容器、'+d.dirs.length+' 个目录，释放 '+fmtBytes(d.bytes_freed)+((d.errors||[]).length?'；'+d.errors.length+' 项失败':''));
  loadSandbox();
 }catch(e){document.getElementById('sandboxGcStatus').textContent='清理失败：'+(e.message||e);}
}
async function loadSandbox(){
  try{
    const d=await call('sandbox',{action:'get'});
    document.getElementById('sandboxEnabled').checked=d.enabled;
    document.getElementById('sandboxImage').value=d.image||'';
    document.getElementById('sandboxMaxFiles').value=d.max_files||10;
    document.getElementById('sandboxUploadMb').value=d.max_upload_mb||20;
    document.getElementById('sandboxTimeout').value=d.timeout||60;
    document.getElementById('sandboxArtifactMb').value=d.max_artifact_mb||20;
    document.getElementById('sandboxKeepDays').value=d.keep_days||3;
    document.getElementById('sandboxUsage').textContent=(d.tasks?d.tasks.dirs+' 个目录 · '+fmtBytes(d.tasks.bytes):'—');
    if(d.gc?.last)document.getElementById('sandboxGcStatus').textContent='上次清理：'+new Date(d.gc.last*1000).toLocaleString()+(d.gc.result&&d.gc.result.errors?.length?'（有 '+d.gc.result.errors.length+' 项失败）':'（成功）');
    document.getElementById('sandboxStatus').textContent=d.available?'可运行':'不可运行';
    document.getElementById('sandboxRuntime').textContent='执行器：'+(d.runtime||'未安装')+'；镜像：'+(d.image_present?'已下载':'未下载')+(d.error?'；'+d.error:'');
    document.getElementById('sandboxPullStatus').textContent=d.pull?.message||'';
    renderRuntimes(d.runtimes||[]);
    if((d.runtimes||[]).some(x=>x.job?.running))setTimeout(loadSandbox,2500);
    const r=await call('sandbox',{action:'rootfs-state'}); rootfsState=r;
    document.getElementById('rootfsStatus').textContent=r.installed?'已安装':'未安装';
    document.getElementById('rootfsInfo').textContent='Alpine '+r.version+' · '+r.arch+' · '+(r.installed?(r.rootfs_size/1048576).toFixed(1)+' MB':'未下载')+' · 项目归档 '+(r.archive_present?(r.archive_size/1048576).toFixed(1)+' MB':'无');
    document.getElementById('rootfsPath').textContent=r.rootfs_path;
    const j=r.job||{}; document.getElementById('rootfsJob').textContent=j.running?j.message+' · '+(j.bytes/1048576).toFixed(1)+' MB'+(j.total?' / '+(j.total/1048576).toFixed(1)+' MB':''):j.message;
    renderMirrors(r);
    if(j.running)setTimeout(loadSandbox,2000);
  }catch(e){err('读取沙盒环境失败：'+e.message)}
}
async function pullSandboxPython(){try{const d=await call('sandbox',{action:'pull'});document.getElementById('sandboxPullStatus').textContent=d.message||'Python 镜像拉取已开始';setTimeout(loadSandbox,1500);}catch(e){err('Python 镜像拉取失败：'+e.message)}}
function renderRuntimes(items){
 const box=document.getElementById('runtimeRows'); box.innerHTML='';
 const labels={python:'Python 3.12',node:'Node.js 22',java:'Java 17',go:'Go 1.23',rust:'Rust',php:'PHP 8.3'};
 items.forEach(x=>{const row=document.createElement('div');row.className='row';row.style.margin='8px 0';
  const text=document.createElement('span');text.style.flex='1';text.textContent=(labels[x.id]||x.id)+' · '+x.image+' · '+(x.present?'已下载':'未下载');row.appendChild(text);
  const button=document.createElement('button');button.className='ghost';button.textContent=x.job?.running?'拉取中':'下载 / 更新';button.disabled=!!x.job?.running;
  button.onclick=async()=>{button.disabled=true;try{await call('sandbox',{action:'runtime-pull',runtime:x.id});await loadSandbox();}catch(e){err('镜像拉取失败：'+e.message);button.disabled=false;}};row.appendChild(button);
  if(x.job?.message){const status=document.createElement('small');status.textContent=x.job.message;row.appendChild(status);}box.appendChild(row);});
}
function renderMirrors(d){
 const box=document.getElementById('mirrorRows'); box.innerHTML='';
 for(const category of ['alpine','pip','npm']){
  const row=document.createElement('div'); row.className='row'; row.style.margin='8px 0';
  const label=document.createElement('b'); label.style.minWidth='62px'; label.textContent={alpine:'Alpine APK',pip:'Python pip',npm:'Node.js npm'}[category]; row.appendChild(label);
  const select=document.createElement('select'); select.id='mirror-'+category; select.style.flex='1'; select.style.minWidth='0';
  (d.mirrors[category]||[]).forEach(m=>{const o=document.createElement('option');o.value=m.id;o.textContent=m.name+' · '+m.url;select.appendChild(o)});
  select.value=(d.selected||{})[category]||'official'; row.appendChild(select);
  const test=document.createElement('button'); test.className='ghost';test.textContent='测速';test.onclick=async()=>{test.disabled=true;try{const x=await call('sandbox',{action:'mirror-test',category,mirror:select.value});test.textContent=x.ok?x.ms+' ms':'失败';}catch(e){test.textContent='失败';}finally{test.disabled=false;}};row.appendChild(test);box.appendChild(row);
 }
}
async function rootfsAction(action){try{const d=await call('sandbox',{action});document.getElementById('rootfsJob').textContent=d.message||'任务已启动';loadSandbox();}catch(e){err('Rootfs 操作失败：'+e.message)}}
async function saveMirrors(){try{const mirrors={};for(const c of ['alpine','pip','npm'])mirrors[c]=document.getElementById('mirror-'+c).value;await call('sandbox',{action:'mirrors-save',mirrors});alert('软件源已保存并应用');loadSandbox();}catch(e){err('保存软件源失败：'+e.message)}}
async function saveSandbox(){
 try{const d=await call('sandbox',{action:'save',enabled:document.getElementById('sandboxEnabled').checked,image:document.getElementById('sandboxImage').value.trim(),max_files:+document.getElementById('sandboxMaxFiles').value,max_upload_mb:+document.getElementById('sandboxUploadMb').value,timeout:+document.getElementById('sandboxTimeout').value,max_artifact_mb:+document.getElementById('sandboxArtifactMb').value,keep_days:+document.getElementById('sandboxKeepDays').value});
 document.getElementById('sandboxStatus').textContent=d.available?'可运行':'不可运行';document.getElementById('sandboxRuntime').textContent='执行器：'+(d.runtime||'未安装')+'；镜像：'+(d.image_present?'已下载':'未下载')+(d.error?'；'+d.error:'');alert('沙盒执行设置已保存');
 }catch(e){err('保存沙盒配置失败：'+e.message)}
}
async function loadUsers(){
  try{
    const d = await call('users', {action:'list'});
    const rows = document.getElementById('rows'); rows.innerHTML='';
    document.getElementById('cnt').textContent = d.users.length;
    document.getElementById('overviewCount').textContent = d.users.length;
    d.users.forEach(u=>{
      const tr = document.createElement('tr');
      tr.innerHTML = '<td>' + esc(u.username) + '</td><td>' + u.bookmarks + '</td>' +
        '<td><span class="tag' + (u.disabled?' off':'') + '">' + (u.disabled?'停用':'正常') + '</span></td>' +
        '<td class="row"><button class="ghost" data-a="toggle" data-u="' + esc(u.username) + '">' +
        (u.disabled?'启用':'停用') + '</button><button class="ghost bad" data-a="del" data-u="' +
        esc(u.username) + '">删除</button></td>';
      rows.appendChild(tr);
    });
  }catch(e){ err(e.message); }
}
document.getElementById('rows').addEventListener('click', async e=>{
  const b = e.target.closest('button'); if(!b) return;
  const u = b.dataset.u, a = b.dataset.a;
  if(a==='del' && !confirm('删除用户 '+u+'？书签一并清除')) return;
  try{
    if(a==='del') await call('users', {action:'delete', username:u});
    else{
      const cur = b.textContent === '启用' ? 'enable' : 'disable';
      await call('users', {action:cur, username:u});
    }
    loadUsers();
  }catch(err2){ err(err2.message); }
});
async function loadMeta(){
  try{
    const d = await call('meta', null);
    document.getElementById('mver').value = d.version || '';
    document.getElementById('murl').value = d.url || '';
    document.getElementById('mnote').value = d.notes || '';
    document.getElementById('mabout').value = d.about || '';
    document.getElementById('msponsor').value = d.sponsor_url || '';
    document.getElementById('mqr').value = d.sponsor_qr_url || '';
    document.getElementById('verTag').textContent = d.version ? d.version : '未设置';
    document.getElementById('overviewVersion').textContent = d.version || '未设置';
    document.getElementById('saveContentButton').disabled = false;
  }catch(e){ document.getElementById('contentStatus').textContent = '读取配置失败，请刷新页面。' + e.message; }
}
async function saveMeta(){
  const version = document.getElementById('mver').value.trim();
  const url = document.getElementById('murl').value.trim();
  if(!version) return err('请填写版本号');
  try{
    const d = await call('meta', {version:version, url:url, notes:document.getElementById('mnote').value.trim()});
    document.getElementById('verTag').textContent = d.version || '未设置';
    alert('已保存：' + (d.version || '无版本号'));
  }catch(e){ err(e.message); }
}
async function saveContent(){
  const button = document.getElementById('saveContentButton');
  const status = document.getElementById('contentStatus');
  const qrFile = document.getElementById('mqrfile');
  const qrUrl = document.getElementById('mqr');
  if(button.disabled) return;
  button.disabled = true;
  qrFile.disabled = true;
  status.style.color = 'var(--mut)';
  status.textContent = '正在保存…';
  try{
    const body = {about:document.getElementById('mabout').value.trim(),
      sponsor_url:document.getElementById('msponsor').value.trim()};
    const file = qrFile.files[0];
    if(file){
      if(file.size > 2*1024*1024) throw new Error('二维码图片不能超过 2 MB');
      body.image_base64 = await new Promise((resolve,reject)=>{
        const reader = new FileReader();
        reader.onload = () => resolve(reader.result);
        reader.onerror = () => reject(new Error('无法读取所选图片'));
        reader.readAsDataURL(file);
      });
    }else{
      body.sponsor_qr_url = qrUrl.value.trim();
    }
    const saved = await call('meta', body);
    if(typeof saved.sponsor_qr_url !== 'string' || (file && !saved.sponsor_qr_url))
      throw new Error('服务器未确认保存二维码，请刷新后台后重试');
    qrUrl.value = saved.sponsor_qr_url;
    qrFile.value = '';
    status.style.color = 'var(--ac)';
    status.textContent = file ? '已保存，二维码已发布。' : '关于与赞助已保存。';
  }catch(e){
    status.style.color = 'var(--bad)';
    status.textContent = '保存失败。' + e.message;
  }finally{
    qrFile.disabled = false;
    button.disabled = false;
  }
}
async function changePw(){
  const np = document.getElementById('np').value;
  if(np.length < 8) return err('新口令至少 8 位');
  try{ await call('password', {password:np}); pw = np; sessionStorage.setItem('auvpw', pw);
    document.getElementById('np').value=''; alert('口令已更新'); }
  catch(e){ err(e.message); }
}
function out(){ sessionStorage.removeItem('auvpw'); pw=''; hide('panel'); hide('setup'); show('login'); document.getElementById('pw').value=''; err(''); }
function esc(s){ return String(s).replace(/[&<>"']/g, c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c])); }
boot();
</script></body></html>"""

class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = "auv-cloud/1.0"

    def log_message(self, fmt, *args):
        if os.environ.get("VERBOSE"):
            print("%s - %s" % (self.address_string(), fmt % args), flush=True)

    def _token(self):
        header = self.headers.get("Authorization", "")
        return header[7:].strip() if header.startswith("Bearer ") else ""

    def _serve_file(self, path, mime=None, filename=None):
        try:
            f = open(path, "rb")
        except FileNotFoundError:
            self._send(404, {"error": "文件未设置"})
            return
        with f:
            if mime is None:
                mime = qr_type(f.read(12))
                f.seek(0)
            if not mime:
                self._send(404, {"error": "图片格式无效"})
                return
            self.send_response(200)
            self.send_header("Content-Type", mime)
            self.send_header("Content-Length", str(os.fstat(f.fileno()).st_size))
            self.send_header("Cache-Control", "no-store")
            self.send_header("X-Content-Type-Options", "nosniff")
            if filename:
                self.send_header("Content-Disposition", f'attachment; filename="{filename}"')
            self.end_headers()
            try:
                shutil.copyfileobj(f, self.wfile)
            except (BrokenPipeError, ConnectionResetError):
                pass

    def _send(self, code, payload):
        body = json.dumps(payload, ensure_ascii=False).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _body(self):
        length = int(self.headers.get("Content-Length") or 0)
        if length <= 0:
            return {}
        if self.path == "/api/sandbox/run" and length > sandbox.MAX_UPLOAD:
            raise ValueError("沙盒附件和代码请求超过管理员限额")
        if length > (sandbox.MAX_UPLOAD if self.path == "/api/sandbox/run" else 4 * 1024 * 1024):
            raise ValueError("请求过大")
        return json.loads(self.rfile.read(length).decode("utf-8") or "{}")

    def _admin_ok(self):
        """管理口令：ADMIN_TOKEN 环境变量优先，其次库里 admins 表的 PBKDF2 口令。"""
        token = self._token()
        if not token:
            return False
        if ADMIN_TOKEN and hmac.compare_digest(token, ADMIN_TOKEN):
            return True
        with _db_lock, db() as conn:
            row = conn.execute("SELECT salt,pw_hash FROM admins WHERE id=1").fetchone()
        if not row:
            return False
        return hmac.compare_digest(row["pw_hash"], hash_pw(token, row["salt"]))

    def do_GET(self):
        if self.path.startswith("/api/ping"):
            self._send(200, {"ok": True, "time": int(time.time())})
            return
        if self.path.startswith("/jiaq"):
            if self.path.startswith("/jiaq/meta"):
                if not self._admin_ok():
                    self._send(401, {"error": "需要管理员口令"})
                    return
                self._send(200, get_meta())
                return
            if self.path.startswith("/jiaq/state"):
                self._send(200, {"admins": admin_count(), "env_token": bool(ADMIN_TOKEN)})
                return
            if self.path.startswith("/jiaq/sandbox"):
                if not self._admin_ok():
                    self._send(401, {"error": "需要管理员口令"})
                    return
                self._send(200, sandbox_admin_state())
                return
            body = ADMIN_PAGE.encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            return
        if self.path.startswith("/api/version"):
            self._send(200, get_meta())
            return
        path = self.path.split("?", 1)[0]
        apk = re.fullmatch(r"/dl/auv-([0-9]{1,4}\.[0-9]{1,2}\.[0-9]{1,2})\.apk", path)
        if apk:
            self._serve_file(release_file(apk[1]), "application/vnd.android.package-archive", path.rsplit("/", 1)[1])
            return
        if path == SPONSOR_QR_URL:
            with _db_lock, db() as conn:
                row = conn.execute("SELECT image FROM sponsor_qr WHERE id=1").fetchone()
            if row is None:
                self._serve_file(SPONSOR_QR_PATH)
                return
            image = row["image"]
            self.send_response(200)
            self.send_header("Content-Type", qr_type(image))
            self.send_header("Content-Length", str(len(image)))
            self.send_header("Cache-Control", "no-store")
            self.send_header("X-Content-Type-Options", "nosniff")
            self.end_headers()
            try:
                self.wfile.write(image)
            except (BrokenPipeError, ConnectionResetError):
                pass
            return
        if self.path.startswith("/api/me"):
            user = user_by_token(self._token())
            if not user:
                self._send(401, {"error": "登录已失效，重新登录"})
                return
            self._send(200, {"user": public_user(user), "ai": ai_config(user)})
            return
        self._send(404, {"error": "not found"})

    def _client_ip(self):
        """反代后取真实客户端 IP：X-Real-IP > X-Forwarded-For 首个 > 兜底直连地址。"""
        real = (self.headers.get("X-Real-IP") or "").strip()
        if real:
            return real
        fwd = (self.headers.get("X-Forwarded-For") or "").strip()
        if fwd:
            return fwd.split(",")[0].strip()
        return self.client_address[0]

    def do_POST(self):
        ip = self._client_ip()
        try:
            body = self._body()
        except Exception:
            self._send(400, {"error": "请求格式错误"})
            return
        try:
            if self.path.startswith("/api/register"):
                self._send(200, do_register(body, ip))
                return
            if self.path.startswith("/api/login"):
                self._send(200, do_login(body, ip))
                return
            if self.path.startswith("/api/logout"):
                token = self._token()
                if token:
                    with _db_lock, db() as conn:
                        conn.execute("DELETE FROM tokens WHERE token_sha=?", (token_sha(token),))
                self._send(200, {"ok": True})
                return
            if self.path.startswith("/api/sync"):
                user = user_by_token(self._token())
                if not user:
                    self._send(401, {"error": "登录已失效，重新登录"})
                    return
                self._send(200, do_sync(user, body))
                return
            if self.path == "/api/sandbox/run":
                user = user_by_token(self._token())
                if not user:
                    self._send(401, {"error": "登录已失效，重新登录"})
                    return
                try:
                    with _db_lock, db() as conn:
                        enabled_row = conn.execute("SELECT v FROM app_meta WHERE k='sandbox.enabled'").fetchone()
                    sandbox.ENABLED = enabled_row is None or enabled_row[0] == "1"
                    with _db_lock, db() as conn:
                        image_row = conn.execute("SELECT v FROM app_meta WHERE k='sandbox.image'").fetchone()
                    if image_row:
                        sandbox.IMAGE = image_row[0]
                    result = sandbox.run(body.get("code"), body.get("files", []), body.get("runtime", "auto"))
                except ValueError as exc:
                    self._send(400, {"error": str(exc)})
                    return
                except RuntimeError as exc:
                    self._send(503, {"error": str(exc)})
                    return
                result["task_id"] = secrets.token_urlsafe(12)
                self._send(200, result)
                return
            if self.path.startswith("/jiaq/sandbox"):
                if not self._admin_ok():
                    self._send(401, {"error": "需要管理员口令"})
                    return
                try:
                    action = body.get("action")
                    if action in ("runtime-pull", "runtime-image-state"):
                        result = runtime_image_action(action, body.get("runtime"))
                    elif action == "save":
                        result = save_sandbox_settings(body)
                    elif action == "pull":
                        result = pull_sandbox_image()
                    elif action == "rootfs-state":
                        with _db_lock, db() as conn:
                            selected = json.loads(dict(conn.execute("SELECT k,v FROM app_meta WHERE k='rootfs.mirrors'").fetchall()).get("rootfs.mirrors", "{}"))
                        result = rootfs_env.state(selected)
                    elif action == "download":
                        with _db_lock, db() as conn:
                            selected = json.loads(dict(conn.execute("SELECT k,v FROM app_meta WHERE k='rootfs.mirrors'").fetchall()).get("rootfs.mirrors", "{}"))
                        result = rootfs_env.start_download(selected)
                    elif action == "import":
                        with _db_lock, db() as conn:
                            selected = json.loads(dict(conn.execute("SELECT k,v FROM app_meta WHERE k='rootfs.mirrors'").fetchall()).get("rootfs.mirrors", "{}"))
                        result = {"message": rootfs_env.import_archive(selected)}
                    elif action == "export":
                        result = {"message": rootfs_env.export_archive()}
                    elif action == "gc":
                        result = sandbox.gc(reason="manual")
                    elif action == "mirrors-save":
                        selected = rootfs_env.validate_mirrors(body.get("mirrors", {}))
                        now = int(time.time())
                        with _db_lock, db() as conn:
                            conn.execute("INSERT INTO app_meta(k,v,updated) VALUES('rootfs.mirrors',?,?) ON CONFLICT(k) DO UPDATE SET v=excluded.v,updated=excluded.updated", (json.dumps(selected), now))
                        rootfs_env.apply_configs(selected)
                        result = {"saved": True}
                    elif action == "mirror-test":
                        result = rootfs_env.test_mirror(str(body.get("category", "")), str(body.get("mirror", "")))
                    else:
                        result = sandbox_admin_state()
                    self._send(200, result)
                except ValueError as exc:
                    self._send(400, {"error": str(exc)})
                return
            if self.path.startswith("/jiaq/meta"):
                if not self._admin_ok():
                    self._send(401, {"error": "需要管理员口令"})
                    return
                self._send(200, set_meta(body) if self.command == "POST" else get_meta())
                return
            if self.path.startswith("/jiaq/sponsor-qr"):
                if not self._admin_ok():
                    self._send(401, {"error": "需要管理员口令"})
                    return
                saved = set_meta({"image_base64": body.get("image_base64")})
                self._send(200, {"ok": True, "url": saved["sponsor_qr_url"]})
                return
            if self.path.startswith("/jiaq/users"):
                if not self._admin_ok():
                    self._send(401, {"error": "需要管理员口令"})
                    return
                self._send(200, admin(body.get("action", "list"), body))
                return
            if self.path.startswith("/jiaq/password"):
                # 首次设置不需要口令；已设置过则必须带着现有口令才能改
                if admin_count() and not self._admin_ok():
                    self._send(401, {"error": "现有管理员口令不对"})
                    return
                first = set_admin_password(str(body.get("password", "")))
                self._send(200, {"ok": True, "first": first})
                return
            if self.path.startswith("/jiaq/login"):
                if not self._admin_ok():
                    self._send(401, {"error": "管理员口令不对"})
                    return
                self._send(200, {"ok": True, "users": admin("list", {})["users"]})
                return
            self._send(404, {"error": "not found"})
        except ValueError as exc:
            self._send(400, {"error": str(exc)})
        except Exception as exc:
            self._send(500, {"error": "服务器错误：%s" % exc})


def main():
    init_db()
    sandbox.configure({})
    threading.Thread(target=sandbox.startup_reap, name="sandbox-reap", daemon=True).start()
    sandbox.start_maintenance()
    print("auv-cloud 监听 0.0.0.0:%d · 数据库 %s" % (PORT, DB_PATH), flush=True)
    print("AI %s · 环境管理令牌 %s · 后台口令 %s" % (
        "开启" if AI_ENABLED else "关闭",
        "已配置" if ADMIN_TOKEN else "未配置",
        "已设置" if admin_count() else "未设置（打开 /jiaq 设置）"), flush=True)
    print("后台入口 http://127.0.0.1:%d/jiaq" % PORT, flush=True)
    ThreadingHTTPServer(("0.0.0.0", PORT), Handler).serve_forever()


if __name__ == "__main__":
    main()
