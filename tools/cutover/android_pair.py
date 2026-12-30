"""Paired startup and resume on the two shipped APK payloads, disposable GitHub VM only."""
import hashlib
import json
import math
import os
from pathlib import Path
import re
from statistics import median
import subprocess
import time
import xml.etree.ElementTree as xml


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
    resources = xml.parse("app/src/main/res/values/home.xml")
    return {node.attrib["name"]: node.text for node in resources.findall("string")}


def control(package, label):
    deadline = time.monotonic() + 25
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
        for node in xml.fromstring(view[start:end + len("</hierarchy>")]).iter("node"):
            if (node.get("package") == package and node.get("enabled") == "true"
                    and label in (node.get("text"), node.get("content-desc"))):
                x1, y1, x2, y2 = map(int, re.findall(r"-?\d+", node.get("bounds")))
                if x2 > x1 and y2 > y1:
                    return str((x1 + x2) // 2), str((y1 + y2) // 2)
    raise RuntimeError(f"navigation unavailable: {package}")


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
    require(resume or state.get("LaunchState") == "COLD", "not a cold launch")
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


def accept():
    require(os.environ.get("GITHUB_ACTIONS") == "true" and
            os.environ.get("RUNNER_ENVIRONMENT") == "github-hosted" and
            os.environ.get("GITHUB_EVENT_NAME") == "workflow_dispatch" and
            os.environ.get("DALAPP_VERIFY_TARGET") == "joint-candidate", "disposable VM only")
    root = Path(os.environ["RUNNER_TEMP"])
    old = root / "previous.apk"
    unsigned, = (root / "candidate").glob("*.apk")
    current = root / "isolated.apk"
    require(digest(old) == os.environ["PREVIOUS_SHA"] and
            digest(unsigned) == json.loads(os.environ["DALAPP_MOBILE_REPORT"])["apk"]["sha256"],
            "APK payload mismatch")
    wait_ready()
    result = {"revision": os.environ["GITHUB_SHA"], "sdk": shell("getprop", "ro.build.version.sdk"),
              "abi": shell("getprop", "ro.product.cpu.abi"), "packages": {}}
    for package, apk, source in (("com.henry.dalapp", old, old),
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
    print(json.dumps(result, indent=2))


if __name__ == "__main__":
    accept()
