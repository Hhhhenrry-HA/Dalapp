"""One fixed SSH exec. First line: install plan; remaining bytes: raw MCP stdio."""
import fcntl
import hashlib
import heapq
import http.client
import json
import os
from pathlib import Path
import re
import shutil
import signal
import stat
import subprocess
import sys
import urllib.parse


class Problem(Exception):
    pass


def require(ok, reason):
    if not ok:
        raise Problem(reason)


def respond(status, **values):
    print(json.dumps(dict(values, status=status), separators=(",", ":")), flush=True)


def check_directory(path):
    require(path.is_dir() and path.resolve() == path and path.stat().st_uid == os.getuid(), "folder")


def binaries(meta):
    bins = meta.get("bin")
    if isinstance(bins, str):
        bins = {package.split("/")[-1]: bins}
    require(isinstance(bins, dict) and 0 < len(bins) <= 32, "entry")
    for name, path in bins.items():
        require(re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}", name)
                and isinstance(path, str) and path, "entry")
    return bins


def lookup():
    registry = http.client.HTTPSConnection("registry.npmjs.org", timeout=15)
    try:
        registry.request("GET", "/" + urllib.parse.quote(package, safe="@") + "/" + revision)
        response = registry.getresponse()
        require(response.status == 200, "registry")
        raw = response.read(1048577)
        require(len(raw) <= 1048576, "registry")
        meta = json.loads(raw)
        require(meta["name"] == package and (revision == "latest" or revision == meta["version"]), "registry")
        checksum = meta["dist"]["integrity"]
        require(re.fullmatch(r"sha512-[a-zA-Z0-9+/]{86}==", checksum), "registry")
        return dict(version=meta["version"], integrity=checksum, entries=sorted(binaries(meta)),
                    engine=str((meta.get("engines") or {}).get("node", ""))[:100])
    finally:
        registry.close()


def execute(argv, directory, **kwargs):
    process = subprocess.Popen(argv, cwd=directory, env=environment,
                               stderr=subprocess.DEVNULL, start_new_session=True, **kwargs)
    try:
        return process.wait()
    finally:
        try:
            os.killpg(process.pid, signal.SIGKILL)
        except ProcessLookupError:
            pass
        process.wait(timeout=3)


