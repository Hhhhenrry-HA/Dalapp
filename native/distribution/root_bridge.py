"""SSH owner bootstrap. Only the old service and the account belong to root.

The worker permanently drops privileges before processing any installation
bytes or assistant request. Retire the snapshot exchange after 37 handover.
"""
import fcntl
import os
from pathlib import Path
import platform
import pwd
import shutil
import signal
import socket
import stat
import tempfile

import hostctl
import layout
import phone
import release as r
from linux_runtime import Failure, invoke, receipt

ACCOUNT = "dalapp-host"
HOME_DIR = Path("/var/lib/dalapp-host")
LABEL = "Dalapp private service"
SHELL = "/usr/sbin/nologin"
OWNER = Path("/root")


def account(create):
    try:
        user = pwd.getpwnam(ACCOUNT)
    except KeyError:
        if not create:
            return None
        r.require(not os.path.lexists(HOME_DIR), "SERVICE_ACCOUNT")
        invoke("account", "/usr/sbin/useradd", "--system", "--user-group", "--create-home",
               "--home-dir", HOME_DIR, "--comment", LABEL, "--shell", SHELL, ACCOUNT)
        user = pwd.getpwnam(ACCOUNT)
    r.require(user.pw_uid > 0 and user.pw_gid > 0 and user.pw_dir == str(HOME_DIR)
              and user.pw_shell == SHELL and user.pw_gecos == LABEL
              and pwd.getpwuid(user.pw_uid).pw_name == ACCOUNT, "SERVICE_ACCOUNT")
    info = HOME_DIR.lstat()
    r.require(stat.S_ISDIR(info.st_mode) and info.st_uid == user.pw_uid
              and info.st_gid == user.pw_gid, "SERVICE_ACCOUNT")
    if create:
        os.chmod(HOME_DIR, 0o700)
        invoke("linger", "/usr/bin/loginctl", "enable-linger", ACCOUNT)
        invoke("session", "/usr/bin/systemctl", "start", f"user@{user.pw_uid}.service", timeout=45)
    return user


def duplicate(source, dest, user, *, top=True):
    # The parent of dest remains private to root until copying finishes.
    dest.mkdir(mode=0o700)
    for entry in source.iterdir():
        info = entry.lstat()
        target = dest / entry.name
        if top and entry.name == "api.sock" and stat.S_ISSOCK(info.st_mode):
            continue
        if stat.S_ISDIR(info.st_mode):
            duplicate(entry, target, user, top=False)
        else:
            r.require(r.regular(info), "OLD_WRITER")
            shutil.copyfile(entry, target)
            os.chown(target, user.pw_uid, user.pw_gid)
    os.chown(dest, user.pw_uid, user.pw_gid)


class Bridge:
    def __init__(self, directory, channel):
        self.directory = directory
        self.channel = channel

    def preview(self, view):
        r.require(not view.get("legacy"), "OLD_IDENTITY")
        return dict(view, **self.directory, isolated=True)

    def transfer(self, program, destination):
        self.channel.sendall(b"copy")
        path = self.channel.recv(512)
        r.require(path.startswith(b"/var/tmp/dalapp-"), "OLD_WRITER")
        return receipt(program, "upgrade37", destination, source=Path(os.fsdecode(path)))

    def staged(self):
        self.channel.sendall(b"staged")


def handover(channel, user, identity):
    # No path, command, uid or unit can be supplied by the child.
    if channel.recv(8) != b"copy":
        return
    with hostctl.paused_legacy(OWNER, identity) as source:
        with open(source / "server.lock", "r+b", opener=lambda p, flags: os.open(p, flags | os.O_NOFOLLOW)) as lock:
            fcntl.lockf(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            with tempfile.TemporaryDirectory(prefix="dalapp-", dir="/var/tmp") as temp:
                path = Path(temp) / "data"
                duplicate(source, path, user)
                os.chown(temp, 0, user.pw_gid)
                os.chmod(temp, 0o710)
                channel.sendall(os.fsencode(path))
                r.require(channel.recv(8) == b"staged", "OLD_WRITER")


def dispatch(req, raw):
    initial = req["method"] == "install" and not req.get("home")
    directory = {"legacy": ""}
    if (initial or req["method"] == "inspect") and not os.path.lexists(HOME_DIR / layout.IDENTITY):
        if hostctl.previous(OWNER):
            directory = hostctl.legacy_directory(OWNER)
    if initial:
        r.require(req.get("isolated") is True and req.get("legacy") == directory["legacy"], "CHANGED")
        phone.verifier(req["secret"])
    user = account(initial)
    if not user:
        r.require(req["method"] == "inspect", "SERVICE_ACCOUNT")
        return dict(home="", slot=None, pending=False, switch=None, authorized=False,
                    linked=False, generation=None, isolated=True, **directory,
                    arch=r.kernel_arch(platform.system(), platform.machine()))
    # Support files are owned by root, readable but never writable by the worker.
    r.require(layout.BASE.parent == Path("/tmp") and layout.BASE.name.startswith("dalapp-manager-")
              and layout.BASE.lstat().st_uid == 0, "SERVICE_ACCOUNT")
    for path in layout.BASE.iterdir():
        os.chown(path, 0, user.pw_gid)
        os.chmod(path, 0o640)
    os.chown(layout.BASE, 0, user.pw_gid)
    os.chmod(layout.BASE, 0o750)
    signal.signal(signal.SIGHUP, signal.SIG_IGN)
    parent, child = socket.socketpair(type=socket.SOCK_SEQPACKET)
    pid = os.fork()
    if not pid:
        try:
            parent.close()
            os.setgroups([])
            os.setgid(user.pw_gid)
            os.setuid(user.pw_uid)
            os.chdir(HOME_DIR)
            os.environ.clear()
            os.environ.update(HOME=str(HOME_DIR), PATH="/usr/bin:/bin")
            phone.main(raw, Bridge(directory, child))
        finally:
            os._exit(0)
    child.close()
    try:
        with parent:
            if initial and directory["legacy"]:
                handover(parent, user, directory["legacy"])
    finally:
        os.waitpid(pid, 0)
