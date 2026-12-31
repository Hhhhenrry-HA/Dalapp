"""Reuse unsigned Rust libraries only after verified main push builds."""
import hashlib
import json
import os
from pathlib import Path
import platform
import subprocess
import sys
import tempfile

sys.path.insert(0, str(Path(__file__).resolve().parent))
from release_inputs import api, prior_tasks, read_files

ENV = os.environ
DIST = Path("native/distribution")


def linux_target():
    sys.path.insert(0, str(DIST.resolve()))
    import build_linux as build

    arch = build.r.kernel_arch(platform.system(), platform.machine())
    compiler = subprocess.check_output(
        ["rustup", "which", "--toolchain", ENV["DALAPP_RUST_TOOLCHAIN"], "rustc"], text=True
    ).strip()
    path = f"{Path(compiler).parent}:/usr/bin:/bin"
    with tempfile.TemporaryDirectory(dir="/tmp") as tmp:
        _, versions = build.preflight({"PATH": path, "LC_ALL": "C"}, tmp, {arch: build.TARGETS[arch]})
        inputs = build.snapshot_source(Path(tmp) / "source")
        inputs["vendor_tree_sha256"] = build.snapshot_vendor(
            Path(ENV["RUNNER_TEMP"]) / "dalapp-vendor", Path(tmp) / "vendor"
        )
    files = {"build.json": 64 * 1024, build.r.filename(arch): build.r.MAX_BINARY}
    return f"linux-rust-{arch}", DIST / ".candidate-native/ready", files, [inputs, versions]


def android_target(triple):
    config = json.loads(Path("gradle/android-targets.json").read_text(encoding="utf-8"))
    if triple not in config["Targets"]:
        raise ValueError("Unknown Android target")
    versions = [subprocess.check_output([tool, "-Vv"], text=True) for tool in ("rustc", "cargo")]
    dest = Path("native/mobile/target") / triple / "release"
    return f"android-rust-{triple}", dest, {"libdalapp_mobile.so": 128 << 20}, versions


def artifact_name(prefix, inputs):
    # Include build recipes, locked workspace, bundled resources and SDK pins.
    # The desktop shell and Android product source sets do not enter these crates.
    paths = ["native", ":!native/mobile/product", ":!native/mobile/EVIDENCE.md", ":!native/windows",
             ".cargo", ".gitattributes", "rust-toolchain*", "gradle/android-targets.json",
             "app/src/main/assets/china-rules", ".github/scripts/native-artifact.py",
             ".github/workflows/verify.yml", ".github/workflows/linux-host.yml",
             ".github/workflows/release.yml", ".github/scripts/release_inputs.py"]
    tree = subprocess.check_output(["git", "ls-files", "--stage", "-z", "--", *paths])
    digest = hashlib.sha256(tree)
    digest.update(json.dumps([prefix, inputs, ENV.get("ImageVersion")], sort_keys=True).encode())
    return f"{prefix}-{digest.hexdigest()}"


def find_release(name):
    repo = int(ENV["GITHUB_REPOSITORY_ID"])
    current = int(ENV["GITHUB_RUN_ID"])
    for item in api(f"artifacts?name={name}&per_page=10")["artifacts"]:
        origin = item.get("workflow_run") or {}
        if (item["name"] != name or item["expired"] or not item.get("digest")
                or origin.get("repository_id") != repo or origin.get("head_repository_id") != repo
                or origin.get("head_branch") != "main" or origin["id"] >= current):
            continue
        run = api(f"runs/{origin['id']}")
        if (run["path"] == ".github/workflows/release.yml" and run["event"] == "push"
                and run["head_branch"] == "main" and run["head_sha"] == origin["head_sha"]
                and run["status"] == "completed"):
            if run["conclusion"] == "success":
                return item
            artifacts, record = prior_tasks(run)
            if (name.partition("-")[0] in record.get("native", [])
                    and artifacts.get(name, {}).get("id") == item["id"]):
                return item
    return None


def restore(name, dest, files):
    if ENV["GITHUB_REF"] != "refs/heads/main" or ENV["GITHUB_EVENT_NAME"] != "push":
        return False
    try:
        item = find_release(name)
        if not item:
            return False
        contents = list(read_files(item))
    except (subprocess.SubprocessError, FileNotFoundError, json.JSONDecodeError) as error:
        print(f"::warning::Release lookup unavailable ({type(error).__name__}); rebuilding")
        return False

    if sorted(filename for filename, _ in contents) != sorted(files):
        raise ValueError("Unexpected native archive layout")
    dest.mkdir(parents=True, exist_ok=False)
    for filename, data in contents:
        if not 0 < len(data) <= files[filename]:
            raise ValueError(f"Invalid size: {filename}")
        with (dest / filename).open("xb") as stream:
            stream.write(data)
    print(f"Reusing {name} from release run {item['workflow_run']['id']} (artifact {item['id']})")
    return True


def main(target):
    prefix, dest, files, inputs = linux_target() if target == "linux" else android_target(target)
    name = artifact_name(prefix, inputs)
    hit = restore(name, dest, files)
    if not hit:
        print(f"Building {name} from source")
    with open(ENV["GITHUB_OUTPUT"], "a", encoding="utf-8") as output:
        output.write(f"name={name}\nhit={str(hit).lower()}\n")


if __name__ == "__main__":
    main(sys.argv[1])
