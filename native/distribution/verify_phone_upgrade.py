"""Disposable GitHub VM only: use the phone's actual stdin protocol and release ELF."""
import json
import os
from pathlib import Path
import platform
import pwd
import secrets
import sqlite3
import subprocess
import sys
import uuid

import hostctl
import layout
import release as r


def exercise(login, apk, pin, source, entry):
    subprocess.run(["loginctl", "enable-linger", login], check=True)
    user = pwd.getpwnam(login)
    uid = user.pw_uid
    home = Path(user.pw_dir)
    subprocess.run(["systemctl", "start", f"user@{uid}.service"], check=True)
    options = dict(user=uid, group=user.pw_gid, extra_groups=[], cwd=home,
                   env={"HOME": str(home), "PATH": "/usr/bin:/bin", "XDG_RUNTIME_DIR": f"/run/user/{uid}"})
    old = home / ".local/share/dalapp-server"
    unit = home / layout.UNIT_DIR / hostctl.LEGACY
    r.require(not any(os.path.lexists(p) for p in (old, unit, home / layout.INSTALL)), "NOT_EMPTY")
    # Create the owned fixture as the SSH login, never edit an existing installation.
    pid = os.fork()
    if pid == 0:
        try:
            os.setgroups([])
            os.setgid(user.pw_gid)
            os.setuid(uid)
            os.umask(0o077)
            hostctl.ensure(home, layout.UNIT_DIR)
            old.mkdir(parents=True)
            if uid:
                # Reproduce the observed tree, not useradd's image-specific
                # defaults. Only .local is group writable on the old machine.
                for path in reversed(home.parents):
                    meta = path.stat()
                    print(path, meta.st_uid, oct(meta.st_mode & 0o7777), flush=True)
                    r.require(meta.st_uid == 0 and not meta.st_mode & 0o022, "FIXTURE_PARENT")
                for path, mode in ((".", 0o755), (".local", 0o775), (".local/share", 0o700),
                                   (".config", 0o700), (".config/systemd", 0o700),
                                   (".config/systemd/user", 0o700)):
                    folder = home / path
                    r.unsymlinked_dir(folder)
                    folder.chmod(mode)
                    info = folder.stat()
                    r.require(info.st_uid == uid and info.st_gid == user.pw_gid, "FIXTURE_OWNER")
                    print(path, oct(info.st_mode & 0o7777), os.listxattr(folder), flush=True)
                check = {}
                r.require(hostctl.user_directory(preview=check) == home and check.get("protect"), "PREVIEW")
            data = old / "data"
            data.mkdir()
            (data / "server.lock").touch()
            with sqlite3.connect(data / "server.sqlite") as db:
                db.executescript("""
                    PRAGMA application_id=0x44414c50; PRAGMA user_version=13;
                    CREATE TABLE device(singleton,id,user);
                    INSERT INTO device VALUES(1,'original','owner');
                    CREATE TABLE assistants(id,profile);
                    CREATE TABLE sharing(id,kind,payload);
                    CREATE TABLE tasks(owner,id,spec);
                    CREATE TABLE messages(id,owner,journal,seq,body);""")
                friend = str(uuid.uuid4())
                db.execute("INSERT INTO assistants VALUES(?,?)", (friend, json.dumps(dict(id=friend, name="Alice"))))
                for seq, role in enumerate(["USER", "ASSISTANT"], 1):
                    item = dict(id=str(seq), createdAt=seq, role=role, content="hello")
                    db.execute("INSERT INTO messages VALUES(?,?,'',?,?)", (item["id"], friend, seq, json.dumps(item)))
            db.close()
            layout.exclusive(unit, hostctl.LEGACY_UNIT)
            layout.exclusive(old / "owner", b"dalapp-managed-install-v1\n")
            program = old / "current/bin/dalapp-server"
            program.parent.mkdir(parents=True)
            program.write_text("#!/bin/sh\nexec /usr/bin/sleep infinity\n")
            program.chmod(0o700)
        except BaseException:
            import traceback
            traceback.print_exc()
            os._exit(1)
        os._exit(0)
    r.require(os.waitpid(pid, 0)[1] == 0, "CREATE_FIXTURE")
    subprocess.run(["systemctl", "--user", "enable", "--now", hostctl.LEGACY], check=True, **options)
    secret = secrets.token_hex(32)

    def call(method, view=None, *, interrupt=False, **extra):
        body = dict(view or {}, method=method, secret=secret, manifest=pin, **extra)
        packet = source + b"\n" + r.canonical(body)
        if method == "install":
            packet += (apk / r.MANIFEST).read_bytes()
            if not interrupt:
                arch = r.kernel_arch(platform.system(), platform.machine())
                packet += (apk / r.filename(arch)).read_bytes() + b"commit\n"
        result = subprocess.run(["/usr/bin/python3", "-I", "-u", "-c", entry],
                                input=packet, stdout=subprocess.PIPE, timeout=150, check=True, **options)
        lines = result.stdout.splitlines()
        r.require(len(lines) >= 2 and lines[0].decode() == r.digest(source), "NO_MANAGER")
        reply = json.loads(lines[-1])
        if interrupt:
            r.require(reply.get("code") == "UPLOAD", "INTERRUPTED")
            return
        r.require(reply.get("status") == "ok", f"{login}/{method}: {reply.get('code')} {reply.get('step')}")
        return reply["value"]

    preview = call("inspect")
    r.require(preview["people"] == ["Alice"] and preview["isolated" if not uid else "protect"], "ROSTER")
    call("install", preview, interrupt=True)
    subprocess.run(["systemctl", "--user", "is-active", hostctl.LEGACY], check=True, **options)
    view = call("install", call("inspect"))
    reopened = call("inspect")
    r.require(reopened["authorized"] and reopened["active"] and reopened["home"] == view["home"], "REOPEN")
    process = Path("/proc") / str(reopened["pid"])
    r.require(process.stat().st_uid != 0, "PRIVILEGED_HOST")
    friends = call("request", reopened, data=dict(action="contacts", limit=10))
    r.require(len(friends) == 1 and friends[0]["target"]["home"] == view["home"], "CONTACTS")
    service = Path(pwd.getpwuid(process.stat().st_uid).pw_dir)
    report = json.loads((service / layout.ROOT / "handover-v37.json").read_bytes())
    r.require(report["questions"] == report["answers"] == 1 and (old / "data/server.sqlite").is_file(), "HISTORY")
    call("stop", reopened)
    print(f"{login}: upload interruption, handover, unprivileged service and contacts verified", flush=True)


if __name__ == "__main__":
    r.require(os.getuid() == 0 and os.environ.get("RUNNER_ENVIRONMENT") == "github-hosted", "DISPOSABLE_VM_ONLY")
    apk = r.apk_payload(Path(sys.argv[1]))
    mobile = layout.BASE.parent / "mobile/src/devices"
    import re
    names = re.findall(r'"([\w.-]+\.(?:py|in))"', (mobile / "vps.rs").read_text())
    source = r.canonical({name: (layout.BASE / name).read_text() for name in names}).rstrip(b"\n")
    entry = (mobile / "vps_entry.py").read_text().replace("@SOURCES@", r.digest(source))
    # Hosted runners manage /home for the runner itself. Keep the unrelated
    # proof account under the same root-owned parent as the isolated service.
    subprocess.run(["useradd", "-m", "-U", "-d", "/var/lib/dalapp-proof", "dalapp-proof"], check=True)
    for login in ("root", "dalapp-proof"):
        exercise(login, apk, sys.argv[2], source, entry)
