"""Disposable GitHub VM: drive the shipped ELF through Android's SSH bootstrap."""

import base64
import json
import os
from pathlib import Path
import platform
import pwd
import secrets
import subprocess
import sys

import layout
import release as r


def bootstrap(manifest, pin):
    source = (layout.BASE.parent / "mobile/src/devices/host-bootstrap.sh").read_text()
    for token, arch in (("AMD", "amd64"), ("ARM", "arm64")):
        target = manifest[arch]
        source = source.replace(f"@{token}_SIZE@", str(target["size"]))
        source = source.replace(f"@{token}_SHA@", target["sha256"])
    return source.replace("@MANIFEST@", pin).replace("@ENTRY@", "phone")


def verify_relay(call, view, keys, prior):
    owner = secrets.token_hex(16)
    blob = b"\0\0\0\x0bssh-ed25519\0\0\0 " + secrets.token_bytes(32)
    public = base64.b64encode(blob).decode("ascii")
    add = dict(op="add", desktop=owner, key=public, port=56789)
    for _ in range(2):
        call("relay", view, data=add)
    line = keys.read_bytes()[len(prior):]
    r.require(line.count(b"\n") == 1 and b'restrict,port-forwarding,permitlisten="127.0.0.1:56789"' in line
              and b'permitopen="127.0.0.1:1",command="/bin/false"' in line, "RELAY_SCOPE")
    for change, code in ((dict(key=public + "\nextra"), "INPUT"), (dict(port=22), "RELAY_PORT"),
                         (dict(desktop=secrets.token_hex(16)), "RELAY_PORT")):
        call("relay", view, data={**add, **change}, error=code)
        r.require(keys.read_bytes() == prior + line, "KEYS_CHANGED")
    call("uninstall", view, error="RELAY_IN_USE")
    call("relay", view, data=dict(op="remove", desktop=owner))
    r.require(keys.read_bytes() == prior, "KEYS_CHANGED")


