"""One SSH owner operation, never a listener. No arbitrary command or path on the wire."""
import hmac
import json
import os
import signal
import sys
import uuid

import hostctl
import family
import layout
import phone_switch as switch
import release as r
import user_service as system
from linux_runtime import Failure, invoke, native_arch, private_file, verified_slot

SETTINGS = ("configure-service", "remove-service", "configure-resource", "remove-resource")


def verifier(secret):
    r.require(isinstance(secret, str) and r.SHA256.fullmatch(secret), "AUTH")
    return r.digest(secret.encode("ascii"))


def authorize(user, home, secret):
    family.clear(user)
    hostctl.clear_web(user)
    data = {"home": home, "verifier": verifier(secret), "generation": uuid.uuid4().hex}
    layout.atomic_file(user / layout.INSTALL, layout.PHONE.name, r.canonical(data))


def inspect(user, secret, probe=True):
    unit = user / layout.UNIT_DIR / layout.UNIT
    plan = switch.pending(user)
    home = ""
    if os.path.lexists(user / layout.IDENTITY):
        home = hostctl.expected_home(user)
    elif plan and plan["initial"]:
        home = plan["home"]
    else:
        r.require(not os.path.lexists(user / layout.ROOT) and not os.path.lexists(unit), "IDENTITY")
    if plan:
        r.require(plan["home"] == home, "IDENTITY")
    token = system.managed_unit(unit) if os.path.lexists(unit) else None
    record = user / layout.PHONE
    linked = os.path.lexists(record)
    authorized = False
    generation = None
    if linked:
        saved = json.loads(private_file(record, r.MAX_MANIFEST, 0o600))
        generation = saved["generation"]
        authorized = bool(secret and saved["home"] == home and hmac.compare_digest(saved["verifier"], verifier(secret)))
    result = {"home": home, "arch": native_arch(), "authorized": authorized, "linked": linked,
              "generation": generation, "slot": token, "pending": plan is not None,
              "switch": plan["next"] if plan else None, "rollback": bool(plan and plan["old"])}
    if not home:
        if hostctl.previous(user):
            result.update(hostctl.legacy_directory(user))
        else:
            result["legacy"] = ""
    if token and authorized and not plan and probe:
        state = system.managed_state(unit)
        result.update(manifest=layout.SLOT.fullmatch(token)[1], active=False,
                      failed=state["ActiveState"] == "failed", enabled=state["UnitFileState"] == "enabled",
                      linger=system.linger())
        if not result["failed"]:
            try:
                result.update(hostctl.manage_locked(user, "status"))
            except (Failure, r.Invalid, OSError) as failure:
                if isinstance(failure, r.Invalid) and str(failure) in ("IDENTITY", "OLD_WRITER"):
                    raise
                result["failed"] = True
    return result


def upload(pin):
    arch = native_arch()
    sys.stdout.buffer.write(r.canonical({"upload": arch}))
    sys.stdout.buffer.flush()
    manifest = sys.stdin.buffer.readline(r.MAX_MANIFEST + 1)
    selected = r.read_manifest(manifest, pin)[arch]
    data = sys.stdin.buffer.read(selected["size"])
    r.require(len(data) == selected["size"] and sys.stdin.buffer.readline(8) == b"commit\n", "UPLOAD")
    return manifest, data


def run_host(user, view, action, data):
    r.require(not view["failed"], "INACTIVE")
    program = verified_slot(user, view["slot"])
    home = view["home"]
    if action == "web-admin":
        r.require(view["active"], "INACTIVE")
        payload = {"home": home, "generation": view["generation"], "edit": data}
        command = action
    elif action == "request":
        r.require(view["active"], "INACTIVE")
        payload = {"home": home, "protocol": layout.PROTOCOL, "intent": data}
        command = "phone-request"
    else:
        r.require(action in SETTINGS and isinstance(data, dict), "INPUT")
        payload = dict(data, home=home)
        command = action
    restart = action in SETTINGS and view["active"]
    if restart:
        system.stop(user / layout.UNIT_DIR / layout.UNIT)
    try:
        frame = json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode()
        result = invoke(command, program, command, user / layout.ROOT, payload=frame,
                        timeout=90, expected=home, allowed=(0, 1))
        try:
            reply = json.loads(result.stdout)
        except ValueError:
            raise Failure(action, "UNCONFIRMED") from None
        if isinstance(reply, dict) and "error" in reply:
            raise Failure(action, reply["error"])
        r.require(result.returncode == 0 and isinstance(reply, dict) and "ok" in reply, "UNCONFIRMED")
        return reply["ok"]
    finally:
        if restart:
            try:
                hostctl.manage_locked(user, "start")
            except (Failure, ValueError, OSError):
                raise Failure(action, "CHECK_EDIT") from None


