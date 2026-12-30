"""Fixed paths, receipts and durable file operations for Linux distribution."""

import os
from pathlib import Path
import re
import stat
import uuid

from release import MAX_MANIFEST, PROGRAM, TARGETS, read_file, require, unsymlinked_dir

BASE = Path(__file__).absolute().parent
UNIT = f"{PROGRAM}-candidate.service"
UNIT_DIR = Path(".config/systemd/user")
INSTALL = Path(".local/share") / UNIT.removesuffix(".service")
ROOT = INSTALL / "home"
IDENTITY = INSTALL / "identity.env"
SWITCH = INSTALL / "switch.json"
PHONE = INSTALL / "phone.json"
EXPECTED_HOME = "DALAPP_EXPECTED_HOME"
HOME_ID = re.compile(r"[a-f0-9]{32}")
SLOTS = INSTALL / "slots"
SLOT = re.compile(r"([a-f0-9]{64})-(" + "|".join(TARGETS) + r")-[a-f0-9]{32}")
PROTOCOL = 1


def private_dir(path):
    path = unsymlinked_dir(path)
    info = path.lstat()
    if os.name == "posix":
        require(info.st_uid == os.geteuid() and stat.S_IMODE(info.st_mode) == 0o700, "PRIVATE_DIR")
    return path


def exclusive(path, data):
    flags = os.O_WRONLY | os.O_CREAT | os.O_EXCL | getattr(os, "O_BINARY", 0)
    with os.fdopen(os.open(path, flags, 0o600), "wb") as stream:
        stream.write(data)
        stream.flush()
        os.fsync(stream.fileno())


def sync_dir(path):
    if os.name == "posix":
        fd = os.open(path, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
        try:
            os.fsync(fd)
        finally:
            os.close(fd)


def atomic_file(root, name, data):
    part = root / (f".{name}-" + uuid.uuid4().hex)
    exclusive(part, data)
    os.replace(part, root / name)
    sync_dir(root)


def slot_name(value):
    require(isinstance(value, str) and SLOT.fullmatch(value), "SLOT")
    return value


def render_unit(token):
    template = read_file(BASE / "dalapp-host.service.in", MAX_MANIFEST).decode("utf-8")
    program = SLOTS / slot_name(token) / PROGRAM
    return (template.replace("@EXECUTABLE@", "%h/" + program.as_posix()).replace("@EXPECTED@", EXPECTED_HOME)
            .replace("@ROOT@", "%h/" + ROOT.as_posix()).replace("@IDENTITY@", "%h/" + IDENTITY.as_posix()))


def identity_file(home):
    require(HOME_ID.fullmatch(home), "IDENTITY")
    return f"{EXPECTED_HOME}={home}\n".encode("ascii")


def identity(value):
    return (isinstance(value, dict) and set(value) == {"ok"} and isinstance(value["ok"], dict)
            and set(value["ok"]) == {"home", "protocol"}
            and isinstance(value["ok"]["home"], str) and 0 < len(value["ok"]["home"]) <= 128
            and type(value["ok"]["protocol"]) is int and value["ok"]["protocol"] == PROTOCOL)
