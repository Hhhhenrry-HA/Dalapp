"""Exercise fresh installs and in-place updates of the same APK on separate disposable guests."""
import hashlib
from functools import cache
import json
import math
import os
from pathlib import Path
import re
from statistics import median
import subprocess
import time
import xml.etree.ElementTree as xml
import zipfile


PACKAGE = "com.henry.dalapp"
PICKER = "com.android.documentsui"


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


def isolate_guest():
    # Radio settings at boot can be superseded during provisioning. They do
    # not control the emulator's wired adapter. Never touch a physical device.
    try:
        adb("root")
    except subprocess.CalledProcessError as error:
        print(f"adbd restart returned {error.returncode}; checking the reconnected guest", flush=True)
    adb("wait-for-device")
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
    app = Path("native/mobile/product/src")
    base = app / "main/res/values"
    resources = (base / "home.xml", base / "assistant_drawer.xml", base / "phone_updates.xml",
                 base / "archive.xml", app / "chat/res/values/resident.xml",
                 app / "chat/res/values/library.xml")
    return {node.attrib["name"]: node.text for path in resources
            for node in xml.parse(path).findall("string")}


def control(package, label, scroll=False, *, bottom=False):
    deadline = time.monotonic() + 40
    visible = set()
    diagnostic = {text: name for name, text in labels().items() if name.startswith(("archive_", "apk_"))}
    while time.monotonic() < deadline:
        target = "/data/local/tmp/dalapp-guest-ui.xml"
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
        matches = []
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
                    or label == ":editor" and node.get("class") == "android.widget.EditText"
                    or label == ":password" and node.get("password") == "true"
                    or label.startswith(":id/") and node.get("resource-id", "").endswith(label)):
                if x2 > x1 and y2 > y1:
                    matches.append(((x1 + x2) // 2, (y1 + y2) // 2))
        if matches:
            x, y = max(matches, key=lambda p: p[1]) if bottom else matches[0]
            return str(x), str(y)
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


def install(apk, package, *, observer=False, update=False):
    # Use a normal full install for both versions, never the local v4 sidecar.
    options = ("-t",) if observer else ("--no-incremental", "-g")
    if update:
        options += ("-r",)
    started = time.monotonic_ns()
    output = adb("install", *options, str(apk), timeout=150)
    require("Success" in output.splitlines(), "Android installation failed")
    installed_ms = (time.monotonic_ns() - started) // 1_000_000
    paths = shell("pm", "path", package).splitlines()
    require(len(paths) == 1 and paths[0].startswith("package:/data/app/"), "expected a single installed APK")
    require(shell("sha256sum", paths[0].removeprefix("package:")).split()[0] == digest(apk),
            "installed APK does not match the signed guest input")
    code = re.search(r"\bversionCode=(\d+)", shell("dumpsys", "package", package))
    require(code is not None, "missing Android version code")
    return {
        "install_ms": installed_ms, "version_code": int(code.group(1)),
        "v4_sidecar": Path(str(apk) + ".idsig").is_file(),
        "installer": [line for line in output.splitlines() if line.startswith("Performing ")],
        "art_at_install": compile_status(package),
    }


def measure_home(navigation, samples):
    for _ in range(6):
        shell("am", "force-stop", PACKAGE)
        output = shell("am", "instrument", "-w", "-e", "action", navigation["drawer_new"],
                       "-e", "item", navigation["home_new_friend"], "dev.dalapp.measure/.HomeProbe")
        point = {name: int(ms) for name, ms in re.findall(
            r"INSTRUMENTATION_RESULT: (launch_ms|ready_ms|menu_ms)=(\d+)", output)}
        require("INSTRUMENTATION_CODE: -1" in output and len(point) == 3
                and 0 < point["launch_ms"] <= point["ready_ms"] <= point["menu_ms"],
                f"home interaction failed: {output[-1500:]}")
        samples.append(point)
        shell("am", "force-stop", PACKAGE)


def diagnose(result):
    navigation = labels()
    for mode, compiler in (("installed", None), ("verified", "verify"), ("precompiled", "speed")):
        if compiler:
            reply = adb("shell", "cmd", "package", "compile", "-m", compiler, "-f", PACKAGE, timeout=180)
            require(reply == "Success", "diagnostic ART compilation failed")
        art = compile_status(PACKAGE)
        require(art and (not compiler or any(state == compiler for state, _ in art)),
                f"unexpected ART status {mode}: {art}")
        samples = result[mode] = {"art": art, "cold": []}
        for _ in range(4):
            cold = launch(PACKAGE)
            control(PACKAGE, navigation["home_me"])
            cold["offset_ms"] = startup_events(PACKAGE, process(PACKAGE))
            samples["cold"].append(cold)
            shell("am", "force-stop", PACKAGE)
        if mode != "precompiled":
            samples["home"] = []
            measure_home(navigation, samples["home"])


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


def verify_readable(path, sample, owner=None):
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
                and [item["name"] for item in tables["assistants"]] == ([] if owner is None else [owner])
                and not tables["res_files"]
                and not any(row["id"] == sample["memory"] for row in tables["res_items"])
                and sample["name"] not in archive.read("history.txt").decode("utf-8"),
                "restored records leaked into the live account")
    return {"bytes": path.stat().st_size, "sha256": digest(path), "isolated": True}


def import_fixture(package, root, revision):
    """Import the public Linux fixture into a separate copy through the installed app."""
    document = root / "exchange/sample.dalappbk"
    sample = json.loads(document.with_name("sample.json").read_bytes())
    expected = json.loads(os.environ["DALAPP_MOBILE_REPORT"])["archive_sha256"]
    require(sample["commit"] == revision and digest(document) == expected == sample["receipt"]["archive_sha256"],
            "wrong Linux backup")
    download = "/sdcard/Download/" + document.name
    adb("push", str(document), download)
    shell("am", "broadcast", "-a", "android.intent.action.MEDIA_SCANNER_SCAN_FILE", "-d", "file://" + download)
    navigation = labels()
    open_backups(package)
    tap(package, navigation["archive_select"], scroll=True)
    tap(package, ":password")
    # The public fixture text is typed only into a masked phone field.
    phrase = sample["fixture_key"]
    require(re.fullmatch("[a-z-]+", phrase), "unexpected fixture input")
    shell("input", "text", phrase)
    tap(package, navigation["archive_select"])
    tap(PICKER, document.name)
    control(package, navigation["archive_view"], scroll=True)

    require(shell("sha256sum", download).split()[0] == expected, "source archive changed")
    return sample


def reopen_fixture(package, root, sample, owner=None):
    # A fresh process must find this same assistant in the read-only inbox.
    navigation = labels()
    expected = sample["receipt"]["archive_sha256"]
    open_backups(package)
    tap(package, navigation["archive_view"], scroll=True)
    control(package, navigation["archive_read_only"])
    tap(package, sample["name"])
    control(package, navigation["archive_work"])
    print("Reopened the Linux fixture via the installed Android archive reader")

    open_backups(package)
    tap(package, navigation["archive_readable"], scroll=True)
    tap(package, navigation["archive_destination"])
    tap(PICKER, ":id/button1")
    control(package, navigation["archive_readable_saved"])
    path = root / "current-readable.zip"
    adb("pull", "/sdcard/Download/Dalapp.zip", str(path))
    result = verify_readable(path, sample, owner)
    require(shell("sha256sum", "/sdcard/Download/sample.dalappbk").split()[0] == expected,
            "source archive changed after reopen")
    shell("am", "force-stop", package)
    return {"archive_sha256": expected, "reopened": True, "readable": result}


def create_conversation(package, friend, draft):
    # Use the last published app itself: no writes to its private files.
    navigation = labels()
    launch(package)
    tap(package, navigation["drawer_new"])
    tap(package, navigation["home_new_friend"])
    tap(package, ":editor")
    shell("input", "text", friend)
    control(package, friend)
    # The page title and its submit button may have the same accessible label.
    shell("input", "tap", *control(package, navigation["resident_add"], bottom=True))
    control(package, navigation["composer_add_to_chat"])
    tap(package, ":editor")
    shell("input", "text", draft)
    control(package, draft)
    reopen_conversation(package, friend, draft)


def reopen_conversation(package, friend, draft):
    launch(package)
    tap(package, friend)
    control(package, labels()["composer_add_to_chat"])
    control(package, draft)
    shell("am", "force-stop", package)


def check_offline_update(package):
    navigation = labels()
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
    require(not guest_uplinks(), "guest reconnected during offline verification")


def profile(apk, report):
    report.update(install(apk, PACKAGE))
    report["install_flags"] = install_diagnostics(PACKAGE)
    report["free_data_kib"] = int(shell("df", "-k", "/data").splitlines()[-1].split()[3])
    report["samples"] = []
    exercise(PACKAGE, report)


def run_suite(suite, root, result):
    package = PACKAGE
    current = root / "isolated.apk"
    fixture_sha = os.environ["DALAPP_FIXTURE_SHA"]
    wait_ready()
    isolate_guest()
    result.update(sdk=shell("getprop", "ro.build.version.sdk"), abi=shell("getprop", "ro.product.cpu.abi"))
    require(result["sdk"] == "35" and not shell("pm", "list", "packages", package), "fresh API 35 guest required")
    if suite == "fresh":
        profile(current, result["apk"])
        result["observer"] = install(root / "observer.apk", "dev.dalapp.measure", observer=True)
        diagnose(result)
        sample = import_fixture(package, root, fixture_sha)
        result["guest_recovery"] = reopen_fixture(package, root, sample)
    else:
        old = root / "previous.apk"
        require(digest(old) == os.environ["PREVIOUS_SHA"], "previous APK payload mismatch")
        previous = result["previous"] = {"sha256": digest(old), "bytes": old.stat().st_size}
        profile(root / "previous.apk.guest.apk", previous)
        friend, draft = "GuestFriend", "savedofflinedraft"
        create_conversation(package, friend, draft)
        sample = import_fixture(package, root, fixture_sha)
        shell("am", "force-stop", package)
        result["apk"].update(install(current, package, update=True))
        require(result["apk"]["version_code"] > previous["version_code"], "version code did not advance")
        reopen_conversation(package, friend, draft)
        result["guest_recovery"] = reopen_fixture(package, root, sample, owner=friend)
        result["upgrade"] = True
        check_offline_update(package)
        result["updater_offline"] = True
    result["reopened"] = True


def accept():
    require(os.environ.get("GITHUB_ACTIONS") == "true" and
            os.environ.get("RUNNER_ENVIRONMENT") == "github-hosted" and
            (os.environ.get("GITHUB_EVENT_NAME") == "workflow_dispatch" or
             os.environ.get("GITHUB_EVENT_NAME") == "push" and os.environ.get("GITHUB_REF") == "refs/heads/main") and
            os.environ.get("DALAPP_VERIFY_TARGET") in ("joint-candidate", "joint-recheck"), "disposable VM only")
    root = Path(os.environ["RUNNER_TEMP"])
    suite = os.environ["DALAPP_SUITE"]
    require(suite in ("fresh", "update"), "unknown guest suite")
    unsigned = Path(os.environ["CANDIDATE_APK"])
    meta = json.loads(os.environ["DALAPP_MOBILE_REPORT"])["apk"]
    require(digest(unsigned) == meta["sha256"] and unsigned.stat().st_size == meta["bytes"],
            "Android package does not match the build receipt")
    result = {"revision": os.environ["DALAPP_PRODUCT_SHA"], "inspection": os.environ["GITHUB_SHA"],
              "apk": {"sha256": meta["sha256"], "bytes": meta["bytes"]}, "suite": suite}
    try:
        run_suite(suite, root, result)
    finally:
        (root / f"android-{suite}.json").write_text(json.dumps(result, indent=2), encoding="utf-8")
    print(json.dumps(result, indent=2))


if __name__ == "__main__":
    accept()
