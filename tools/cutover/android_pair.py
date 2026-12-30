"""Paired startup and resume on the two shipped APK payloads, disposable GitHub VM only."""
import hashlib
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
    shell("cmd", "connectivity", "airplane-mode", "enable")
    shell("svc", "wifi", "disable")
    shell("wm", "dismiss-keyguard")
    shell("input", "keyevent", "KEYCODE_HOME")


def process(package):
    value = shell("pidof", "-s", package)
    require(value.isdigit(), "missing foreground process")
    return value


def labels():
    # Use the UI's own accessible names for navigation, not a copy contract.
    base = Path("app/src/main/res/values")
    return {node.attrib["name"]: node.text for name in ("home", "assistant_drawer")
            for node in xml.parse(base / f"{name}.xml").findall("string")}


def control(package, label, scroll=False):
    deadline = time.monotonic() + 40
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
        for node in tree.iter("node"):
            if node.get("package") != package or node.get("enabled") != "true":
                continue
            x1, y1, x2, y2 = map(int, re.findall(r"-?\d+", node.get("bounds")))
            if scroll and node.get("scrollable") == "true" and y2 > y1:
                area = ((x1 + x2) // 2, y1 + (y2 - y1) * 3 // 4, y1 + (y2 - y1) // 4)
            if (label in (node.get("text"), node.get("content-desc"))
                    or label.startswith(":id/") and node.get("resource-id", "").endswith(label)):
                if x2 > x1 and y2 > y1:
                    return str((x1 + x2) // 2), str((y1 + y2) // 2)
        if area:
            x, start, end = area
            shell("input", "swipe", str(x), str(start), str(x), str(end), "350")
    raise RuntimeError(f"navigation unavailable: {package} / {label}")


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
    require(resume or state.get("LaunchState") == "COLD", f"unexpected cold launch: {state.get('LaunchState')}")
    return {"launch_state": state.get("LaunchState"), "shell_elapsed_ns": elapsed,
            "wait_ms": int(state["WaitTime"])}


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


def legacy_export(package, root):
    # Frozen selectors for the signed v0.0.37 app and API 35 DocumentsUI.
    # Only after both performance profiles, never on a real phone.
    navigation = labels()
    launch(package)
    shell("input", "tap", *control(package, navigation["home_me"]))
    for label in (navigation["assistant_drawer_settings"], "备份与恢复", "选择保存位置并导出"):
        shell("input", "tap", *control(package, label, scroll=True))
    shell("input", "tap", *control("com.android.documentsui", ":id/button1"))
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


def accept():
    require(os.environ.get("GITHUB_ACTIONS") == "true" and
            os.environ.get("RUNNER_ENVIRONMENT") == "github-hosted" and
            os.environ.get("GITHUB_EVENT_NAME") == "workflow_dispatch" and
            os.environ.get("DALAPP_VERIFY_TARGET") in ("joint-candidate", "joint-recheck"), "disposable VM only")
    root = Path(os.environ["RUNNER_TEMP"])
    old = root / "previous.apk"
    unsigned = Path(os.environ["CANDIDATE_APK"])
    current = root / "isolated.apk"
    require(digest(old) == os.environ["PREVIOUS_SHA"] and
            digest(unsigned) == json.loads(os.environ["DALAPP_MOBILE_REPORT"])["apk"]["sha256"],
            "APK payload mismatch")
    wait_ready()
    result = {"revision": os.environ["DALAPP_PRODUCT_SHA"], "inspection": os.environ["GITHUB_SHA"],
              "sdk": shell("getprop", "ro.build.version.sdk"),
              "abi": shell("getprop", "ro.product.cpu.abi"), "packages": {}}
    previous_package = "com.henry.dalapp"
    for package, apk, source in ((previous_package, old, old),
                                 ("com.henry.dalapp.localcandidate", current, unsigned)):
        report = {"sha256": digest(source), "bytes": source.stat().st_size, "samples": []}
        result["packages"][package] = report
        try:
            require(not shell("pm", "list", "packages", package), "fresh guest required")
            adb("install", "-g", str(apk), timeout=150)
            exercise(package, report)
            report["reopened"] = True
        finally:
            (root / "android-pair.json").write_text(json.dumps(result, indent=2), encoding="utf-8")
    result["legacy_export"] = legacy_export(previous_package, root)
    (root / "android-pair.json").write_text(json.dumps(result, indent=2), encoding="utf-8")
    print(json.dumps(result, indent=2))


if __name__ == "__main__":
    accept()
