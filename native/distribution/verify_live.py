"""Real, offline Linux host and user-manager acceptance on disposable GitHub VMs only."""

import argparse
from functools import partial
import json
import os
from pathlib import Path
import sys
import time

import hostctl
import layout
import release as r
import user_service as system
from linux_runtime import Failure, invoke, native_arch


def runner():
    r.require(os.environ.get("GITHUB_ACTIONS") == "true"
              and os.environ.get("RUNNER_ENVIRONMENT") == "github-hosted", "DISPOSABLE_VM_ONLY")
    user = hostctl.user_directory()
    r.require(not os.path.lexists(user / layout.INSTALL) and
              not os.path.lexists(user / layout.UNIT_DIR / layout.UNIT), "NOT_EMPTY")
    return user


def prepare_manager():
    # A hosted runner may have no login session yet. Check the account's
    # existing linger marker before asking logind to create a session.
    runner()
    import pwd
    name = pwd.getpwuid(os.geteuid()).pw_name
    r.require(name.isascii() and name.isalnum(), "RUNNER_ACCOUNT")
    marker = Path("/var/lib/systemd/linger") / name
    try:
        marker.lstat()
    except FileNotFoundError:
        # Write before changing it: the always() step can restore the account
        # even if setup fails or acceptance is cancelled.
        with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as output:
            output.write("restore_linger=true\n")
        invoke("linger", "/usr/bin/sudo", "-n", system.LOGINCTL, "enable-linger", str(os.geteuid()))
    deadline = time.monotonic() + 30
    pause = 0.2
    while True:
        try:
            if system.linger() and system.properties()["LoadState"] == "not-found":
                return
        except Failure:
            if time.monotonic() >= deadline:
                raise
        r.require(time.monotonic() < deadline, "USER_MANAGER")
        time.sleep(pause)
        pause = min(pause * 2, 2)


def run_ctl(program, *args, error=None, payload=None):
    result = invoke("hostctl", sys.executable, "-E", "-s", "-B", program, *args,
                    timeout=300, allowed=(0, 1), payload=payload)
    if error is not None:
        r.require(result.returncode == 1 and json.loads(result.stderr)["error"] == error, "ACCEPTED_UNSAFE_CHANGE")
        return
    if result.returncode:
        sys.stderr.buffer.write(result.stderr)
        raise Failure(args[0], "CONTROL_FAILED")
    return json.loads(result.stdout)["ok"]


def request(ctl, home, action, **fields):
    payload = r.canonical({"protocol": layout.PROTOCOL, "home": home, "intent": dict(fields, action=action)})
    return ctl("owner", "request", payload=payload)


def crash_and_wait(unit, home, ctl):
    previous = system.managed_state(unit)
    r.require(previous["ActiveState"] == "active" and previous["InvocationID"], "NOT_RUNNING")
    invoke("inject-crash", system.MANAGER, "--user", "kill", "--signal=KILL", layout.UNIT)
    deadline = time.monotonic() + 120
    pause = 0.2
    while True:
        state = system.managed_state(unit)
        if state["ActiveState"] == "active" and state["InvocationID"] != previous["InvocationID"]:
            return ctl("status")["home"] == home
        r.require(time.monotonic() < deadline, "NO_RECOVERY")
        time.sleep(pause)
        pause = min(pause * 2, 2)


def accept(apk, pin, report):
    user = runner()
    r.verify_assets(apk, pin)
    ctl = partial(run_ctl, apk.parent / "manager" / "hostctl.py")
    source = r.apk_payload(apk)
    unit = user / layout.UNIT_DIR / layout.UNIT
    arch = native_arch()
    evidence = {"arch": arch, "manifest": pin}
    try:
        setup = ctl("install", source, pin, "--init")
        home = setup["home"]
        evidence["runtime"] = ctl("check")["runtime"]
        r.require(setup["arch"] == arch and setup["manifest"] == pin and evidence["runtime"], "RUNTIME")
        started = ctl("start")
        evidence["ready_peer"] = started["home"] == home and started["pid"] > 0
        r.require(evidence["ready_peer"], "IDENTITY")
        ask = partial(request, ctl, home)
        assistant = ask("create", name="离线验收")
        r.require(assistant["home"] == home, "IDENTITY")
        memory = ask("create_entry", target=assistant, kind="memory", shared=False,
                     name="本次约定", body="交付文件放在工作区。")
        skill = ask("save_skill", source=None, draft={
            "id": "local-check", "name": "复核", "description": "交付前检查记录",
            "body": "逐一核对文件和记录。", "enabled": True,
        })
        project = ask("project_permissions", target=assistant)[0]["item"]["id"]
        choice = ask("prepare_import", target=assistant, project=project, name="note.txt", base=None)
        version = ask("new_upload", choice=choice, bytes=list(b"offline"))

        def unchanged():
            rows = ask("contacts", limit=2)
            r.require([row["target"] for row in rows] == [assistant], "DATA_CHANGED")
            r.require(ask("entry", target=assistant, id=memory["id"]) == memory, "MEMORY_CHANGED")
            r.require(ask("skill", source=skill["source"]) == skill, "SKILL_CHANGED")
            r.require(ask("file_head", project=project, name=version["path"]) == version, "FILE_CHANGED")

        unchanged()
        ctl("enable")
        before = system.managed_state(unit)["InvocationID"]
        status = ctl("status")
        evidence["enabled_with_linger"] = status["enabled"] and status["linger"] and status["active"]
        r.require(evidence["enabled_with_linger"], "BOOT")
        ctl("install", source, pin, error="ACTIVE")
        evidence["refused_live_replacement"] = system.managed_state(unit)["InvocationID"] == before
        r.require(evidence["refused_live_replacement"], "LIVE_WRITER_REPLACED")
        r.require(ctl("restart")["home"] == home, "IDENTITY")
        r.require(system.managed_state(unit)["InvocationID"] != before, "NO_RESTART")
        unchanged()
        evidence["restarted_after_crash"] = crash_and_wait(unit, home, ctl)
        r.require(evidence["restarted_after_crash"], "IDENTITY")
        unchanged()
        ctl("disable")
        evidence["graceful_exit"] = ctl("stop")["stopped"] and not ctl("status")["active"]
        r.require(evidence["graceful_exit"], "UNCLEAN_EXIT")
        ctl("uninstall")
        ctl("install", source, pin, "--init", error="EXISTING_HOME")
        r.require(ctl("install", source, pin)["home"] == home, "IDENTITY")
        r.require(ctl("start")["home"] == home, "IDENTITY")
        unchanged()
        evidence["retained_assistant_after_reinstall"] = True
        r.require(ctl("stop")["stopped"], "UNCLEAN_EXIT")
        ctl("uninstall")
    finally:
        if os.path.lexists(unit):
            # Only an exact managed unit for this invocation may be stopped.
            r.require(system.managed_unit(unit).startswith(pin + "-"), "FOREIGN_UNIT")
            system.managed_state(unit)
            system.control("disable")
            system.control("stop")
    layout.exclusive(report, r.canonical(evidence))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="action", required=True)
    commands.add_parser("prepare")
    verify = commands.add_parser("accept")
    verify.add_argument("apk", type=Path)
    verify.add_argument("pin")
    verify.add_argument("report", type=Path)
    args = parser.parse_args()
    if args.action == "prepare":
        prepare_manager()
    else:
        accept(args.apk, args.pin, args.report)


if __name__ == "__main__":
    main()
