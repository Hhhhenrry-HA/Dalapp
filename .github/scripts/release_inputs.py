"""Select successful, unsigned build tasks from an ancestor of this release."""
import hashlib
import io
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import zipfile
from datetime import datetime, timedelta, timezone

ENV = os.environ
SHA = ENV["GITHUB_SHA"]
ROOT = Path(ENV["RUNNER_TEMP"]) / "release-inputs"
# Only these changes have narrower ownership. Unknown inputs invalidate all tasks.
JOBS = {"linux": "linux-host", "windows": "windows-candidate", "jni": "native-offline",
        "android": "android-package"}
# These checks run against the selected packages on each push. Linux service
# checks, by contrast, produce the recovery sample used for Android and Windows.
POST_BUILD_CHECKS = {
    "native/distribution/verify_phone_management.py", "native/windows/verify_joint.py",
    "native/windows/verify_window.ps1", "tools/cutover/android_pair.py",
    "tools/cutover/recovery_faults.py",
}
LINUX_CHECKS = {f"native/distribution/{name}" for name in (
    "verify_browser.py", "verify_live.py", "verify_web.py", "Scan.java",
    "verify_user_unit.py", "test_distribution.py",
)}


def native_inputs():
    # Keep unknown native files, the shared UI, build recipes and SDK
    # pins. The desktop shell and Android UI do not enter the Rust libraries.
    return [
        "native", ":!native/mobile/product/design", ":!native/mobile/product/src/chat",
        ":!native/mobile/product/src/data", ":!native/mobile/product/src/test",
        ":!native/mobile/product/src/providers", ":!native/mobile/product/src/main/kotlin",
        ":!native/mobile/product/src/main/res", ":!native/mobile/EVIDENCE.md", ":!native/windows",
        ".cargo", ".gitattributes", "rust-toolchain*", "gradle/android-targets.json",
        "contracts", "web", ".github/scripts/native-artifact.py",
        ".github/workflows/verify.yml", ".github/workflows/linux-host.yml",
        ".github/workflows/release.yml", ".github/scripts/release_inputs.py",
        *(f":!{path}" for path in sorted(LINUX_CHECKS | POST_BUILD_CHECKS)),
    ]


def eligible(delta):
    keep = set(JOBS)
    for path in filter(None, delta):
        if path in POST_BUILD_CHECKS or path in {
            ".github/scripts/release_inputs.py", ".github/scripts/test_release_inputs.py",
            "docs/dev/STATUS.md", "docs/dev/DECISIONS.md",
            "docs/dev/P0_BASELINE.md", "native/mobile/EVIDENCE.md",
        }:
            continue
        if path.startswith(("tools/cutover/android/", "docs/releases/")):
            continue
        if path in LINUX_CHECKS:
            keep.discard("linux")
        elif path.startswith("native/windows/"):
            keep.discard("windows")
        elif path.startswith("native/mobile/product/src/main/assets/china-rules/"):
            return set()
        elif path.startswith("native/mobile/product/"):
            keep.discard("android")
        else:
            return set()
    return keep


def api(path, *, archive=False):
    data = subprocess.check_output(
        ["gh", "api", f"repos/{ENV['GITHUB_REPOSITORY']}/actions/{path}"],
        timeout=90 if archive else 15,
    )
    return data if archive else json.loads(data)


def read_files(item):
    if not 0 < item["size_in_bytes"] <= 300 << 20:
        raise ValueError("Invalid release archive size")
    raw = api(f"artifacts/{item['id']}/zip", archive=True)
    if "sha256:" + hashlib.sha256(raw).hexdigest() != item["digest"]:
        raise ValueError("GitHub artifact digest mismatch")
    with zipfile.ZipFile(io.BytesIO(raw)) as z:
        files = z.infolist()
        if not 0 < len(files) <= 64 or sum(f.file_size for f in files) > 300 << 20:
            raise ValueError("Oversized release input")
        for f in files:
            if not re.fullmatch(r"[a-zA-Z0-9_][a-zA-Z0-9_.-]*(/[a-zA-Z0-9_][a-zA-Z0-9_.-]*)*", f.filename):
                raise ValueError("Unexpected release input path")
            yield f.filename, z.read(f)


def prior_tasks(run):
    base = run["head_sha"]
    items = api(f"runs/{run['id']}/artifacts?per_page=100")["artifacts"]
    artifacts = {a["name"]: a for a in items if not a["expired"] and a.get("digest")}
    marker = artifacts.get(f"build-record-{base}-{run['run_attempt']}")
    if not marker:
        return {}, {}
    record = json.loads(dict(read_files(marker))["record.json"])
    if record["sha"] != base:
        raise ValueError("Build record revision mismatch")
    return artifacts, record


def sources():
    runs = api("workflows/release.yml/runs?branch=main&event=push&per_page=10")["workflow_runs"]
    for run in runs:
        base = run["head_sha"]
        if (run["id"] >= int(ENV["GITHUB_RUN_ID"]) or run["status"] != "completed"
                or run["path"] != ".github/workflows/release.yml" or run["head_branch"] != "main"
                or run["event"] != "push" or not run["head_repository"]
                or run["head_repository"]["id"] != int(ENV["GITHUB_REPOSITORY_ID"])
                or not re.fullmatch("[0-9a-f]{40}", base)):
            continue
        if subprocess.run(["git", "merge-base", "--is-ancestor", base, SHA]).returncode:
            continue
        paths = subprocess.check_output(["git", "diff", "--no-renames", "--name-only", "-z", base, SHA])
        allowed = eligible(paths.decode().split("\0"))
        if not allowed:
            continue
        artifacts, record = prior_tasks(run)
        if not record:
            continue
        if record["version"] != ENV["DALAPP_VERSION"]:
            # Only these outputs are independent of the release number.
            allowed &= {"jni", "linux"}
        yield run, allowed, artifacts, record