def version(program, minimum):
    try:
        raw = subprocess.check_output([program, "--version"], cwd="/", env=environment,
                                      timeout=6, stdin=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        text = raw.decode().strip().lstrip("v")
        require(int(text.split(".")[0]) >= minimum, "runtime")
        return text
    except (OSError, subprocess.SubprocessError, ValueError):
        raise Problem("runtime")


def file_version(data, metadata):
    return "%s:%d:%d:%d" % (hashlib.sha256(data).hexdigest(), metadata.st_dev,
                            metadata.st_ino, metadata.st_ctime_ns)


def read_regular(parent, name, limit):
    require(stat.S_ISREG(os.stat(name, dir_fd=parent, follow_symlinks=False).st_mode), "not_regular")
    raw = os.open(name, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=parent)
    with os.fdopen(raw, "rb") as src:
        before = os.fstat(raw)
        require(stat.S_ISREG(before.st_mode), "not_regular")
        data = src.read(limit + 1)
        require(len(data) <= limit, "large")
        require(os.fstat(raw).st_ctime_ns == before.st_ctime_ns, "conflict")
        return data, before


def changes(parent, name, plan):
    try:
        fcntl.flock(parent, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError:
        raise Problem("busy")
    if plan["method"] == "mkdir":
        os.mkdir(name, mode=0o700, dir_fd=parent)
        os.fsync(parent)
        return respond("ok")

    data = plan["text"].encode("utf-8")
    tmp = ".dalapp-write-" + os.urandom(16).hex()
    fd = os.open(tmp, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600, dir_fd=parent)
    try:
        with os.fdopen(fd, "wb") as dst:
            dst.write(data)
            dst.flush()
            if plan["method"] == "save":
                current, metadata = read_regular(parent, name, plan["limit"])
                require(file_version(current, metadata) == plan["expected"], "conflict")
                require(metadata.st_uid == os.getuid() and metadata.st_nlink == 1 and
                        not metadata.st_mode & 0o7000 and os.access(name, os.W_OK, dir_fd=parent),
                        "read_only")
                os.fchown(fd, -1, metadata.st_gid)
                os.fchmod(fd, metadata.st_mode & 0o777)
            os.fsync(fd)
            if plan["method"] == "save":
                latest = os.stat(name, dir_fd=parent, follow_symlinks=False)
                require(os.path.samestat(metadata, latest) and
                        metadata.st_ctime_ns == latest.st_ctime_ns, "conflict")
                os.replace(tmp, name, src_dir_fd=parent, dst_dir_fd=parent)
                tmp = None
            else:
                os.link(tmp, name, src_dir_fd=parent, dst_dir_fd=parent, follow_symlinks=False)
                os.unlink(tmp, dir_fd=parent)
                tmp = None
            os.fsync(parent)
            return respond("ok", version=file_version(data, os.fstat(fd)))
    finally:
        if tmp is not None:
            os.unlink(tmp, dir_fd=parent)


def files(plan):
    method = plan["method"]
    parts = plan["parts"]
    flags = os.O_RDONLY | os.O_NOFOLLOW | os.O_DIRECTORY
    parent = os.open(Path.home().resolve(), flags)
    try:
        for part in parts if method == "list" else parts[:-1]:
            child = os.open(part, flags, dir_fd=parent)
            os.close(parent)
            parent = child
        if method == "list":
            after = plan.get("after", "")
            with os.scandir(parent) as entries:
                page = heapq.nsmallest(101, (
                    (item.name, item.is_dir(follow_symlinks=False))
                    for item in entries
                    if item.name > after and item.name.isprintable() and "\\" not in item.name
                    and (item.is_file(follow_symlinks=False) or item.is_dir(follow_symlinks=False))))
            return respond("ok", more=len(page) > 100,
                           entries=[dict(name=n, directory=d) for n, d in page[:100]])
        name = parts[-1]
        if method == "read":
            data, metadata = read_regular(parent, name, plan["limit"])
            require(b"\0" not in data, "not_text")
            return respond("ok", text=data.decode("utf-8"), version=file_version(data, metadata))
        return changes(parent, name, plan)
    except UnicodeError:
        raise Problem("not_text")
    except FileExistsError:
        raise Problem("exists")
    except FileNotFoundError:
        raise Problem("missing")
    except PermissionError:
        raise Problem("access")
    finally:
        os.close(parent)


def main():
    global package, revision, environment
    os.umask(0o077)
    line = sys.stdin.buffer.readline(1048577)
    require(line.endswith(b"\n") and len(line) <= 1048576, "input")
    plan = json.loads(line)
    require(sys.platform == "linux" and sys.version_info >= (3, 8), "runtime")
    op = plan["op"]
    if op == "login":
        return respond("ok")
    if op == "files":
        return files(plan)
    require(len(line) <= 262144, "input")
    package, revision = plan["package"], plan["version"]
    home = Path.home().resolve()
    environment = {"HOME": str(home), "PATH": "/usr/local/bin:/usr/bin:/bin", "LANG": "C.UTF-8"}
    if op == "inspect":
        require(os.access(home, os.W_OK), "folder")
        return respond("ok", node=version("node", 18), npm=version("npm", 8), **lookup())

    key = plan["id"]
    require(re.fullmatch("[0-9a-f]{32}", key), "input")
    root = home / ".dalapp-mcp"
    directory = root / key
    marker = directory / ".owner"
    if op == "install":
        details = lookup()
        require(details["integrity"] == plan["integrity"] and plan["entry"] in details["entries"], "mismatch")
        root.mkdir(mode=0o700, exist_ok=True)
    if op == "remove" and not os.path.lexists(root):
        return respond("ok")
    check_directory(root)
    if op == "install":
        directory.mkdir(mode=0o700)
    if op == "remove" and not os.path.lexists(directory):
        return respond("ok")
    check_directory(directory)
    lock = os.open(directory, os.O_NOFOLLOW | os.O_RDONLY | os.O_DIRECTORY)
    try:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError:
        raise Problem("busy")
    require(os.path.samestat(os.fstat(lock), directory.stat()), "folder")
    if op == "install":
        with marker.open("x") as output:
            output.write(key)
        (directory / "package.json").write_text('{"private":true}')
        environment.update(HOME=str(directory), npm_config_userconfig="/dev/null",
                           npm_config_globalconfig=str(directory / ".empty-config"),
                           npm_config_cache=str(directory / ".cache"), npm_config_git="/bin/false")
        status = execute(["npm", "install", "--prefix", str(directory), "--ignore-scripts", "--save-exact",
                          "--no-audit", "--no-fund", "--workspaces=false", "--engine-strict", "--omit=dev",
                          "--fetch-retries=0", "--fetch-timeout=25000", "--registry=https://registry.npmjs.org/",
                          "--", package + "@" + revision], directory,
                         stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL)
        require(status == 0, "install")
    require(marker.is_file() and not marker.is_symlink() and marker.read_text() == key, "folder")
    if op == "remove":
        require(shutil.rmtree.avoids_symlink_attacks, "folder")
        shutil.rmtree(directory)
        return respond("ok")

    locked = json.loads((directory / "package-lock.json").read_bytes())
    require(locked["packages"]["node_modules/" + package]["integrity"] == plan["integrity"], "mismatch")
    module = directory / "node_modules" / package
    check_directory(module)
    info = json.loads((module / "package.json").read_bytes())
    require(info["name"] == package and info["version"] == revision, "mismatch")
    entry = (module / binaries(info)[plan["entry"]]).resolve()
    require(module in entry.parents and entry.is_file(), "entry")
    require(op in ("install", "start"), "input")
    respond("ok")
    if op == "start":
        signal.alarm(60)
        execute(["node", "--", str(entry), *plan["arguments"]], directory)


def interrupt(*_):
    raise Problem("timeout")


for sig in (signal.SIGALRM, signal.SIGHUP, signal.SIGTERM):
    signal.signal(sig, interrupt)
signal.alarm(120)
try:
    main()
except Problem as error:
    respond(str(error))
except Exception:
    respond("operation")