def exercise(login, payload, pin):
    user = pwd.getpwnam(login)
    uid = user.pw_uid
    home = Path(user.pw_dir)
    options = dict(user=uid, group=user.pw_gid, extra_groups=[], cwd=home,
                   env={"HOME": str(home), "PATH": "/usr/bin:/bin", "XDG_RUNTIME_DIR": f"/run/user/{uid}"})
    cache = home / ".dalapp-ssh-host"
    initial = home if uid else Path("/var/lib/dalapp-host")
    r.require(not any(os.path.lexists(p) for p in (
        initial / layout.INSTALL, initial / layout.UNIT_DIR / layout.UNIT, cache)), "NOT_EMPTY")
    if uid:
        subprocess.run(["loginctl", "enable-linger", login], check=True)
        subprocess.run(["systemctl", "start", f"user@{uid}.service"], check=True)
        home.chmod(0o755)
        local = home / ".local"
        local.mkdir()
        os.chown(local, uid, user.pw_gid)
        local.chmod(0o775)
    else:
        r.require(not os.path.lexists(initial), "SERVICE_ACCOUNT")

    secret = secrets.token_hex(32)
    raw = (payload / r.MANIFEST).read_bytes()
    target = r.kernel_arch(platform.system(), platform.machine())
    data = (payload / r.filename(target)).read_bytes()
    entry = bootstrap(r.read_manifest(raw, pin), pin)

    def call(method, view=None, *, interrupt=False, error=None, **fields):
        seen = {k: view[k] for k in ("home", "slot", "generation", "switch", "protect", "isolated")} if view else {}
        frame = dict(seen, method=method, secret=secret, manifest=pin, **fields)
        upload = not cache.exists()
        packet = (data if upload else b"") + raw + r.canonical(frame)
        result = subprocess.run(["/bin/sh", "-c", entry], input=packet[:8192] if interrupt else packet,
                                stdout=subprocess.PIPE, timeout=300, check=False, **options)
        lines = result.stdout.splitlines()
        if upload:
            r.require(lines.pop(0) == f"upload {target}".encode(), "UPLOAD")
        if interrupt:
            r.require(upload and result.returncode != 0 and not lines and not cache.exists(), "TRUNCATED_UPLOAD")
            return
        r.require(len(lines) == 2 and lines[0] == f"dalapp {pin}".encode(), "NO_MANAGER")
        reply = json.loads(lines[1])
        if error:
            r.require(reply.get("status") == "error" and reply["code"] == error, f"{method}/{error}")
            return
        r.require(reply.get("status") == "ok" and not result.returncode,
                  f"{login}/{method}: {reply.get('code')} {reply.get('step')}")
        return reply["value"]

    preview = call("inspect")
    r.require(preview["protect" if uid else "isolated"] and not preview["home"], "PREVIEW")
    call("install", preview, interrupt=True)
    r.require(not (initial / layout.INSTALL).exists() and
              (not uid or local.stat().st_mode & 0o777 == 0o775), "INTERRUPTED_INSTALL")
    view = call("install", preview)
    reopened = call("inspect")
    r.require(reopened["authorized"] and reopened["active"] and reopened["home"] == view["home"]
              and reopened["enabled"] and cache.is_file(), "REOPEN")
    process = Path("/proc") / str(reopened["pid"])
    owner = process.stat().st_uid
    r.require(owner != 0 and (not uid or owner == uid), "PRIVILEGED_HOST")
    service = Path(pwd.getpwuid(owner).pw_dir)
    r.require(service == initial and (not uid or local.stat().st_mode & 0o777 == 0o755), "ACCOUNT")
    person = call("request", reopened, data=dict(action="create", name="Alice"))
    r.require(person["home"] == reopened["home"], "HOME")
    if uid:
        keys = home / ".ssh/authorized_keys"
        if not keys.parent.exists():
            keys.parent.mkdir()
            os.chown(keys.parent, uid, user.pw_gid)
        keys.parent.chmod(0o700)
        prior = b"# preserved account entry\n"
        layout.exclusive(keys, prior)
        os.chown(keys, uid, user.pw_gid)
        verify_relay(call, reopened, keys, prior)
        key = home / "dalapp-check-key"
        subprocess.run(["ssh-keygen", "-q", "-t", "ecdsa", "-b", "256", "-N", "", "-f", key],
                       check=True, **options)
        member = secrets.token_hex(16)
        public = key.with_suffix(".pub").read_text().split()[1]
        call("family", reopened, data=dict(op="accept", name="Reader", id=member, key=public,
                                           target=person, send=False))
    else:
        call("family", reopened, data=dict(op="accept", id=secrets.token_hex(16)), error="MEMBER_LOGIN_REQUIRED")

    restarted = call("restart", reopened)
    r.require(restarted["active"] and restarted["home"] == reopened["home"]
              and restarted["pid"] != reopened["pid"], "RESTART")
    # Trigger a real failure after staging and stopping, before unit publication.
    # The unprivileged manager must preserve the original slot and pending plan.
    unit_dir = service / layout.UNIT_DIR
    mode = unit_dir.stat().st_mode & 0o777
    unit_dir.chmod(0o500)
    try:
        call("upgrade", restarted, error="UNCONFIRMED")
    finally:
        unit_dir.chmod(mode)
    held = call("inspect")
    r.require(held["pending"] and held["rollback"] and held["slot"] == restarted["slot"], "JOURNAL")
    call("resume", restarted, error="CHANGED")
    recovered = call("rollback" if uid else "resume", held)
    r.require(recovered["active"] and not recovered["pending"] and recovered["slot"] ==
              (held["slot"] if uid else held["switch"]), "RECOVERED")
    upgraded = call("upgrade", recovered)
    r.require(upgraded["slot"] != recovered["slot"] and upgraded["active"] and
              upgraded["generation"] == view["generation"], "UPGRADE")
    call("request", recovered, data=dict(action="contacts", limit=10), error="CHANGED")
    friends = call("request", upgraded, data=dict(action="contacts", limit=10))
    r.require([row["target"] for row in friends] == [person], "CONTACTS")

    if uid:
        listed = call("family", upgraded, data=dict(op="list"))
        r.require(len(listed) == 1 and listed[0]["id"] == member and
                  listed[0]["target"] == person and listed[0]["access"] == "read", "MEMBER")
        program = Path(layout.SLOTS) / upgraded["slot"] / r.PROGRAM
        line = f'restrict,command="{program} member {member}" ecdsa-sha2-nistp256 {public} dalapp-{member}\n'
        r.require(keys.read_bytes() == prior + line.encode(), "MEMBER_COMMAND")

        def guest(action, **fields):
            frame = dict(home=view["home"], action=action, **fields)
            return json.loads(subprocess.run([program, "member", member], input=r.canonical(frame),
                                             capture_output=True, timeout=120, check=True, **options).stdout)
        r.require(guest("send", request=secrets.token_hex(16), target=person, text="scope check",
                        selection=1, policy=1, history=1)["code"] == "AUTH", "MEMBER_SCOPE")
        r.require(guest("contacts")["code"] == "INPUT" and
                  guest("peer_dialog", owner_notes=True)["code"] == "INPUT", "MEMBER_FRAME")
    call("revoke", upgraded)
    r.require(not cache.exists(), "REVOKED_CACHE")
    denied = call("inspect")
    r.require(not denied["linked"] and not denied["authorized"], "REVOCATION")
    call("request", denied, data=dict(action="contacts", limit=10), error="AUTH")
    if uid:
        r.require(keys.read_bytes() == prior and guest("peer_dialog")["code"] == "MEMBER_REVOKED", "MEMBER_REVOKE")
    restored = call("authorize", denied, replace=False)
    call("uninstall", restored)
    r.require(not (unit_dir / layout.UNIT).exists() and (service / layout.ROOT).is_dir(), "DATA_RETAINED")
    print(f"{login}: interrupted upload and upgrade, assistant retention, access and revocation verified", flush=True)


if __name__ == "__main__":
    r.require(os.getuid() == 0 and os.environ.get("RUNNER_ENVIRONMENT") == "github-hosted", "DISPOSABLE_VM_ONLY")
    package = Path(sys.argv[1])
    r.verify_assets(package, sys.argv[2])
    subprocess.run(["useradd", "-m", "-U", "-d", "/var/lib/dalapp-proof", "dalapp-proof"], check=True)
    for account in ("root", "dalapp-proof"):
        exercise(account, r.apk_payload(package), sys.argv[2])
