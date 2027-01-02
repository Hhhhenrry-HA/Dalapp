"""Same-run MSI installation and cross-platform recovery on an empty, hosted Windows VM."""

import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import time


def require(ok, step):
    if not ok:
        raise RuntimeError(step)


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def host(program, action, *paths, data=None):
    result = subprocess.run([program, action, *paths], capture_output=True, timeout=90,
                            input=json.dumps(data).encode() if data is not None else b"")
    reply = json.loads(result.stdout)
    require(result.returncode == 0 and "ok" in reply, f"{action}: {reply.get('error', 'no receipt')}")
    return reply["ok"]


def running(program, root, identity):
    server = subprocess.Popen([program, "serve", root], stdin=subprocess.DEVNULL,
                              stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    try:
        until = time.monotonic() + 30
        while True:
            require(server.poll() is None and time.monotonic() < until, "resident failed to start")
            check = subprocess.run([program, "identify", root], capture_output=True, timeout=15)
            if not check.returncode:
                require(json.loads(check.stdout)["ok"] == identity, "different running home")
                break
            time.sleep(0.2)
        host(program, "shutdown", root)
        require(server.wait(timeout=35) == 0, "unclean stop")
    finally:
        if server.poll() is None:
            server.kill()
            server.wait(timeout=15)


def image(msi):
    # Read installer tables only; the old program must never start in the new account.
    # This comparison runs under the joint runner's pinned Windows Python 3.12.
    import msilib
    db = msilib.OpenDatabase(str(msi), msilib.MSIDBOPEN_READONLY)

    def query(sql):
        view = db.OpenView(sql)
        try:
            view.Execute(None)
            while record := view.Fetch():
                yield record
        finally:
            view.Close()

    properties = {row.GetString(1): row.GetString(2)
                  for row in query("SELECT `Property`,`Value` FROM `Property`")}
    files = [(row.GetString(1).split("|")[-1].casefold(), row.GetInteger(2))
             for row in query("SELECT `FileName`,`FileSize` FROM `File`")]
    return {"version": properties["ProductVersion"], "series": properties["UpgradeCode"].strip("{}").lower(),
            "file_count": len(files), "payload_bytes": sum(size for _, size in files),
            "jar_count": sum(name.endswith(".jar") for name, _ in files)}, files


def inspect_images(msi, previous):
    require(digest(previous) == os.environ["PREVIOUS_SHA"], "wrong baseline installer")
    prior, old = image(previous)
    current, files = image(msi)
    config = Path(__file__).parent / "shell/tauri.conf.json"
    series = json.loads(config.read_bytes())["bundle"]["windows"]["wix"]["upgradeCode"]
    version = os.environ["DALAPP_VERSION"]
    require(current["version"] == version and prior["series"] == current["series"] == series.lower()
            and os.environ["DALAPP_PREVIOUS"] == "v" + prior["version"]
            and tuple(map(int, version.split("."))) > tuple(map(int, prior["version"].split("."))),
            "installer identity or version mismatch")
    require(not prior["jar_count"] and any(name == "dalapp-host.exe" for name, _ in old),
            "unexpected previous installer")
    require(sorted(name for name, _ in files) == ["dalapp-host.exe", "dalapp.exe", "microsoftedgewebview2setup.exe"],
            "unexpected desktop payload")
    prior.update(bytes=previous.stat().st_size, sha256=os.environ["PREVIOUS_SHA"])
    return {"previous": prior, "candidate": current}, sorted(files)


def installed(msi, install):
    engine = Path(os.environ["SystemRoot"]) / "System32/msiexec.exe"
    subprocess.run([engine, "/i" if install else "/x", msi, "/qn", "/norestart", "DALAPPUPDATE=1"],
                   timeout=240, check=True)


def check_export(program, root, sample, home):
    folder = root / host(program, "export", root)["directory"]
    manifest = json.loads((folder / "manifest.json").read_bytes())
    tables = manifest["records"]["tables"]
    require(manifest["source_home"] == home and any(row["id"] == sample["memory"]
            for row in tables["res_items"]), "missing memory")
    require(all(row["access"] == 0 for row in tables["res_grants"]), "inherited permissions")
    row, = tables["res_files"]
    require(digest(folder / row["bytes"]["file"]) == row["sha256"] == sample["file_sha256"],
            "file changed across platforms")


def accept():
    require(os.name == "nt" and os.environ.get("GITHUB_ACTIONS") == "true"
            and os.environ.get("RUNNER_ENVIRONMENT") == "github-hosted"
            and (os.environ.get("GITHUB_EVENT_NAME") == "workflow_dispatch" or
             os.environ.get("GITHUB_EVENT_NAME") == "push" and os.environ.get("GITHUB_REF") == "refs/heads/main")
            and os.environ.get("DALAPP_VERIFY_TARGET") in ("joint-candidate", "joint-recheck"),
            "disposable VM only")
    temp = Path(os.environ["RUNNER_TEMP"])
    msi, = (temp / "windows").glob("dalapp-v*-windows-x64.msi")
    images, expected = inspect_images(msi, temp / "previous.msi")
    packet = temp / "exchange/sample.dalappbk"
    sample = json.loads(packet.with_name("sample.json").read_bytes())
    receipt = sample["receipt"]
    recheck = os.environ["DALAPP_VERIFY_TARGET"] == "joint-recheck"
    if recheck:
        phone = json.loads(os.environ["DALAPP_ORIGINAL_RECEIPT"])
        require(phone["windows_reinstall"] and phone["independent_homes"]
                and phone["msi"]["sha256"] == digest(msi), "missing or different original installation")
    else:
        phone = json.loads(os.environ["DALAPP_MOBILE_REPORT"])
    require(sample["commit"] == os.environ["DALAPP_FIXTURE_SHA"]
            and sample["manifest"] == os.environ["DALAPP_LINUX_MANIFEST"]
            and sample["frontend"] == phone["frontend"]
            and receipt["archive_sha256"] == digest(packet) == phone["archive_sha256"],
            "mixed candidate inputs")

    account = Path(os.environ["LOCALAPPDATA"])
    program = account / "Programs/Dalapp Desktop/dalapp-host.exe"
    root = account / "Dalapp/Native/resident"
    require(not os.path.lexists(program.parent) and not os.path.lexists(root.parent.parent), "nonempty account")
    previous = temp / "previous.msi"
    root.parent.mkdir(parents=True)
    installed(previous, True)
    active = previous
    try:
        # Restore using the last published host; upgrading must preserve the same data.
        password = sample["fixture_key"]
        restore = {"file": str(packet), "password": password, "receipt": receipt}
        result = host(program, "restore-copy", root, data=restore)["summary"]
        home = result["imported_home"]
        prior_home = host(program, "check-home", root)["home"]
        require(prior_home == home, "prior install failed to open its data")
        installed(msi, True)
        active = msi
        require(host(program, "check-home", root)["home"] == home, "upgrade replaced the home")
        actual = sorted((p.relative_to(program.parent).as_posix().casefold(), p.stat().st_size)
                        for p in program.parent.rglob("*") if p.is_file())
        require(expected == actual, "installed files differ from the package")
        info = host(program, "build-info")
        require(info == {"platform": "windows", "arch": "x86_64", "protocol": sample["protocol"],
                         "frontend": sample["frontend"]}, "different desktop frontend or protocol")
        require(host(program, "inspect-backup", packet, data={"password": password}) == receipt,
                "incorrect source or archive")
        tool = Path(__file__).resolve().parents[2] / "tools/cutover/recovery_faults.py"
        subprocess.run([sys.executable, "-I", "-B", tool, program],
                       input=json.dumps(restore).encode(), timeout=240, check=True)
        copy = host(program, "restore-copy", temp / "current-copy", data=restore)["summary"]
        require(copy["imported_home"] != home and copy["imported_assistants"] == [sample["assistant"]],
                "copy reused an identity or lost its assistant")
        if not recheck:
            require(len({receipt["source_home"], home, phone["home"]}) == 3, "phone recovery identity reused")
        require(home != receipt["source_home"]
                and result["imported_assistants"] == [sample["assistant"]]
                and result["imported_files"] == receipt["file_count"], "incorrect restoration")
        identity = {"home": home, "protocol": sample["protocol"]}
        running(program, root, identity)
    finally:
        installed(active, False)
    require(not program.exists() and root.is_dir(), "uninstall lost data or left the executable")
    installed(msi, True)
    try:
        require(host(program, "check-home", root) == identity, "home changed after reinstall")
        check_export(program, root, sample, home)
        subprocess.run(["pwsh", "-NoProfile", "-NonInteractive", "-File",
                        Path(__file__).with_name("verify_window.ps1"), "-ExpectedHome", home],
                       timeout=300, check=True)
        require(host(program, "check-home", root) == identity, "desktop did not release the restored home")
        check_export(program, root, sample, home)
    finally:
        installed(msi, False)

    report = {"commit": phone["commit"] if recheck else os.environ["GITHUB_SHA"],
              "fixture_sha": sample["commit"], "linux_manifest": sample["manifest"],
              "previous": os.environ["DALAPP_PREVIOUS"], "windows_upgrade": True,
              "frontend": info["frontend"], "protocol": info["protocol"], "images": images,
              "archive_sha256": digest(packet), "inspection": os.environ["GITHUB_SHA"],
              "windows_reinstall": True, "desktop_hide_and_reopen": True, "apk": phone["apk"],
              "msi": {"bytes": msi.stat().st_size, "sha256": digest(msi)}}
    report.update(independent_homes=True, version=os.environ["DALAPP_VERSION"])
    output = json.dumps(report, indent=2)
    (temp / "joint.json").write_text(output, encoding="utf-8")
    with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as stream:
        stream.write("## Isolated recovery · same-run artifacts\n\n```json\n" + output + "\n```\n")


if __name__ == "__main__":
    accept()