def logs():
    # Never send free-form journal messages or environment/command fields.
    result = invoke("logs", "/usr/bin/journalctl", "--user", "--no-pager", "--quiet",
                    "-u", layout.UNIT, "-n", "60", "-o", "json",
                    "--output-fields=PRIORITY,JOB_TYPE,JOB_RESULT,UNIT_RESULT,EXIT_STATUS")
    events = []
    for line in result.stdout.splitlines():
        entry = json.loads(line)
        kind = entry.get("JOB_TYPE")
        if kind not in ("start", "stop", "restart"):
            kind = "exit" if "EXIT_STATUS" in entry else "event"
        events.append({"time": int(entry["__REALTIME_TIMESTAMP"]) // 1000, "kind": kind,
                       "error": int(entry.get("PRIORITY", "6")) <= 3
                       or entry.get("JOB_RESULT", "done") != "done"
                       or entry.get("UNIT_RESULT", "success") != "success"
                       or entry.get("EXIT_STATUS", "0") != "0"})
    return events[::-1]


def binding(user, view, data):
    # One outstanding change per management generation. Retain only its
    # operation id and the new resource version, never the submitted secret.
    saved = json.loads(private_file(user / layout.PHONE, r.MAX_MANIFEST, 0o600))
    token = data["id"]
    r.require(layout.HOME_ID.fullmatch(token), "INPUT")
    last = saved.get("binding", {})
    if last.get("id") == token:
        return last
    if "method" not in data:
        return None
    op = data["method"]
    r.require(op in SETTINGS, "INPUT")
    pending = {"id": token}
    saved["binding"] = pending
    layout.atomic_file(user / layout.INSTALL, layout.PHONE.name, r.canonical(saved))
    try:
        result = run_host(user, view, op, data["input"])
    except Failure as exc:
        if exc.code not in ("UNCONFIRMED", "CHECK_EDIT", "COMMAND"):
            pending["error"] = exc.code
            layout.atomic_file(user / layout.INSTALL, layout.PHONE.name, r.canonical(saved))
        raise
    pending["result"] = ({"id": result["id"], "revision": result["revision"]}
                         if op == "configure-resource" else None)
    layout.atomic_file(user / layout.INSTALL, layout.PHONE.name, r.canonical(saved))
    return pending


