"""Inspect systemd on disposable CI accounts independently of the Rust host."""

import os

import layout
import release as r
from linux_runtime import invoke, private_file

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
