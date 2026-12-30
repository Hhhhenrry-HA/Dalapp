"""Real, offline Linux host and user-manager acceptance on disposable GitHub VMs only."""

import argparse
from functools import partial
import json
import os
from pathlib import Path
import secrets
import subprocess
import sys
import tempfile
import time

import hostctl
import layout
import release as r
import user_service as system
import verify_web
from linux_runtime import Failure, invoke, native_arch, private_file, receipt, verified_slot

ASSISTANT = "离线验收"


def frontend_version(program, arch):
    info = json.loads(invoke("version", program, "build-info").stdout)["ok"]
    r.require(info["platform"] == "linux" and info["arch"] == r.TARGETS[arch].cpu
              and info["protocol"] == layout.PROTOCOL and r.SHA256.fullmatch(info["frontend"]), "BUILD_INFO")
    return info["frontend"]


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


def verify_recovery(ctl, user, unit, assistant, memory, project, version, exchange, joint):
    """Run the installed binary against an independent, unregistered copy."""
    program = verified_slot(user, system.managed_unit(unit))
    # The interop fixture is public synthetic content, never a service secret.
    password = "dalapp-public-fixture" if exchange else secrets.token_hex(24)
    home = assistant["home"]
    r.require(ctl("owner", "check-home")["home"] == home, "BACKUP_HOME")
    saved = ctl("owner", "backup", payload=r.canonical({"home": home, "password": password}))
    archive = Path(saved["file"])
    r.require(archive.parent == user / layout.ROOT and saved["receipt"]["source_home"] == home
              and r.digest(private_file(archive, 1 << 20, 0o600)) == saved["receipt"]["archive_sha256"],
              "BACKUP_RECEIPT")
    payload = r.canonical(dict(saved, password=password))
    if joint:
        tool = Path(__file__).resolve().parents[2] / "tools/cutover/recovery_faults.py"
        subprocess.run([sys.executable, "-I", "-B", tool, program], input=payload, timeout=240, check=True)
    with tempfile.TemporaryDirectory(dir=user / layout.INSTALL) as parent:
        restored = Path(parent) / "isolated"
        result = invoke("restore", program, "restore-copy", restored,
                        payload=payload, timeout=60)
        summary = json.loads(result.stdout)["ok"]["summary"]
        new_home = summary["imported_home"]
        r.require(summary["source_home"] == home and new_home != home
                  and summary["imported_assistants"] == [assistant["assistant"]]
                  and receipt(program, "check-home", restored, new_home) == new_home, "RESTORE_IDENTITY")
        readable = json.loads(invoke("export", program, "export", restored, expected=new_home).stdout)["ok"]
        folder = restored / readable["directory"]
        manifest = json.loads(r.read_file(folder / "manifest.json", 1 << 20))
        tables = manifest["records"]["tables"]
        r.require(manifest["source_home"] == new_home and
                  any(row["id"] == memory["id"] and row["body"] == memory["body"]
                      for row in tables["res_items"]), "RESTORE_MEMORY")
        matches = [row for row in tables["res_files"]
                   if row["project"] == project and row["path"] == version["path"]]
        r.require(len(matches) == 1 and matches[0]["sha256"] == r.digest(b"offline")
                  and r.read_file(folder / matches[0]["bytes"]["file"], 1024) == b"offline",
                  "RESTORE_FILE")
        r.require(all(row["access"] == 0 for row in tables["res_grants"]), "RESTORE_AUTHORITY")
    if exchange:
        exchange.mkdir(mode=0o700)
        layout.exclusive(exchange / "sample.dalappbk", private_file(archive, 1 << 20, 0o600))
        layout.exclusive(exchange / "sample.json", r.canonical({
            "commit": os.environ["GITHUB_SHA"], "manifest": os.environ["DALAPP_MANIFEST"],
            "frontend": frontend_version(program, native_arch()), "protocol": layout.PROTOCOL,
            "fixture_key": password, "receipt": saved["receipt"], "assistant": assistant["assistant"],
            "name": ASSISTANT, "file_sha256": matches[0]["sha256"], "memory": memory["id"],
        }))


def refuse_legacy_home(user, ctl, source, pin, unit):
    # Fixed location of the historical user service. Exclusive creation in
    # the disposable account: never read or remove an existing directory.
    original = hostctl.ensure(user, Path(".local/share")) / "dalapp-server"
    original.mkdir(mode=0o700)
    marker = original / "fixture"
    contents = secrets.token_bytes(32)
    layout.exclusive(marker, contents)
    ctl("install", source, pin, "--init", error="OLD_WRITER")
    r.require(not os.path.lexists(user / layout.INSTALL) and not os.path.lexists(unit)
              and private_file(marker, len(contents), 0o600) == contents, "LEGACY_DATA_CHANGED")
    marker.unlink()
    original.rmdir()
    print("legacy-home=refused original=unchanged candidate=absent")


def accept(apk, pin, report, joint):
    user = runner()
    r.verify_assets(apk, pin)
    ctl = partial(run_ctl, apk.parent / "manager" / "hostctl.py")
    source = r.apk_payload(apk)
    unit = user / layout.UNIT_DIR / layout.UNIT
    arch = native_arch()
    evidence = {"arch": arch, "manifest": pin}
    if joint:
        refuse_legacy_home(user, ctl, source, pin, unit)
    try:
        setup = ctl("install", source, pin, "--init")
        home = setup["home"]
        program = verified_slot(user, system.managed_unit(unit))
        evidence["frontend"] = frontend_version(program, arch)
        evidence["runtime"] = ctl("check")["runtime"]
        r.require(setup["arch"] == arch and setup["manifest"] == pin and evidence["runtime"], "RUNTIME")
        started = ctl("start")
        evidence["ready_peer"] = started["home"] == home and started["pid"] > 0
        r.require(evidence["ready_peer"], "IDENTITY")
        ask = partial(request, ctl, home)
        assistant = ask("create", name=ASSISTANT)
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
        ctl("owner", "backup", payload=b"{}", error="STOP_REQUIRED")
        ctl("install", source, pin, error="ACTIVE")
        evidence["refused_live_replacement"] = system.managed_state(unit)["InvocationID"] == before
        r.require(evidence["refused_live_replacement"], "LIVE_WRITER_REPLACED")
        # Use the existing restart while Chrome is closed. Do not consume an
        # additional start in the installed service's recovery rate limit.
        if joint and arch == "amd64":
            from verify_browser import journey
            verify_web.verify(user, assistant, evidence["frontend"], partial(journey, ctl, assistant))
        else:
            verify_web.verify(user, assistant, evidence["frontend"])
            r.require(ctl("restart")["home"] == home, "IDENTITY")
        evidence["web_portal"] = True
        r.require(system.managed_state(unit)["InvocationID"] != before, "NO_RESTART")
        unchanged()
        evidence["restarted_after_crash"] = crash_and_wait(unit, home, ctl)
        r.require(evidence["restarted_after_crash"], "IDENTITY")
        unchanged()
        ctl("disable")
        evidence["graceful_exit"] = ctl("stop")["stopped"] and not ctl("status")["active"]
        r.require(evidence["graceful_exit"], "UNCLEAN_EXIT")
        exchange = report.parent / "exchange" if joint and arch == "amd64" else None
        verify_recovery(ctl, user, unit, assistant, memory, project, version, exchange, joint)
        evidence["isolated_restore"] = True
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
    verify.add_argument("--joint", action="store_true")
    args = parser.parse_args()
    if args.action == "prepare":
        prepare_manager()
    else:
        accept(args.apk, args.pin, args.report, args.joint)


if __name__ == "__main__":
    main()