def execute(user, req, view, payload, transfer=None):
    action, secret = req["method"], req.get("secret")
    home = view["home"]
    if action == "inspect":
        return view
    r.require(req["home"] == home and req["slot"] == view["slot"], "CHANGED")
    r.require(req["generation"] == view["generation"] and req["switch"] == view["switch"], "CHANGED")
    if action == "authorize":
        r.require(home and req["replace"] == view["linked"], "AUTH")
        authorize(user, home, secret)
    elif action == "revoke":
        r.require(view["authorized"], "AUTH")
        return hostctl.revoke_phone(user)
    elif action == "logs":
        r.require(view["authorized"] and view["slot"], "AUTH")
        return logs()
    elif action in ("resume", "rollback"):
        r.require(view["authorized"] and view["pending"], "AUTH")
        switch.finish(user, switch.pending(user), action == "rollback")
    else:
        r.require(not view["pending"], "PENDING_SWITCH")
        if action in ("install", "upgrade"):
            r.require((action == "upgrade") == bool(view["slot"]), "CHANGED")
            r.require(not home or view["authorized"], "AUTH")
            verifier(secret)
            legacy = view.get("legacy", "")
            r.require((req.get("legacy") or "") == legacy, "CHANGED")
            plan = switch.stage(user, view["slot"], home, req["manifest"], *payload,
                                legacy=legacy, transfer=transfer)
            if transfer:
                transfer.staged()
            if not home:
                authorize(user, plan["home"], secret)
            switch.finish(user, plan)
        else:
            r.require(view["authorized"] and view["slot"], "AUTH")
            if action == "family":
                return family.manage(user, view, req["data"])
            if action == "relay":
                return family.relay(user, req["data"])
            if action == "binding":
                return binding(user, view, req["data"])
            if action in SETTINGS or action in ("request","web-admin"):
                return run_host(user, view, action, req["data"])
            if action == "uninstall":
                r.require(not any(family.relay_lines(user)), "RELAY_IN_USE")
                state = system.managed_state(user / layout.UNIT_DIR / layout.UNIT)
                if state["ActiveState"] == "failed" and state["MainPID"] == "0":
                    system.control("reset-failed")
                hostctl.manage_locked(user, "disable")
                hostctl.manage_locked(user, "stop")
                return hostctl.manage_locked(user, action)
            r.require(action in ("start", "stop", "restart", "enable", "disable"), "INPUT")
            hostctl.manage_locked(user, action)
    return inspect(user, secret)


def operation(req, bridge=None):
    action, secret = req["method"], req.get("secret")
    preview = {}
    user = hostctl.user_directory(
        protect_local=action == "protect-local" or (action == "install" and req.get("protect") is True),
        preview=preview if action == "inspect" else None)
    payload = None
    if action in ("install", "upgrade"):
        hostctl.previous(user)
        payload = upload(req["manifest"])
        hostctl.ensure(user, layout.INSTALL)
    signal.signal(signal.SIGHUP, signal.SIG_IGN)
    if action == "protect-local":
        return None
    if preview:
        # Only a read-only preview of the original installation. No new
        # program, grant, directory or lock until the owner confirms.
        r.require(not os.path.lexists(user / layout.INSTALL) and hostctl.previous(user), "LOCAL_GROUP_WRITE")
        return dict(inspect(user, None), **preview)
    if not os.path.lexists(user / layout.INSTALL):
        r.require(action == "inspect", "CHANGED")
        view = inspect(user, None)
        return bridge.preview(view) if bridge else view
    with hostctl.management_lock(user):
        probe = action in ("inspect", "request", "family", "binding", "web-admin") or action in SETTINGS
        view = inspect(user, secret, probe)
        if bridge and not view["home"]:
            view = bridge.preview(view)
        transfer = bridge if bridge and view.get("legacy") else None
        return execute(user, req, view, payload, transfer)


def single(first=None, bridge=None):
    os.umask(0o077)
    try:
        raw = first if first is not None else sys.stdin.buffer.readline((6 << 20) + 1)
        signal.alarm(0)
        r.require(raw.endswith(b"\n"), "INPUT")
        req = json.loads(raw)
        action = req["method"]
        if os.geteuid() == 0:
            import root_bridge
            result = root_bridge.dispatch(req, raw)
            if result is None:
                return False  # the unprivileged child owns the reply
        else:
            result = operation(req, bridge)
        reply = {"status": "ok", "value": result}
    except Failure as exc:
        reply = {"status": "error", "code": exc.code, "step": exc.step}
    except (ValueError, OSError, TypeError, KeyError) as exc:
        reply = {"status": "error", "code": str(exc) if isinstance(exc, r.Invalid) else "UNCONFIRMED"}
    sys.stdout.buffer.write(json.dumps(reply, ensure_ascii=False, separators=(",", ":")).encode() + b"\n")
    sys.stdout.buffer.flush()
    return reply["status"] == "ok" and action == "request" and req.get("more") is True


def main(first=None, bridge=None):
    # Reuse the pinned SSH channel for pages and chunks. No lock or
    # authorization survives an individual operation.
    while single(first, bridge):
        first = None
        signal.alarm(90)
