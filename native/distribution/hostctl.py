"""Install and control one verified Dalapp host for the current Linux user."""

import argparse
from contextlib import contextmanager
import json
import os
from pathlib import Path
import stat
import sys
import uuid

import layout
import release as r
from linux_runtime import Failure, check_runtime, native_arch, private_file, receipt, verified_slot
import user_service as system


# Local operations take input on stdin, never as command-line secrets.
OFFLINE = ("configure-service", "remove-service", "configure-resource", "remove-resource",
           "import-copy", "write-original", "check-home", "export", "backup", "sample", "rebuild-indexes")


def owner(user, action):
    unit = user / layout.UNIT_DIR / layout.UNIT
    root = user / layout.ROOT
    expected = expected_home(user)
    program = verified_slot(user, system.managed_unit(unit))
    state = system.managed_state(unit)
    if action in OFFLINE:
        r.require(not os.path.lexists(user / layout.SWITCH), "PENDING_SWITCH")
        r.require(system.stopped(state), "STOP_REQUIRED")
    elif action == "request":
        system.confirm_running(unit, program, root, expected)
    else:
        r.require(action == "discover-models", "INPUT")
    # No configuration, preview, key or private response is buffered by the
    # manager. The host checks identity while holding the writer lock.
    os.execve(program, [str(program), action, str(root)], {
        "HOME": str(user), "PATH": "/usr/bin:/bin", "LC_ALL": "C",
        layout.EXPECTED_HOME: expected,
    })


