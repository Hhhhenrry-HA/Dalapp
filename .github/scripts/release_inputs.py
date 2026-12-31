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
        "candidate": "android-isolated", "upgrade": "android-upgrade"}
APKS = {"candidate", "upgrade"}


def eligible(base):
    delta = subprocess.check_output(
        ["git", "diff", "--no-renames", "--name-only", "-z", base, SHA]
    ).decode().split("\0")
    keep = set(JOBS)
    for path in filter(None, delta):
        if path in {".github/scripts/release_inputs.py",
                    "docs/dev/STATUS.md", "docs/dev/DECISIONS.md", "docs/dev/P0_BASELINE.md",
                    "native/mobile/EVIDENCE.md", "tools/cutover/android_pair.py",
                    "tools/cutover/legacy_inventory.py", "tools/cutover/recovery_faults.py",
                    "native/windows/verify_joint.py", "native/windows/verify_window.ps1"}:
            continue
        if path.startswith(("tools/cutover/android/", "docs/releases/")):
            continue
        if path == "native/distribution/verify_phone_upgrade.py":
            keep.discard("linux")
        elif path.startswith("native/windows/"):
            keep.discard("windows")
        elif path.startswith(("native/mobile/product/", "feature/", "app/src/main/kotlin/",
                              "app/src/main/res/", "core/designsystem/src/")):
            keep -= APKS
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
        allowed = eligible(base)
        if not allowed:
            continue
        artifacts, record = prior_tasks(run)
        if not record:
            continue
        if record["version"] != ENV["DALAPP_VERSION"]:
            # Only these outputs are independent of the release number.
            allowed &= {"jni", "linux"}
        yield run, allowed, artifacts, record


def save_record():
    jobs = json.loads(ENV["BUILD_JOBS"])
    version = jobs["version"]["outputs"]
    prior = json.loads(version["plan"])
    groups = {}
    for key, name in JOBS.items():
        job = jobs[name]
        if job["result"] == "success":
            groups[key] = {"origin": SHA, "run": ENV["GITHUB_RUN_ID"],
                           "created": datetime.now(timezone.utc).isoformat()}
            if key in APKS:
                groups[key]["report"] = json.loads(job["outputs"]["report"])
            elif key == "linux":
                groups[key]["manifest"] = job["outputs"]["manifest"]
        elif job["result"] == "skipped" and key in prior:
            groups[key] = prior[key]
    record = {"sha": SHA, "version": version["version_name"], "groups": groups,
              "native": [platform for platform, name in (("android", "android-native"), ("linux", JOBS["linux"]))
                         if jobs[name]["result"] == "success"]}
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
             "candidate": {"candidate": "android-candidate"}, "upgrade": {"upgrade": "android-upgrade"}}
    for run, allowed, artifacts, record in sources():
        base = run["head_sha"]
        # Forwarding an unchanged input must not renew its eligibility indefinitely.
        oldest = datetime.now(timezone.utc) - timedelta(days=7)
        ready = {key for key in allowed if key in record["groups"]
                 and datetime.fromisoformat(record["groups"][key]["created"]) >= oldest
                 and all(f"{prefix}-{base}" in artifacts for prefix in files[key].values())}
        # Never mix phone receipts with a regenerated Linux sample or untested JNI.
        if not {"linux", "jni"} <= ready:
            ready -= APKS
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
            for key in APKS & ready:
                report = plan[key]["report"]
                apk, = (ROOT / key).rglob("*.apk")
                expected = report["upgrade_apk"] if key == "upgrade" else report["apk"]["sha256"]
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
