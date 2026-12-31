"""Paired startup and resume on the two shipped APK payloads, disposable GitHub VM only."""
import hashlib
from functools import cache
import json
import math
import os
from pathlib import Path
import re
from statistics import median
import subprocess
import sys
import time
import xml.etree.ElementTree as xml
import zipfile


def run(*args, timeout=45):
    return subprocess.check_output(args, timeout=timeout, text=True).strip()


def adb(*args, timeout=45):
    return run("adb", "-s", "emulator-5554", *args, timeout=timeout)


def shell(*args):
    return adb("shell", *args)


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def require(condition, stage):
    if not condition:
        raise RuntimeError(stage)


def wait_ready():
    adb("wait-for-device", timeout=180)
    deadline = time.monotonic() + 240
    while shell("getprop", "sys.boot_completed") != "1":
        require(time.monotonic() < deadline, "boot timeout")
        time.sleep(2)
    require(shell("getprop", "ro.product.cpu.abi") == "x86_64", "unexpected guest ABI")
    require(shell("getprop", "ro.kernel.qemu") == "1", "test emulator only")
    disable_radios()
    shell("wm", "dismiss-keyguard")
    shell("input", "keyevent", "KEYCODE_HOME")


def disable_radios():
    shell("cmd", "connectivity", "airplane-mode", "enable")
    shell("svc", "wifi", "disable")
    shell("svc", "data", "disable")


def guest_uplinks():
    # Android selects per-network routing tables; the main table alone can be empty online.
    routes = "\n".join(shell("ip", family, "route", "show", "table", "all") for family in ("-4", "-6"))
    return set(re.findall(r"^default\s+.*?\bdev\s+([\w.-]+)", routes, re.MULTILINE)) - {"lo", "dummy0"}


def isolate_upgrade_guest():
    # Radio settings at boot can be superseded during provisioning. They also
    # do not control the emulator's wired adapter. Only touch the disposable VM.
    require(shell("id", "-u") == "0" and shell("getprop", "ro.kernel.qemu") == "1", "test emulator only")
    uplinks = guest_uplinks()
    print(f"Default interfaces before offline check: {sorted(uplinks)}", flush=True)
    disable_radios()
    for interface in sorted(uplinks):
        if re.fullmatch(r"eth[0-9]+", interface):
            shell("su", "0", "ip", "link", "set", "dev", interface, "down")
    deadline = time.monotonic() + 12
    while remaining := guest_uplinks():
        require(time.monotonic() < deadline, f"Guest still has a default route: {sorted(remaining)}")
        time.sleep(0.5)


def process(package):
    value = shell("pidof", "-s", package)
    require(value.isdigit(), "missing foreground process")
    return value


@cache
def labels():
    # Use the UI's own accessible names for navigation, not a copy contract.
    base = Path("app/src/main/res/values")
    resources = (base / "home.xml", base / "assistant_drawer.xml",
                 Path("native/mobile/product/src/main/res/values/phone_updates.xml"),
                 Path("native/mobile/product/src/main/res/values/archive.xml"),
                 Path("native/mobile/product/src/main/res/values/external_tools.xml"),
                 Path("native/mobile/product/src/main/res/values/upgrade37.xml"))
    return {node.attrib["name"]: node.text for path in resources
            for node in xml.parse(path).findall("string")}


