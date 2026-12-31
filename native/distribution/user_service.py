"""Local systemd user service controls. No root manager or automatic linger changes."""

import os

import layout
import release as r
from linux_runtime import Failure, invoke, private_file, receipt

MANAGER = "/usr/bin/systemctl"
LOGINCTL = "/usr/bin/loginctl"
PROPERTIES = ("LoadState", "FragmentPath", "DropInPaths", "NeedDaemonReload", "UnitFileState",
              "ActiveState", "SubState", "MainPID", "InvocationID", "Result", "ExecMainCode", "ExecMainStatus")


def linger():
    value = invoke("linger", LOGINCTL, "show-user", str(os.geteuid()),
                   "--property=Linger", "--value").stdout.strip()
    r.require(value in (b"yes", b"no"), "LINGER_UNKNOWN")
    return value == b"yes"


def properties(unit=layout.UNIT):
    result = invoke("manager", MANAGER, "--user", "--no-pager", "show", "--all",
                    "--property=" + ",".join(PROPERTIES), unit, allowed=(0, 4))
    info = dict(line.split("=", 1) for line in result.stdout.decode().splitlines() if "=" in line)
    r.require(info.get("LoadState") == "not-found" or
              (result.returncode == 0 and set(PROPERTIES) <= info.keys()), "MANAGER_REPLY")
    return info


def control(action, unit=layout.UNIT):
    args = [] if action == "daemon-reload" else [unit]
    return invoke(action, MANAGER, "--user", "--no-pager", "--no-ask-password", action, *args, timeout=150)


def managed_unit(path):
    body = private_file(path, r.MAX_MANIFEST, 0o600).decode("utf-8")
    match = layout.SLOT.search(body)
    r.require(match and body == layout.render_unit(match[0]), "FOREIGN_UNIT")
    return match[0]


def managed_state(path):
    info = properties()
    r.require(info["LoadState"] == "loaded" and info["FragmentPath"] == str(path)
              and not info["DropInPaths"] and info["NeedDaemonReload"] == "no", "FOREIGN_UNIT")
    return info


def stopped(info):
    return (info["ActiveState"] == "inactive" and info["MainPID"] == "0" and info["Result"] == "success"
            and info["ExecMainCode"] in ("0", "1") and info["ExecMainStatus"] == "0")


def confirm_running(path, program, root, expected):
    info = managed_state(path)
    pid = int(info["MainPID"])
    if info["ActiveState"] != "active" or info["SubState"] != "running" or pid <= 0 or not info["InvocationID"]:
        raise Failure("health", "INACTIVE", detail=info["Result"])
    # The host disables core dumps. The kernel's peer PID from the actual
    # handshake works without ptrace access or reading /proc/<pid>/exe.
    observed, peer = receipt(program, "wait-ready", root)
    r.require(peer == pid, "OLD_WRITER")
    r.require(observed == expected, "IDENTITY")
    current = managed_state(path)
    r.require(current["ActiveState"] == "active" and current["SubState"] == "running" and current["MainPID"] == str(pid) and
              current["InvocationID"] == info["InvocationID"], "CHANGED")
    return {"active": True, "pid": pid, "home": observed}


def stop(path):
    info = managed_state(path)
    if stopped(info):
        return {"active": False, "already_stopped": True}
    # "systemctl stop" on a failed unit can reset its failure without having
    # stopped a live process. Preserve the failure for explicit recovery.
    if info["ActiveState"] in ("inactive", "failed"):
        raise Failure("stop", "UNCLEAN_EXIT", detail=info["Result"])
    control("stop")
    after = managed_state(path)
    # systemd may garbage-collect a stopped unit's transient status fields.
    # ExecStopPost makes an unclean exit fail the unit instead of disappearing.
    if not stopped(after):
        raise Failure("stop", "UNCLEAN_EXIT", detail=after["Result"])
    return {"active": False, "stopped": True}