def build_record(jobs):
    version = jobs["version"]["outputs"]
    prior = json.loads(version["plan"])
    groups = {}
    for key, name in JOBS.items():
        job = jobs[name]
        if job["result"] == "success":
            groups[key] = {"origin": SHA, "run": ENV["GITHUB_RUN_ID"],
                           "created": datetime.now(timezone.utc).isoformat()}
            if key == "android":
                groups[key]["report"] = json.loads(job["outputs"]["report"])
            elif key == "linux":
                groups[key]["manifest"] = job["outputs"]["manifest"]
        elif job["result"] == "skipped" and key in prior:
            groups[key] = prior[key]
    native = []
    if jobs["android-native"]["result"] == "success":
        native.append("android")
    # Only assemble emits a manifest, after verifying both independent native
    # builds. A later service failure still excludes the Linux package above.
    if jobs[JOBS["linux"]]["outputs"].get("manifest"):
        native.append("linux")
    return {"sha": SHA, "version": version["version_name"], "groups": groups, "native": native}


def save_record():
    record = build_record(json.loads(ENV["BUILD_JOBS"]))
    groups = record["groups"]
    (Path(ENV["RUNNER_TEMP"]) / "record.json").write_text(json.dumps(record), encoding="utf-8")
    with open(ENV["GITHUB_OUTPUT"], "a", encoding="utf-8") as output:
        output.write("complete=" + str(groups.keys() == JOBS.keys()).lower() + "\n")
    if missing := JOBS.keys() - groups.keys():
        print("Missing successful inputs: " + ", ".join(sorted(missing)))


def restore():
    if ENV["GITHUB_EVENT_NAME"] != "push" or ENV["GITHUB_REF"] != "refs/heads/main":
        return {}
    files = {"linux": {"linux": "dalapp-host-linux", "exchange": "linux-synthetic-backup"},
             "windows": {"windows": "dalapp-windows-candidate"}, "jni": {"jni": "android-jni"},
             "android": {"android": "android-package"}}
    for run, allowed, artifacts, record in sources():
        base = run["head_sha"]
        # Forwarding an unchanged input must not renew its eligibility indefinitely.
        oldest = datetime.now(timezone.utc) - timedelta(days=7)
        ready = {key for key in allowed if key in record["groups"]
                 and datetime.fromisoformat(record["groups"][key]["created"]) >= oldest
                 and all(f"{prefix}-{base}" in artifacts for prefix in files[key].values())}
        # Never mix phone receipts with a regenerated Linux sample or untested JNI.
        if not {"linux", "jni"} <= ready:
            ready.discard("android")
        if not ready:
            continue
        plan = {}
        for key in sorted(ready):
            for folder, prefix in files[key].items():
                for name, data in read_files(artifacts[f"{prefix}-{base}"]):
                    dest = ROOT / folder / name
                    dest.parent.mkdir(parents=True, exist_ok=True)
                    with dest.open("xb") as output:
                        output.write(data)
            plan[key] = record["groups"][key]
        if "linux" in plan:
            sample = json.loads((ROOT / "exchange/sample.json").read_bytes())
            packet = (ROOT / "exchange/sample.dalappbk").read_bytes()
            archive = hashlib.sha256(packet).hexdigest()
            if (sample["commit"] != plan["linux"]["origin"] or sample["manifest"] != plan["linux"]["manifest"]
                    or archive != sample["receipt"]["archive_sha256"]):
                raise ValueError("Mismatched Linux recovery fixture")
            if "android" in ready:
                report = plan["android"]["report"]
                apk, = (ROOT / "android").rglob("*.apk")
                expected = report["apk"]["sha256"]
                if (hashlib.sha256(apk.read_bytes()).hexdigest() != expected
                        or report["archive_sha256"] != archive or report["frontend"] != sample["frontend"]):
                    raise ValueError("Mismatched phone build receipt")
        print(f"Verified prior inputs from {run['id']}: {', '.join(sorted(ready))}")
        return plan
    return {}


if __name__ == "__main__":
    if sys.argv[1] == "record":
        save_record()
    else:
        try:
            result = restore()
        except (subprocess.SubprocessError, FileNotFoundError) as exc:
            print(f"::warning::Prior build unavailable ({type(exc).__name__}); building from source")
            result = {}
        with open(ENV["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as summary:
            summary.write("### Release inputs\n\n")
            for key in JOBS:
                source = "build now"
                if key in result:
                    source = f"verified run {result[key]['run']} at {result[key]['origin'][:12]}"
                summary.write(f"- {key}: {source}\n")
        with open(ENV["GITHUB_OUTPUT"], "a", encoding="utf-8") as output:
            output.write("plan=" + json.dumps(result, separators=(",", ":")) + "\n")