def control(package, label, scroll=False):
    deadline = time.monotonic() + 40
    visible = set()
    diagnostic = {text: name for name, text in labels().items() if name.startswith(("upgrade37_", "apk_"))}
    while time.monotonic() < deadline:
        target = f"/data/local/tmp/dalapp-{time.monotonic_ns()}.xml"
        reply = shell("uiautomator", "dump", target)
        if target not in reply:
            time.sleep(0.5)
            continue
        view = adb("exec-out", "cat", target)
        start, end = view.find("<hierarchy"), view.rfind("</hierarchy>")
        if start == -1 or end < start:
            time.sleep(0.5)
            continue
        tree = xml.fromstring(view[start:end + len("</hierarchy>")])
        area = None
        visible.clear()
        for node in tree.iter("node"):
            visible.add(node.get("package", "") + "/" + node.get("class", "").rsplit(".", 1)[-1])
            if node.get("package") != package or node.get("enabled") != "true":
                continue
            text = node.get("text", "")
            if text in diagnostic:
                visible.add(diagnostic[text])
            if text.startswith(labels()["apk_check_failed"] + " (HTTP "):
                visible.add("apk_check_failed_http")
            x1, y1, x2, y2 = map(int, re.findall(r"-?\d+", node.get("bounds")))
            if scroll and node.get("scrollable") == "true" and y2 > y1:
                area = ((x1 + x2) // 2, y1 + (y2 - y1) * 3 // 4, y1 + (y2 - y1) // 4)
            if (label in (node.get("text"), node.get("content-desc"))
                    or label == ":password" and node.get("password") == "true"
                    or label.startswith(":id/") and node.get("resource-id", "").endswith(label)):
                if x2 > x1 and y2 > y1:
                    return str((x1 + x2) // 2), str((y1 + y2) // 2)
        if area:
            x, start, end = area
            shell("input", "swipe", str(x), str(start), str(x), str(end), "350")
    raise RuntimeError(f"navigation unavailable: {package} / {label}, controls: {sorted(visible)}")


def launch(package, resume=False):
    if resume:
        shell("input", "keyevent", "KEYCODE_HOME")
        time.sleep(1)
    else:
        shell("am", "force-stop", package)
    started = time.monotonic_ns()
    report = shell("am", "start", "-W", "-a", "android.intent.action.MAIN",
                   "-c", "android.intent.category.LAUNCHER", "-n", package + "/com.henry.dalapp.MainActivity")
    elapsed = time.monotonic_ns() - started
    state = dict(re.findall(r"^(\w+):\s*(\S+)", report, re.MULTILINE))
    require(state.get("Status") == "ok" and package in report, "activity launch failed")
    require(state.get("LaunchState") == ("HOT" if resume else "COLD"),
            f"unexpected launch: {state.get('LaunchState')}")
    return {"launch_state": state.get("LaunchState"), "shell_elapsed_ns": elapsed,
            "wait_ms": int(state["WaitTime"]),
            "total_ms": int(state["TotalTime"]) if "TotalTime" in state else None}


def startup_events(package, pid):
    # Keep offsets for this launch only. Never upload logcat or UI contents.
    tags = ("am_proc_start", "am_proc_bound", "wm_on_create_called", "wm_on_start_called",
            "wm_on_resume_called", "wm_activity_launch_time")
    events = shell("logcat", "-b", "events", "-d", "-v", "threadtime", "-v", "epoch",
                   "-t", "2000", *(tag + ":I" for tag in tags), "'*:S'")
    offsets = {}
    for line in events.splitlines():
        row = re.match(r"\s*(\d+\.\d+)\s+(\d+)\s+\d+\s+\w\s+(\w+)\s*:\s*\[(.*)]", line)
        if not row:
            continue
        stamp, emitter, tag, payload = row.groups()
        fields = payload.split(",")
        now = round(float(stamp) * 1000)
        if tag == "am_proc_start" and fields[1:2] == [pid] and fields[3:4] == [package]:
            start = now
            offsets = {tag: 0}
        if not offsets:
            continue
        if tag == "am_proc_bound" and fields[1:2] == [pid]:
            offsets[tag] = now - start
        elif tag.startswith("wm_on_") and emitter == pid and "MainActivity" in payload:
            offsets.setdefault(tag, now - start)
        elif tag == "wm_activity_launch_time" and package + "/" in payload:
            offsets[tag] = now - start
            break
    return offsets


def compile_status(package):
    data = shell("dumpsys", "package", package)
    return sorted(set(re.findall(r"\[status=([\w-]+)]\s+\[reason=([\w-]+)]", data)))


def install_diagnostics(package):
    # Only ART flags about this APK, before its first launch. Drop log text and paths.
    log = shell("logcat", "-d", "-b", "system", "-b", "main", "-t", "2000", "-v", "brief")
    flags = set()
    for line in log.splitlines():
        if re.search(re.escape(package) + r"(?![\w.])", line) and re.search(r"dexopt|artd|dex2oat", line, re.I):
            flags.update(re.findall(
                r"(?i)\b(?:(?:compilerFilter|compiler-filter|reason|status|result|flags)[=: ]+"
                r"[\w-]+|cancelled|skipped|failed|error|aborted|timeout)\b", line))
    return sorted(flags)


def install(apk, package, *, observer=False):
    # The private CI copy has a v4 sidecar; a single downloaded release APK doesn't.
    # Force full installs for both measured apps. The observer uses the auto path.
    options = ("-t",) if observer else ("--no-incremental", "-g")
    started = time.monotonic_ns()
    output = adb("install", *options, str(apk), timeout=150)
    return {
        "install_ms": (time.monotonic_ns() - started) // 1_000_000,
        "v4_sidecar": Path(str(apk) + ".idsig").is_file(),
        "installer": [line for line in output.splitlines() if line.startswith("Performing ")],
        "art_at_install": compile_status(package),
    }


def measure_home(packages, samples, navigation):
    for turn in range(6):
        order = packages if turn % 2 == 0 else reversed(packages)
        for package in order:
            shell("am", "force-stop", package)
            output = shell("am", "instrument", "-w", "-e", "app", package,
                           "-e", "action", navigation["drawer_new"], "-e", "item", navigation["home_new_friend"],
                           "dev.dalapp.measure/.HomeProbe")
            point = {name: int(ms) for name, ms in re.findall(
                r"INSTRUMENTATION_RESULT: (launch_ms|ready_ms|menu_ms)=(\d+)", output)}
            require("INSTRUMENTATION_CODE: -1" in output and len(point) == 3
                    and 0 < point["launch_ms"] <= point["ready_ms"] <= point["menu_ms"],
                    f"home interaction failed: {package} / {output[-1500:]}")
            samples[package].append(point)
            shell("am", "force-stop", package)


def diagnose(packages, result):
    navigation = labels()
    for mode, compiler in (("installed", None), ("verified", "verify"), ("precompiled", "speed")):
        samples = result[mode] = {}
        for package in packages:
            if compiler:
                reply = adb("shell", "cmd", "package", "compile", "-m", compiler, "-f", package, timeout=180)
                require(reply == "Success", "diagnostic ART compilation failed")
            art = compile_status(package)
            require(art and (not compiler or any(state == compiler for state, _ in art)),
                    f"unexpected ART status {mode}: {art}")
            samples[package] = {"art": art, "cold": []}
        for turn in range(4):
            order = packages if turn % 2 == 0 else reversed(packages)
            for package in order:
                cold = launch(package)
                control(package, navigation["home_me"])
                cold["offset_ms"] = startup_events(package, process(package))
                samples[package]["cold"].append(cold)
                shell("am", "force-stop", package)
        if mode != "precompiled":
            home = result[mode + "_home"] = {package: [] for package in packages}
            measure_home(packages, home, navigation)


def exercise(package, report):
    navigation = labels()
    initial = launch(package)
    control(package, navigation["home_me"])
    report["first_launch"] = initial
    for _ in range(5):
        cold = launch(package)
        control(package, navigation["home_me"])
        pid = process(package)
        foreground = launch(package, resume=True)
        tab = control(package, navigation["home_me"])
        shell("input", "tap", *tab)
        control(package, navigation["home_tasks"])
        require(process(package) == pid, "activity process replaced on resume")
        memory = shell("dumpsys", "meminfo", pid)
        pss = int(re.search(r"TOTAL PSS:\s*(\d+)", memory).group(1))
        report["samples"].append({"cold": cold, "resume": foreground, "profile_pss_kib": pss})
        shell("input", "tap", *control(package, navigation["home_messages"]))
    for case in ("cold", "resume"):
        ms = sorted(s[case]["wait_ms"] for s in report["samples"])
        report[case] = {"median_ms": median(ms), "p95_ms": ms[math.ceil(0.95 * len(ms)) - 1]}
    shell("am", "force-stop", package)


def tap(package, label, scroll=False):
    shell("input", "tap", *control(package, label, scroll))


def open_backups(package):
    navigation = labels()
    launch(package)
    for name in ("home_me", "assistant_drawer_settings", "archive_title"):
        tap(package, navigation[name], scroll=True)


def legacy_export(package, root):
    # Frozen selectors for the signed v0.0.37 app and API 35 DocumentsUI.
    # Only after both performance profiles, never on a real phone.
    open_backups(package)
    tap(package, "选择保存位置并导出", scroll=True)
    tap("com.android.documentsui", ":id/button1")
    path = root / "legacy-synthetic.zip"
    deadline = time.monotonic() + 40
    while time.monotonic() < deadline:
        files = [name for name in shell("ls", "-1", "/sdcard/Download").splitlines()
                 if re.fullmatch(r"dalapp-backup-\d{8}-\d{4}\.zip", name)]
        if files:
            name, = files
            adb("pull", "/sdcard/Download/" + name, str(path))
            if zipfile.is_zipfile(path):
                break
        time.sleep(1)
    else:
        raise RuntimeError("original export not saved")
    inventory = Path(__file__).with_name("legacy_inventory.py")
    result = json.loads(run(sys.executable, "-I", "-B", inventory, path))
    require(result["format"] == "dalapp-backup-v6" and not result["declared_secrets"]
            and result["archive_sha256"] == digest(path), "unexpected previous format")
    shell("am", "force-stop", package)
    return result


def verify_readable(path, sample):
    with zipfile.ZipFile(path) as archive:
        names = archive.namelist()
        manifest = json.loads(archive.read("manifest.json"))
        files = manifest["files"]
        require(archive.testzip() is None and sorted(names) == sorted(["manifest.json", *files])
                and not manifest["missing"] and "history.txt" in files, "incomplete readable copy")
        for name, stamp in files.items():
            data = archive.read(name)
            require(len(data) == stamp["bytes"] and hashlib.sha256(data).hexdigest() == stamp["sha256"],
                    "readable file changed")
        tables = manifest["records"]["tables"]
        require(manifest["source_home"] != sample["receipt"]["source_home"]
                and not tables["assistants"] and not tables["res_files"]
                and not any(row["id"] == sample["memory"] for row in tables["res_items"])
                and sample["name"] not in archive.read("history.txt").decode("utf-8"),
                "restored records leaked into the live account")
    return {"bytes": path.stat().st_size, "sha256": digest(path), "isolated": True}


def guest_recovery(package, root, revision):
    """Only the published synthetic fixture, after the two measured accounts."""
    document = root / "exchange/sample.dalappbk"
    sample = json.loads(document.with_name("sample.json").read_bytes())
    expected = json.loads(os.environ["DALAPP_MOBILE_REPORT"])["archive_sha256"]
    require(sample["commit"] == revision and digest(document) == expected == sample["receipt"]["archive_sha256"],
            "wrong Linux backup")
    download = "/sdcard/Download/" + document.name
    adb("push", str(document), download)
    shell("am", "broadcast", "-a", "android.intent.action.MEDIA_SCANNER_SCAN_FILE", "-d", "file://" + download)
    navigation = labels()
    picker = "com.android.documentsui"
    open_backups(package)
    tap(package, navigation["archive_select"], scroll=True)
    tap(package, ":password")
    # The public fixture text is typed only into a masked phone field.
    phrase = sample["fixture_key"]
    require(re.fullmatch("[a-z-]+", phrase), "unexpected fixture input")
    shell("input", "text", phrase)
    tap(package, navigation["archive_select"])
    tap(picker, document.name)
    control(package, navigation["archive_view"], scroll=True)

    # A fresh process must find this same assistant in the read-only inbox.
    open_backups(package)
    tap(package, navigation["archive_view"], scroll=True)
    control(package, navigation["archive_read_only"])
    tap(package, sample["name"])
    control(package, navigation["archive_work"])
    print("Reopened the Linux fixture via the installed Android archive reader")

    open_backups(package)
    tap(package, navigation["archive_readable"], scroll=True)
    tap(package, navigation["archive_destination"])
    tap(picker, ":id/button1")
    control(package, navigation["archive_readable_saved"])
    path = root / "current-readable.zip"
    adb("pull", "/sdcard/Download/Dalapp.zip", str(path))
    result = verify_readable(path, sample)
    require(shell("sha256sum", download).split()[0] == expected, "source archive changed")
    shell("am", "force-stop", package)
    return {"archive_sha256": expected, "reopened": True, "readable": result}


def handover(package, root, old, *, via=None):
    """Start each route from a clean installation in the dedicated API-35 guest."""
    import shlex
    import uuid
    apk, = (root / "upgrade").rglob("*.guest.apk")
    if via is not None:
        require(adb("uninstall", package) == "Success", "discard previous upgrade fixture")
    install(old.with_name(old.name + ".guest.apk"), package)
    launch(package)
    navigation = labels()
    control(package, navigation["home_me"])
    shell("am", "force-stop", package)
    # adbd can disconnect before replying. Check the reconnected guest itself.
    try:
        adb("root")
    except subprocess.CalledProcessError as error:
        print(f"adbd restart returned {error.returncode}; verifying guest after reconnect", file=sys.stderr)
    adb("wait-for-device")
    require(shell("id", "-u") == "0" and shell("getprop", "ro.kernel.qemu") == "1", "test emulator only")
    data = f"/data/user/0/{package}"
    prior = data + "/databases/dalapp.db"
    base = data + "/no_backup/dalapp-mobile"
    key = str(uuid.uuid4())
    answer = "Reopened-38"
    seed = f"""BEGIN;
        INSERT INTO conversations(id,title,reasoningLevel,approvalMode,pinned,createdAt,updatedAt)
        VALUES('{key}','Migration-37','AUTO','ASK',0,1735689600000,1735689600001);
        INSERT INTO local_assistants(conversationId,identity,soul,memoryKey)
        VALUES('{key}','identity','style','{uuid.uuid4()}');
        INSERT INTO messages(id,conversationId,position,role,content,createdAt,isError,
            attachmentsJson,thoughtsJson,toolCallsJson) VALUES
        ('{uuid.uuid4()}','{key}',0,'USER','Question-37',1735689600000,0,'[]','[]','[]'),
        ('{uuid.uuid4()}','{key}',1,'ASSISTANT','{answer}',1735689600001,0,'[]','[]','[]');
        INSERT INTO messages(id,conversationId,position,role,content,createdAt,isError,
            attachmentsJson,thoughtsJson,toolCallsJson,compactionJson) VALUES
        ('{uuid.uuid4()}','{key}',2,'CHECKPOINT','Notes-37',1735689600002,0,
            '[]','[]','[]','{{"before":5000,"after":200,"archivedThrough":2}}');
        UPDATE messages SET translation='Translated-37' WHERE conversationId='{key}' AND position=1;
        COMMIT;
        PRAGMA wal_checkpoint(TRUNCATE);"""
    shell("sqlite3", prior, shlex.quote(seed))
    services = data + "/databases/dalapp-services.db"
    server = "Guest-37-" + key[:8]
    shell("sqlite3", services, shlex.quote(f"""INSERT INTO ssh_environments
          (id,name,host,port,username,authType,encryptedPassword,encryptedPrivateKeyPem,
           encryptedPassphrase,remoteRootDir,updatedAt) VALUES
          ('{uuid.uuid4()}','{server}','guest.invalid',2222,'ubuntu','PASSWORD','','','','',1735689600001);
          PRAGMA wal_checkpoint(TRUNCATE);"""))
    originals = {path: shell("sha256sum", path).split()[0] for path in (prior, services)}
    def update(path):
        require("Success" in adb("install", "--no-incremental", "-r", str(path), timeout=150),
                "in-place update failed")
    update(root / f"bridge-{via}.apk.guest.apk" if via else apk)
    launch(package)
    control(package, navigation["upgrade37_done"])
    tap(package, navigation["upgrade37_continue"])
    control(package, navigation["home_me"])
    if via:
        shell("am", "force-stop", package)
        update(apk)
        launch(package)
        control(package, navigation["home_me"])
    launch(package)
    for name in ("home_me", "assistant_drawer_devices", "ext_ssh_accounts"):
        tap(package, navigation[name], scroll=True)
    control(package, server, scroll=True)
    control(package, "ubuntu@guest.invalid:2222", scroll=True)
    isolate_upgrade_guest()
    # Only a manual check with no Android default network produces this result.
    # An automatic check, generic failure or HTTP error cannot satisfy it.
    launch(package)
    for name in ("home_me", "home_about"):
        tap(package, navigation[name], scroll=True)
    check = control(package, navigation["apk_check"], scroll=True)
    require(not guest_uplinks(), "Guest reconnected before checking for updates")
    shell("input", "tap", *check)
    control(package, navigation["apk_check_offline"], scroll=True)
    control(package, navigation["apk_check"], scroll=True)
    require("android.permission.REQUEST_INSTALL_PACKAGES" in shell("dumpsys", "package", package),
            "installed app cannot request an update")
    shell("am", "force-stop", package)
    for path, fingerprint in originals.items():
        for source in (path, base + "/backup-v37-*/" + Path(path).name):
            require(shell("sha256sum", source).split()[0] == fingerprint, "source or backup changed")
    sql = f"""SELECT m.content,a.text FROM messages m JOIN chat_answers a USING(run)
              WHERE m.assistant='{key.replace('-', '')}'"""
    require(shell("sqlite3", base + "/home/home.sqlite", shlex.quote(sql)) == "Question-37|" + answer,
            "lost, duplicated or misdirected conversation")
    notes = f"""SELECT summary,pending IS NULL FROM chat_checkpoints c JOIN chat_memory_progress p
                USING(assistant,through_seq) WHERE c.assistant='{key.replace('-', '')}' AND p.lane=0"""
    require(shell("sqlite3", base + "/home/home.sqlite", shlex.quote(notes)) == "Notes-37|1",
            "lost checkpoint or queued duplicate memory")
    translated = f"""SELECT t.translated FROM chat_translations t JOIN messages m ON t.question=m.seq
                     WHERE m.assistant='{key.replace('-', '')}' AND t.line='answer' AND t.outcome='confirmed'"""
    require(shell("sqlite3", base + "/home/home.sqlite", shlex.quote(translated)) == "Translated-37",
            "translation missing or attached to the wrong reply")
    return {"upgrade": True, "original": True, "backup": True, "reopened": True,
            "ssh": True, "notes": True, "translation": True, "updater_offline": True}


def accept():
    require(os.environ.get("GITHUB_ACTIONS") == "true" and
            os.environ.get("RUNNER_ENVIRONMENT") == "github-hosted" and
            (os.environ.get("GITHUB_EVENT_NAME") == "workflow_dispatch" or
             os.environ.get("GITHUB_EVENT_NAME") == "push" and os.environ.get("GITHUB_REF") == "refs/heads/main") and
            os.environ.get("DALAPP_VERIFY_TARGET") in ("joint-candidate", "joint-recheck"), "disposable VM only")
    root = Path(os.environ["RUNNER_TEMP"])
    old = root / "previous.apk"
    receipt = json.loads(os.environ["DALAPP_MOBILE_REPORT"])
    require(digest(old) == os.environ["PREVIOUS_SHA"], "previous APK payload mismatch")
    wait_ready()
    result = {"revision": os.environ["DALAPP_PRODUCT_SHA"], "inspection": os.environ["GITHUB_SHA"],
              "sdk": shell("getprop", "ro.build.version.sdk"),
              "abi": shell("getprop", "ro.product.cpu.abi"), "packages": {}}
    previous_package = "com.henry.dalapp"
    candidate_package = previous_package + ".localcandidate"
    # Check both IDs before installing either; the candidate ID extends the previous one.
    require(not shell("pm", "list", "packages", previous_package), "fresh guest required")
    if os.environ["DALAPP_SUITE"] == "handover":
        upgrade, = (root / "upgrade").rglob("*-unsigned-aligned.apk")
        result["upgrade_apk"] = digest(upgrade)
        require(result["upgrade_apk"] == receipt["upgrade_apk"], "upgrade APK payload mismatch")
        for via in (None, 38, 39):
            route = "handover" if via is None else f"repair{via}"
            print(f"Starting {route}", flush=True)
            try:
                result[route] = handover(previous_package, root, old, via=via)
            finally:
                (root / "android-handover.json").write_text(json.dumps(result, indent=2), encoding="utf-8")
        print(json.dumps(result, indent=2))
        return
    require(os.environ["DALAPP_SUITE"] == "pair", "unknown guest suite")
    unsigned = Path(os.environ["CANDIDATE_APK"])
    current = root / "isolated.apk"
    require(digest(unsigned) == receipt["apk"]["sha256"], "candidate APK payload mismatch")
    installs = ((candidate_package, current, unsigned), (previous_package, old, old))
    result["install_order"] = [package for package, _, _ in installs]
    for package, apk, source in installs:
        report = {"sha256": digest(source), "bytes": source.stat().st_size, "samples": []}
        result["packages"][package] = report
        try:
            report.update(install(apk, package))
            report["install_flags"] = install_diagnostics(package)
            report["free_data_kib"] = int(shell("df", "-k", "/data").splitlines()[-1].split()[3])
            exercise(package, report)
            report["reopened"] = True
        finally:
            (root / "android-pair.json").write_text(json.dumps(result, indent=2), encoding="utf-8")
    try:
        result["observer"] = install(root / "observer.apk", "dev.dalapp.measure", observer=True)
        diagnose((previous_package, candidate_package), result)
    finally:
        (root / "android-pair.json").write_text(json.dumps(result, indent=2), encoding="utf-8")
    result["legacy_export"] = legacy_export(previous_package, root)
    (root / "android-pair.json").write_text(json.dumps(result, indent=2), encoding="utf-8")
    result["guest_recovery"] = guest_recovery(candidate_package, root, os.environ["DALAPP_FIXTURE_SHA"])
    (root / "android-pair.json").write_text(json.dumps(result, indent=2), encoding="utf-8")
    print(json.dumps(result, indent=2))


if __name__ == "__main__":
    accept()
