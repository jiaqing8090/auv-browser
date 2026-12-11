"""Project-local Alpine Rootfs and package mirror manager for AUV."""
import os
import re
import shutil
import tarfile
import tempfile
import threading
import time
import urllib.request

ROOT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "sandbox", "rootfs")
ALPINE_RELEASE = "3.21.3"
ARCH = "x86_64"
MIRRORS = {
    "alpine": [
        ("official", "Official CDN", "https://dl-cdn.alpinelinux.org/alpine/", "v3.21/main/x86_64/APKINDEX.tar.gz"),
        ("tuna", "Tsinghua TUNA", "https://mirrors.tuna.tsinghua.edu.cn/alpine/", "v3.21/main/x86_64/APKINDEX.tar.gz"),
        ("aliyun", "Alibaba", "https://mirrors.aliyun.com/alpine/", "v3.21/main/x86_64/APKINDEX.tar.gz"),
        ("ustc", "USTC", "https://mirrors.ustc.edu.cn/alpine/", "v3.21/main/x86_64/APKINDEX.tar.gz"),
        ("huawei", "Huawei", "https://repo.huaweicloud.com/alpine/", "v3.21/main/x86_64/APKINDEX.tar.gz"),
        ("tencent", "Tencent", "https://mirrors.cloud.tencent.com/alpine/", "v3.21/main/x86_64/APKINDEX.tar.gz"),
    ],
    "pip": [
        ("official", "PyPI", "https://pypi.org/simple", "https://pypi.org/pypi/pip/json"),
        ("tuna", "Tsinghua TUNA", "https://pypi.tuna.tsinghua.edu.cn/simple", "https://pypi.tuna.tsinghua.edu.cn/simple/pip/"),
        ("aliyun", "Alibaba", "https://mirrors.aliyun.com/pypi/simple", "https://mirrors.aliyun.com/pypi/simple/pip/"),
        ("ustc", "USTC", "https://pypi.mirrors.ustc.edu.cn/simple", "https://pypi.mirrors.ustc.edu.cn/simple/pip/"),
        ("huawei", "Huawei", "https://repo.huaweicloud.com/repository/pypi/simple", "https://repo.huaweicloud.com/repository/pypi/simple/pip/"),
    ],
    "npm": [
        ("official", "npm", "https://registry.npmjs.org/", "https://registry.npmjs.org/-/ping"),
        ("npmmirror", "npmmirror", "https://registry.npmmirror.com/", "https://registry.npmmirror.com/-/ping"),
        ("tencent", "Tencent", "https://mirrors.cloud.tencent.com/npm/", "https://mirrors.cloud.tencent.com/npm/-/ping"),
    ],
}
_lock = threading.Lock()
_job = {"running": False, "message": "", "bytes": 0, "total": 0, "finished": 0}


def choices():
    return {k: [{"id": i, "name": n, "url": u} for i, n, u, _ in vals] for k, vals in MIRRORS.items()}


def rootfs_dir():
    return os.path.join(ROOT, "alpine-" + ALPINE_RELEASE + "-" + ARCH)


def rootfs_url(mirror_id="official"):
    rows = {row[0]: row for row in MIRRORS["alpine"]}
    base = rows.get(mirror_id, rows["official"])[2].rstrip("/")
    return base + "/v3.21/releases/x86_64/alpine-minirootfs-" + ALPINE_RELEASE + "-x86_64.tar.gz"


def state(selected=None):
    path = rootfs_dir()
    archive = os.path.join(ROOT, "archives", "alpine-" + ALPINE_RELEASE + "-" + ARCH + ".tar.gz")
    with _lock:
        job = dict(_job)
    return {"version": ALPINE_RELEASE, "arch": ARCH, "installed": os.path.isdir(path),
            "rootfs_path": os.path.relpath(path, os.path.dirname(ROOT)),
            "rootfs_size": sum(os.lstat(os.path.join(dp, f)).st_size for dp, _, fs in os.walk(path) for f in fs) if os.path.isdir(path) else 0,
            "archive_present": os.path.isfile(archive), "archive_size": os.path.getsize(archive) if os.path.isfile(archive) else 0,
            "download_url": rootfs_url((selected or {}).get("alpine", "official")), "mirrors": choices(), "selected": selected or {}, "job": job}


def validate_mirrors(values):
    result = {}
    for category, entries in MIRRORS.items():
        chosen = str(values.get(category, "official"))
        if chosen not in {row[0] for row in entries}:
            raise ValueError("未知的软件源：" + category)
        result[category] = chosen
    return result


def apply_configs(mirror_ids):
    path = rootfs_dir()
    if not os.path.isdir(path):
        return
    by_id = {cat: {row[0]: row for row in rows} for cat, rows in MIRRORS.items()}
    alpine = by_id["alpine"][mirror_ids.get("alpine", "official")][2].rstrip("/")
    repos = "\n".join(alpine + "/v3.21/" + repo for repo in ("main", "community")) + "\n"
    os.makedirs(os.path.join(path, "etc", "apk"), exist_ok=True)
    with open(os.path.join(path, "etc", "apk", "repositories"), "w") as f:
        f.write(repos)
    pip = by_id["pip"][mirror_ids.get("pip", "official")][2].rstrip("/")
    os.makedirs(os.path.join(path, "etc", "pip"), exist_ok=True)
    with open(os.path.join(path, "etc", "pip", "pip.conf"), "w") as f:
        f.write("[global]\nindex-url = " + pip + "\n\n[install]\ntrusted-host = " + pip.split("/")[2] + "\n")
    npm = by_id["npm"][mirror_ids.get("npm", "official")][2]
    os.makedirs(os.path.join(path, "root"), exist_ok=True)
    with open(os.path.join(path, "root", ".npmrc"), "w") as f:
        f.write("registry=" + npm + "\n")


