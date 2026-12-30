"""A member key admits one restricted, single-request SSH channel only."""
import base64
import json
import os
from pathlib import Path
import re
import stat
import sys

if __name__ == "__main__":
    sys.path.insert(0, str(Path(__file__).resolve().parent))

import layout
import release as r
from linux_runtime import Failure, private_file

DIRECTORY = layout.INSTALL / "family"
REGISTRY = layout.INSTALL / "members.json"
KEYS = Path(".ssh/authorized_keys")
LIMIT = 1 << 20
ALGORITHM = "ecdsa-sha2-nistp256"


def registry(user):
    if not os.path.lexists(user / REGISTRY):
        return {}
    return json.loads(private_file(user / REGISTRY, LIMIT, 0o600))


def save(user, entries):
    raw = r.canonical(entries)
    r.require(len(raw) <= LIMIT, "MEMBER_LIMIT")
    layout.atomic_file(user / layout.INSTALL, REGISTRY.name, raw)


def login(key, token):
    # No path, name, host, option or shell fragment comes from a guest.
    r.require(layout.HOME_ID.fullmatch(token), "MEMBER")
    command = f"/usr/bin/python3 -I -B {DIRECTORY}/family.py {token}"
    return f'restrict,command="{command}" {ALGORITHM} {key} dalapp-{token}\n'.encode("ascii")


def keys(user):
    folder = user / KEYS.parent
    if not os.path.lexists(folder):
        return b""
    layout.private_dir(folder)
    path = user / KEYS
    if not os.path.lexists(path):
        return b""
    info = path.lstat()
    r.require(info.st_uid == os.geteuid() and stat.S_IMODE(info.st_mode) in (0o600, 0o644), "MEMBER_KEYS")
    return r.read_file(path, LIMIT, allow_empty=True)


def replace(user, previous, updated):
    if previous == updated:
        return
    folder = user / KEYS.parent
    folder.mkdir(mode=0o700, exist_ok=True)
    layout.private_dir(folder)
    r.require(len(updated) <= LIMIT and keys(user) == previous, "MEMBER_KEYS")
    layout.atomic_file(folder, KEYS.name, updated)


def revoke(user, entries, tokens):
    # Deny first, including established SSH connections that have not
    # dispatched yet. Keep the exact line until cleanup is acknowledged.
    for token in tokens:
        entries[token]["enabled"] = False
    save(user, entries)
    previous = keys(user)
    lines = {login(entries[token]["key"], token) for token in tokens}
    replace(user, previous, b"".join(line for line in previous.splitlines(True) if line not in lines))
    for token in tokens:
        entries[token] = {"hash": entries[token]["hash"], "enabled": False}
    save(user, entries)


def clear(user):
    entries = registry(user)
    tokens = [token for token, member in entries.items() if "key" in member]
    if tokens:
        revoke(user, entries, tokens)


def manage(user, view, data):
    entries = registry(user)
    op = data["op"]
    if op == "list":
        return [dict(id=k, name=v["name"], target=v["target"], send=v["send"],
                     active=v["enabled"] and v["generation"] == view["generation"] and
                     login(v["key"], k) in keys(user).splitlines(True))
                for k, v in entries.items() if "key" in v]
    token = data["id"]
    r.require(layout.HOME_ID.fullmatch(token), "MEMBER")
    if op == "remove":
        r.require(token in entries and "key" in entries[token], "CHANGED")
        revoke(user, entries, [token])
        return None
    r.require(op == "accept" and token not in entries, "MEMBER")
    key = data["key"]
    blob = base64.b64decode(key, validate=True)
    r.require(len(blob) == 104 and blob.startswith(b"\0\0\0\x13ecdsa-sha2-nistp256\0\0\0\x08nistp256\0\0\0\x41\x04")
              and base64.b64encode(blob).decode() == key, "MEMBER")
    digest = r.digest(blob)
    r.require(not any(v["hash"] == digest for v in entries.values()), "MEMBER")
    import phone
    target = data["target"]
    r.require(target["home"] == view["home"], "CHANGED")
    phone.run_host(user, view, "request", {"action": "profile", "target": target})
    name = data["name"]
    r.require(isinstance(name, str) and 0 < len(name) <= 80 and type(data["send"]) is bool, "MEMBER")
    previous = keys(user)
    r.require(key.encode() not in previous, "MEMBER_KEYS")
    directory = user / DIRECTORY
    directory.mkdir(mode=0o700, exist_ok=True)
    layout.private_dir(directory)
    for file in ("layout.py", "release.py", "linux_runtime.py", "user_service.py", "hostctl.py",
                 "dalapp-host.service.in", "phone_switch.py", "phone.py", "family.py"):
        layout.atomic_file(directory, file, r.read_file(layout.BASE / file, LIMIT))
    entries[token] = dict(key=key, hash=digest, enabled=False, name=name, target=target,
                          send=data["send"], generation=view["generation"])
    save(user, entries)
    separator = b"\n" if previous and not previous.endswith(b"\n") else b""
    replace(user, previous, previous + separator + login(key, token))
    entries[token]["enabled"] = True
    save(user, entries)


def access(user, token, req):
    import phone
    member = registry(user).get(token)
    r.require(member and member["enabled"], "MEMBER_REVOKED")
    target = member["target"]
    view = phone.inspect(user, None, False)
    r.require(view["generation"] == member["generation"] and view["home"] == target["home"]
              and req["home"] == view["home"], "MEMBER_REVOKED")
    r.require(view["slot"] and not view["pending"], "INACTIVE")
    action = req["action"]
    intent = {"target": target, "action": action}
    if action == "peer_dialog":
        intent.update(after=req.get("after"))
    else:
        r.require(member["send"] and action in ("send", "lookup"), "AUTH")
        r.require(layout.HOME_ID.fullmatch(req["request"]), "INPUT")
        intent.update(request=f"member:{token}:{req['request']}")
        if action == "send":
            intent.update(text=req["text"], selection=req["selection"], policy=req["policy"],
                          history=req["history"], base=None, compaction=None)
    value = phone.run_host(user, dict(view, failed=False, active=True), "request", intent)
    if action == "peer_dialog":
        value.update(send=member["send"], target=target)
    # Do not return internal run records to the member.
    return value if action == "peer_dialog" else True


def serve():
    import hostctl
    import signal
    try:
        signal.alarm(120)
        user = hostctl.user_directory()
        line = sys.stdin.buffer.readline(LIMIT + 1)
        r.require(line.endswith(b"\n"), "INPUT")
        req = json.loads(line)
        with hostctl.management_lock(user):
            result = access(user, sys.argv[1], req)
        reply = {"status": "ok", "value": result}
    except Failure as exc:
        reply = {"status": "error", "code": exc.code}
    except (ValueError, OSError, TypeError, KeyError) as exc:
        reply = {"status": "error", "code": str(exc) if isinstance(exc, r.Invalid) else "MEMBER"}
    sys.stdout.buffer.write(json.dumps(reply, ensure_ascii=False, separators=(",", ":")).encode() + b"\n")
    sys.stdout.buffer.flush()


if __name__ == "__main__":
    serve()