def user_directory(*, protect_local=False, preview=None):
    native_arch()
    import pwd
    uid = os.geteuid()
    user = r.unsymlinked_dir(Path(pwd.getpwuid(uid).pw_dir))
    # Private modes on the leaf do not stop another account from replacing
    # its writable parent before the next login or systemd activation.
    def check(path):
        info = path.lstat()
        # Ubuntu can create ~/.local as 0775. Never silently chmod a shared
        # tree or follow a replaced path. Offer this one change only after
        # verifying all parents and the current user's own directory.
        if (path == user / ".local" and stat.S_ISDIR(info.st_mode)
                and info.st_uid == uid and info.st_gid == os.getegid()
                and stat.S_IMODE(info.st_mode) == 0o775):
            fd = os.open(path, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
            try:
                current = os.fstat(fd)
                r.require(os.path.samestat(info, current) and current.st_uid == uid
                          and current.st_gid == info.st_gid and current.st_mode == info.st_mode
                          and "system.posix_acl_access" not in os.listxattr(fd), "ACCOUNT_PATH")
                if preview is not None:
                    preview["protect"] = True
                    return
                r.require(protect_local, "LOCAL_GROUP_WRITE")
                os.fchmod(fd, stat.S_IMODE(current.st_mode) & ~stat.S_IWGRP)
                info = path.lstat()
                r.require(os.path.samestat(current, info), "ACCOUNT_PATH")
            finally:
                os.close(fd)
        r.require(stat.S_ISDIR(info.st_mode) and info.st_uid in (0, uid)
                  and not info.st_mode & 0o022, "ACCOUNT_PATH")

    for path in (*reversed(user.parents), user):
        check(path)
    for relative in (layout.INSTALL, layout.UNIT_DIR):
        directory = user
        for name in relative.parts:
            directory = directory / name
            try:
                check(directory)
            except FileNotFoundError:
                break
    return user


def ensure(parent, relative):
    for name in relative.parts:
        parent = parent / name
        parent.mkdir(mode=0o700, exist_ok=True)
        r.unsymlinked_dir(parent)
    return parent


@contextmanager
def management_lock(user):
    # The installed directory itself is the mutex. No lease/journal survives a crash.
    import fcntl
    base = layout.private_dir(user / layout.INSTALL)
    fd = os.open(base, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        try:
            fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise Failure("manager", "BUSY") from None
        yield fd
    finally:
        os.close(fd)


def expected_home(user):
    layout.private_dir(user / layout.ROOT)
    data = private_file(user / layout.IDENTITY, 128, 0o600)
    token = data.partition(b"=")[2].removesuffix(b"\n").decode("ascii")
    r.require(data == layout.identity_file(token), "IDENTITY")
    return token


LEGACY = "dalapp-server.service"
LEGACY_UNIT = b"""# dalapp-managed-install-v1
[Unit]
Description=Dalapp Server
[Service]
Type=simple
UMask=0077
WorkingDirectory=%h/.local/share/dalapp-server/data
Environment="DALAPP_SERVER_DATA=%h/.local/share/dalapp-server/data"
Environment=PATH=/usr/bin:/bin
ExecStart="%h/.local/share/dalapp-server/current/bin/dalapp-server" serve
Restart=on-failure
[Install]
WantedBy=default.target
"""


def previous(user):
    folder = user / ".local/share/dalapp-server"
    unit = user / layout.UNIT_DIR / LEGACY
    info = system.properties(LEGACY)
    if (not os.path.lexists(folder) and not os.path.lexists(unit)
            and info["LoadState"] == "not-found"):
        return None
    r.require(os.path.lexists(folder) and os.path.lexists(unit) and info["LoadState"] == "loaded"
              and info["FragmentPath"] == str(unit) and not info["DropInPaths"]
              and info["NeedDaemonReload"] == "no" and info["UnitFileState"] in ("enabled", "disabled")
              and not os.path.lexists(folder / "pending"), "OLD_WRITER")
    layout.private_dir(folder)
    layout.private_dir(folder / "data")
    r.require(private_file(folder / "owner", 128, 0o600) == b"dalapp-managed-install-v1\n"
              and private_file(unit, r.MAX_MANIFEST, 0o600) == LEGACY_UNIT
              and (folder / "data/server.sqlite").is_file(), "OLD_WRITER")
    return info


def legacy_stopped(info):
    # systemd may retain the Java launcher's SIGTERM status after a requested
    # stop. The migration reader also takes the original FileChannel lock.
    return system.stopped(info) or (info["MainPID"] == "0"
        and info["ActiveState"] == "inactive" and info["Result"] == "success"
        and (info["ExecMainCode"], info["ExecMainStatus"]) in (("2", "15"), ("1", "143")))


def old_host_absent(user):
    info = previous(user)
    if info:
        r.require(legacy_stopped(info) and info["UnitFileState"] == "disabled"
                  and (user / layout.ROOT / "handover-v37.json").is_file(), "OLD_WRITER")


def legacy_directory(user):
    # Read the original identity without loading a manager token or chat content.
    from contextlib import closing
    database = user / ".local/share/dalapp-server/data/server.sqlite"
    r.require(stat.S_ISREG(database.lstat().st_mode), "OLD_WRITER")
    try:
        import sqlite3
    except ImportError:
        raise Failure("inspect", "SQLITE") from None
    try:
        with closing(sqlite3.connect(database.as_uri() + "?mode=ro", uri=True)) as db:
            db.execute("PRAGMA trusted_schema=OFF")
            db.execute("BEGIN")
            row = db.execute("SELECT id FROM device WHERE singleton=1").fetchone()
            names = [json.loads(item[0])["name"] for item in db.execute(
                "SELECT profile FROM assistants WHERE profile IS NOT NULL ORDER BY id")]
    except sqlite3.Error:
        raise Failure("inspect", "OLD_WRITER") from None
    r.require(row and isinstance(row[0], str) and row[0], "OLD_WRITER")
    r.require(all(isinstance(name, str) and name.strip() for name in names), "OLD_WRITER")
    return {"legacy": row[0], "people": names}


@contextmanager
def paused_legacy(user, expected_legacy):
    original = previous(user)
    if expected_legacy is not None:
        r.require(bool(original) == bool(expected_legacy), "CHANGED")
    if not original:
        yield None
        return
    running = original["ActiveState"] == "active"
    enabled = original["UnitFileState"] == "enabled"
    r.require(running or legacy_stopped(original), "OLD_WRITER")
    try:
        if running:
            system.control("stop", LEGACY)
            stopped = previous(user)
            if (stopped and stopped["ActiveState"] == "failed" and stopped["MainPID"] == "0"
                    and stopped["ExecMainCode"] == "1" and stopped["ExecMainStatus"] == "143"):
                system.control("reset-failed", LEGACY)
        if enabled:
            system.control("disable", LEGACY)
        info = previous(user)
        r.require(info and legacy_stopped(info) and info["UnitFileState"] == "disabled", "OLD_WRITER")
        if expected_legacy:
            r.require(legacy_directory(user)["legacy"] == expected_legacy, "CHANGED")
        yield user / ".local/share/dalapp-server/data"
    except Exception:
        # Destination is unpublished. Only the original service may run.
        state = previous(user)
        if state and enabled and state["UnitFileState"] == "disabled":
            system.control("enable", LEGACY)
        if state and running and legacy_stopped(state):
            system.control("start", LEGACY)
        raise


def initialize_home(user, program, destination, *, expected_legacy=None):
    with paused_legacy(user, expected_legacy) as source:
        if source is None:
            return receipt(program, "init", destination)
        return receipt(program, "upgrade37", destination, source=source)


def stage_slot(user, arch, pin, raw, binary):
    root = user / layout.ROOT
    slots = layout.private_dir(ensure(user, layout.SLOTS))
    token = f"{pin}-{arch}-{uuid.uuid4().hex}"
    folder = slots / token
    folder.mkdir(mode=0o700)
    layout.exclusive(folder / r.MANIFEST, raw)
    layout.exclusive(folder / r.PROGRAM, binary)
    (folder / r.PROGRAM).chmod(0o500)
    layout.sync_dir(folder)
    layout.sync_dir(slots)
    program = verified_slot(user, token)
    check_runtime(program, root)
    return token, program


def publish_unit(unit, token):
    layout.atomic_file(unit.parent, unit.name, layout.render_unit(token).encode("utf-8"))
    system.control("daemon-reload")
    system.managed_state(unit)


def install(user, source, pin, initialize):
    arch = native_arch()
    raw = r.read_file(source / r.MANIFEST, r.MAX_MANIFEST)
    binary = r.verify_selected(source, raw, pin, arch)
    r.require(r.elf_arch(binary, runtime=True) == arch, "ARCH_MISMATCH")
    if initialize:
        previous(user)
    else:
        old_host_absent(user)
    ensure(user, layout.INSTALL)
    with management_lock(user):
        r.require(not os.path.lexists(user / layout.SWITCH), "PENDING_SWITCH")
        unit = ensure(user, layout.UNIT_DIR) / layout.UNIT
        root = user / layout.ROOT
        if os.path.lexists(unit):
            system.managed_unit(unit)
            state = system.managed_state(unit)
            r.require(system.stopped(state) and state["UnitFileState"] == "disabled", "ACTIVE")
        else:
            r.require(system.properties()["LoadState"] == "not-found", "FOREIGN_UNIT")
        if initialize:
            r.require(not any(os.path.lexists(path) for path in (root, user / layout.IDENTITY, unit)), "EXISTING_HOME")
        else:
            expected_home(user)
        token, program = stage_slot(user, arch, pin, raw, binary)
        if initialize:
            fresh = program.parent / "initial"
            home = initialize_home(user, program, fresh)
            fresh.rename(root)
            layout.sync_dir(program.parent)
            layout.exclusive(user / layout.IDENTITY, layout.identity_file(home))
            layout.sync_dir(user / layout.INSTALL)
        expected = expected_home(user)
        publish_unit(unit, token)
        return {"installed": True, "home": expected, "arch": arch, "manifest": pin, "active": False}


def manage(user, action):
    with management_lock(user):
        if action not in ("stop", "disable", "status", "check", "revoke-phone"):
            r.require(not os.path.lexists(user / layout.SWITCH), "PENDING_SWITCH")
        if action == "revoke-phone":
            return revoke_phone(user)
        return manage_locked(user, action)


def revoke_phone(user):
    import family
    family.clear(user)
    clear_web(user)
    record = user / layout.PHONE
    if os.path.lexists(record):
        private_file(record, r.MAX_MANIFEST, 0o600)
        record.unlink()
        layout.sync_dir(record.parent)
    return {"revoked": True}


def clear_web(user):
    access = user / layout.ROOT / "web-access.json"
    if os.path.lexists(access):
        layout.private_dir(access.parent)
        private_file(access, 1 << 20, 0o600)
        access.unlink()
        layout.sync_dir(access.parent)


def manage_locked(user, action):
    unit = user / layout.UNIT_DIR / layout.UNIT
    token = system.managed_unit(unit)
    state = system.managed_state(unit)
    # Stopping and disabling are still available if a runtime dependency,
    # a data file or the staged executable has been damaged.
    if action == "stop":
        return system.stop(unit)
    if action == "disable":
        system.control("disable")
        r.require(system.managed_state(unit)["UnitFileState"] == "disabled", "BOOT")
        return {"enabled": False}
    program = verified_slot(user, token)
    if action == "uninstall":
        import family
        r.require(not any(family.relay_lines(user)), "RELAY_IN_USE")
        r.require(system.stopped(state) and state["UnitFileState"] == "disabled", "ACTIVE")
        r.require(set(program.parent.iterdir()) == {program, program.parent / r.MANIFEST}, "SLOT")
        revoke_phone(user)
        unit.unlink()
        layout.sync_dir(unit.parent)
        system.control("daemon-reload")
        r.require(system.properties()["LoadState"] == "not-found", "FOREIGN_UNIT")
        program.unlink()
        (program.parent / r.MANIFEST).unlink()
        program.parent.rmdir()
        layout.sync_dir(program.parent.parent)
        return {"installed": False, "data_retained": True}
    root = user / layout.ROOT
    expected = expected_home(user)
    if action == "check":
        check_runtime(program, root)
        return {"runtime": True, "arch": native_arch()}
    if action in ("start", "restart", "enable"):
        old_host_absent(user)
    if action == "restart":
        if state["ActiveState"] == "failed":
            system.control("reset-failed")
        else:
            system.stop(unit)
    if action in ("start", "restart"):
        system.control("start")
    if action == "status" and system.stopped(state):
        status = {"active": False}
    else:
        status = system.confirm_running(unit, program, root, expected)
    if action == "enable":
        r.require(system.linger(), "LINGER")
        system.control("enable")
        r.require(system.managed_state(unit)["UnitFileState"] == "enabled", "BOOT")
        status["enabled"] = True
    if action == "status":
        status.update(enabled=state["UnitFileState"] == "enabled", linger=system.linger())
    return status


# The caller consumes codes and receipts, never these user-facing explanations.
GUIDANCE = {
    "PENDING_SWITCH": "手机安装或升级中断，请从管理 VPS 核对并完成切换。",
    "USER": "请在 Linux 上使用要运行服务的普通账号。",
    "LOCAL_GROUP_WRITE": "当前账号的 ~/.local 允许同组写入。请在管理 VPS 中确认关闭此目录的同组写入权限。",
    "ACCOUNT_PATH": "账号目录或服务上级目录可被其他账号替换。请核对目录所有者、共享写权限和链接。",
    "EXISTING_HOME": "已有数据或服务，已停止首次初始化。重新安装时请去掉 --init。",
    "OLD_WRITER": "发现旧版数据、旧服务或不匹配的进程。请先核对原服务，保留数据，不要重建身份。",
    "FOREIGN_UNIT": "服务文件与本次安装不一致。请先核对用户服务及额外配置，再刷新用户服务管理器。",
    "IDENTITY": "身份与原安装不符。请核对原数据目录和身份记录，不要重新初始化。",
    "CHANGED": "核对期间服务重启了。请用 status 重新核对当前服务，勿重发任务。",
    "MANIFEST_PIN": "清单与指定的摘要不符。请从同一次可信构建核对候选包和清单摘要。",
    "PROC": "服务需要访问本进程的文件描述符。请核对系统的 /proc 挂载。",
    "TZDATA": "请检查系统时区数据库 tzdata，修复后重新检查。",
    "ACTIVE": "请先用 stop 确认停止，再用 disable 关闭开机启动。",
    "STOP_REQUIRED": "请先用 stop 确认宿主正常停止，完成操作后再用 start 启动原家。",
    "LINGER": "服务仍可在登录期间运行。请让管理员单独允许该账号退出后继续运行，再执行 enable。",
    "BUSY": "同一账号另有管理操作，请稍后用 status 核对。",
    "INACTIVE": "服务未就绪。请查看本用户的服务日志，解决原因后执行 restart。",
    "UNCLEAN_EXIT": "未正常退出。请先核对执行记录，排除异常后用 restart 恢复，不要重发任务。",
    "UNCONFIRMED": "未收到完整结果。请先用 status 核对，勿重复初始化或重发任务。",
    "loader": "系统缺少匹配的 GNU 运行环境。请核对系统架构和 glibc。",
    "dependencies": "动态库缺失或版本不匹配。请在此系统核对运行依赖后重新检查。",
    "check-runtime": "请核对系统时区库、libcurl 的 HTTPS 与异步解析支持和 CA 证书。修复后重新检查。",
    "manager": "无法确认用户服务管理器的状态。请以该账号登录并检查 systemd 用户服务。",
    "init": "首次初始化未确认，请保留现场，先核对数据目录和服务状态。",
}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="action", required=True)
    setup = commands.add_parser("install")
    setup.add_argument("source", type=Path)
    setup.add_argument("pin", help="independently trusted manifest SHA-256")
    setup.add_argument("--init", action="store_true", help="explicitly create the first home; never for upgrades")
    local = commands.add_parser("owner", help="local account only; payload on stdin")
    local.add_argument("operation", choices=("request", "discover-models", *OFFLINE))
    for action in ("check", "status", "start", "stop", "restart", "enable", "disable", "uninstall", "revoke-phone"):
        commands.add_parser(action)
    args = parser.parse_args()
    os.umask(0o077)
    try:
        user = user_directory()
        if args.action == "owner":
            if args.operation in OFFLINE:
                # Keep start/install out until the exclusive host invocation
                # exits, including while a local file preview awaits consent.
                with management_lock(user) as lock:
                    os.set_inheritable(lock, True)
                    return owner(user, args.operation)
            return owner(user, args.operation)
        result = (install(user, args.source, args.pin, args.init) if args.action == "install"
                  else manage(user, args.action))
    except (Failure, ValueError, OSError) as exc:
        if isinstance(exc, Failure):
            step, code, detail = exc.step, exc.code, exc.detail
        else:
            step, code = args.action, str(exc) if isinstance(exc, r.Invalid) else "INPUT"
            detail = exc.strerror if isinstance(exc, OSError) else None
        guidance = GUIDANCE.get(code) or GUIDANCE.get(step) or "请检查发行包、当前账号权限与服务日志，再从原入口核对。"
        message = {"error": code, "step": step, "detail": detail, "next": guidance}
        sys.stderr.buffer.write((json.dumps(message, ensure_ascii=False) + "\n").encode("utf-8"))
        return 1
    sys.stdout.buffer.write(r.canonical({"ok": result}))
    return 0


if __name__ == "__main__":
    sys.exit(main())