def _validate_members(members):
    for member in members:
        name = os.path.normpath(member.name)
        if name.startswith("../") or name == ".." or os.path.isabs(name):
            raise ValueError("Rootfs 压缩包包含非法路径")
        if member.issym() or member.islnk():
            if member.islnk() and os.path.isabs(member.linkname):
                raise ValueError("Rootfs 压缩包包含越界硬链接")
            target = os.path.normpath(os.path.join(os.path.dirname(name), member.linkname)) if member.issym() else os.path.normpath(member.linkname)
            if target.startswith("../") or target == "..":
                raise ValueError("Rootfs 压缩包包含越界链接")


def start_download(mirror_ids=None):
    with _lock:
        if _job["running"]:
            return {"started": False, **_job}
        _job.update(running=True, message="正在下载 Alpine Rootfs", bytes=0, total=0, finished=0)

    def worker():
        tmpdir = tempfile.mkdtemp(prefix="auv-rootfs-", dir=os.path.dirname(ROOT))
        try:
            os.makedirs(os.path.join(ROOT, "archives"), exist_ok=True)
            archive = os.path.join(ROOT, "archives", "alpine-" + ALPINE_RELEASE + "-" + ARCH + ".tar.gz")
            alpine_source = (mirror_ids or {}).get("alpine", "official")
            request = urllib.request.Request(rootfs_url(alpine_source), headers={"User-Agent": "AUV-Rootfs-Manager/1.0"})
            with urllib.request.urlopen(request, timeout=25) as response, open(os.path.join(tmpdir, "rootfs.tar.gz"), "wb") as out:
                total = int(response.headers.get("Content-Length", "0") or 0)
                with _lock:
                    _job["total"] = total
                while True:
                    chunk = response.read(256 * 1024)
                    if not chunk:
                        break
                    out.write(chunk)
                    with _lock:
                        _job["bytes"] += len(chunk)
            src = os.path.join(tmpdir, "rootfs.tar.gz")
            with tarfile.open(src, "r:gz") as tar:
                members = tar.getmembers()
                _validate_members(members)
                staging = os.path.join(tmpdir, "rootfs")
                tar.extractall(staging, members=members, filter="fully_trusted")
            os.makedirs(ROOT, exist_ok=True)
            dest = rootfs_dir()
            old = dest + ".old"
            if os.path.exists(old):
                shutil.rmtree(old)
            if os.path.exists(dest):
                os.replace(dest, old)
            os.replace(staging, dest)
            shutil.copy2(src, archive)
            apply_configs(mirror_ids or {})
            if os.path.exists(old):
                shutil.rmtree(old)
            message = "Alpine Rootfs 下载并安装完成"
        except Exception as exc:
            message = "Rootfs 下载失败：" + str(exc)[:600]
        finally:
            shutil.rmtree(tmpdir, ignore_errors=True)
            with _lock:
                _job.update(running=False, message=message, finished=int(time.time()))

    threading.Thread(target=worker, name="auv-rootfs-download", daemon=True).start()
    return {"started": True, **_job}


def export_archive():
    source = rootfs_dir()
    if not os.path.isdir(source):
        raise ValueError("当前没有已安装的 Alpine Rootfs")
    archive = os.path.join(ROOT, "archives", "alpine-" + ALPINE_RELEASE + "-" + ARCH + ".tar.gz")
    os.makedirs(os.path.dirname(archive), exist_ok=True)
    fd, tmp = tempfile.mkstemp(prefix="rootfs-", suffix=".tar.gz", dir=os.path.dirname(archive))
    os.close(fd)
    try:
        with tarfile.open(tmp, "w:gz", compresslevel=3) as tar:
            tar.add(source, arcname=".", recursive=True)
        os.replace(tmp, archive)
    finally:
        if os.path.exists(tmp):
            os.unlink(tmp)
    return "Alpine Rootfs 已归档到项目：" + os.path.relpath(archive, os.path.dirname(ROOT))


def import_archive(mirror_ids=None):
    archive = os.path.join(ROOT, "archives", "alpine-" + ALPINE_RELEASE + "-" + ARCH + ".tar.gz")
    if not os.path.isfile(archive):
        raise ValueError("项目归档中没有 Alpine Rootfs")
    os.makedirs(ROOT, exist_ok=True)
    with tarfile.open(archive, "r:gz") as tar:
        members = tar.getmembers()
        _validate_members(members)
        stage = rootfs_dir() + ".staging"
        if os.path.exists(stage):
            shutil.rmtree(stage)
        tar.extractall(stage, members=members, filter="fully_trusted")
    dest = rootfs_dir()
    if os.path.exists(dest):
        shutil.rmtree(dest)
    os.replace(stage, dest)
    apply_configs(mirror_ids or {})
    return "项目 Alpine Rootfs 已载入"


def test_mirror(category, mirror_id):
    entries = {r[0]: r for r in MIRRORS.get(category, [])}
    if mirror_id not in entries:
        raise ValueError("未知软件源")
    _, name, _, url = entries[mirror_id]
    req = urllib.request.Request(url, headers={"User-Agent": "AUV-Mirror-Test/1.0"}, method="HEAD")
    start = time.monotonic()
    try:
        with urllib.request.urlopen(req, timeout=8) as response:
            return {"ok": response.status < 400, "name": name, "ms": int((time.monotonic()-start)*1000)}
    except Exception as exc:
        return {"ok": False, "name": name, "error": str(exc)[:180]}
