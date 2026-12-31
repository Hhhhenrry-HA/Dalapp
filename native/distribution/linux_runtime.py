"""Inspect an independently pinned, installed Linux host before executing it."""

import json
import os
from pathlib import Path
import platform
import stat
import subprocess
import sys

import layout
import release as r


class Failure(Exception):
    def __init__(self, step, code, *, detail=None):
        self.step = step
        self.code = code
        self.detail = detail
        super().__init__(step, code)


def native_arch():
    r.require(sys.platform == "linux" and os.geteuid() != 0 and os.getuid() == os.geteuid(), "USER")
    return r.kernel_arch(platform.system(), platform.machine())


def invoke(step, *args, timeout=15, allowed=(0,), payload=None, expected=None):
    # No inherited loader overrides, provider settings, remote systemd bus or shell.
    env = {"PATH": "/usr/bin:/bin", "LC_ALL": "C", "XDG_RUNTIME_DIR": f"/run/user/{os.geteuid()}"}
    if expected is not None:
        env[layout.EXPECTED_HOME] = expected
    try:
        completed = subprocess.run(args, stdin=subprocess.DEVNULL if payload is None else None,
                                   input=payload, capture_output=True, env=env,
                                   timeout=timeout, check=False)
    except subprocess.TimeoutExpired:
        raise Failure(step, "UNCONFIRMED") from None
    except OSError as exc:
        raise Failure(step, "EXEC", detail=exc.strerror) from None
    if completed.returncode not in allowed:
        raise Failure(step, "COMMAND", detail={"exit": completed.returncode})
    return completed


def receipt(program, action, root, expected=None, *, source=None):
    timeout = 70 if action in ("init", "wait-ready") else 10
    extra = ()
    if action == "upgrade37":
        extra = (source,)
        timeout = 900
    result = invoke(action, program, action, root, *extra, timeout=timeout, allowed=(0, 1), expected=expected)
    try:
        value = json.loads(result.stdout)
    except ValueError:
        raise Failure(action, "UNCONFIRMED") from None
    if isinstance(value, dict) and isinstance(value.get("error"), str):
        raise Failure(action, "HOST", detail=value["error"])
    if result.returncode:
        raise Failure(action, "UNCONFIRMED")
    if action == "check-runtime":
        if value != {"ok": None}:
            raise Failure(action, "UNCONFIRMED")
        return
    if action == "wait-ready":
        ok = value.get("ok") if isinstance(value, dict) else None
        pid = ok.pop("pid", None) if isinstance(ok, dict) else None
        if type(pid) is not int or pid <= 0:
            raise Failure(action, "UNCONFIRMED")
    if not layout.identity(value) or not layout.HOME_ID.fullmatch(value["ok"]["home"]):
        raise Failure(action, "UNCONFIRMED")
    home = value["ok"]["home"]
    return (home, pid) if action == "wait-ready" else home


def private_file(path, limit, mode):
    info = path.lstat()
    r.require(info.st_uid == os.geteuid() and stat.S_IMODE(info.st_mode) == mode, "PRIVATE_FILE")
    return r.read_file(path, limit)


def verified_slot(user, token):
    """The trusted manifest hash travels in the selected, immutable slot name."""
    arch = native_arch()
    match = layout.SLOT.fullmatch(layout.slot_name(token))
    r.require(match[2] == arch, "ARCH_MISMATCH")
    folder = layout.private_dir(layout.private_dir(user / layout.SLOTS) / token)
    raw = private_file(folder / r.MANIFEST, r.MAX_MANIFEST, 0o600)
    target = r.read_manifest(raw, match[1])[arch]
    program = folder / r.PROGRAM
    data = private_file(program, r.MAX_BINARY, 0o500)
    r.require(r.metadata(arch, data) == target, "ARTIFACT_MISMATCH")
    r.require(r.elf_arch(data, runtime=True) == arch, "ARCH_MISMATCH")
    return program


def check_runtime(program, root):
    # The trusted GNU loader catches missing direct/transitive dependencies
    # and incompatible libc symbol versions. TLS is loaded by the host itself.
    loader = r.TARGETS[native_arch()].loader
    invoke("loader", loader, "--verify", program)
    invoke("dependencies", loader, "--list", program)
    r.require(Path("/proc/self/fd").is_dir(), "PROC")
    r.require(Path("/usr/share/zoneinfo/UTC").is_file(), "TZDATA")
    receipt(program, "check-runtime", root)
