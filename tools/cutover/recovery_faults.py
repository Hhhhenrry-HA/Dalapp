"""Run the installed host against a disposable copy, never the running owner's root."""
from contextlib import contextmanager
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile


def require(condition, stage):
    if not condition:
        raise RuntimeError(stage)


def call(program, action, path, payload=None, reject=False):
    command = [program, action, path]
    result = subprocess.run(command, input=payload or b"", capture_output=True, timeout=90)
    reply = json.loads(result.stdout)
    if reject:
        require(result.returncode == 1 and set(reply) == {"error"} and reply["error"], action + ": unsafe success")
        return reply["error"]
    require(not result.returncode and "ok" in reply, action + ": fresh recovery failed")
    return reply["ok"]


@contextmanager
def unavailable(item, alternate):
    require(item.exists() and not item.is_symlink() and not os.path.lexists(alternate), "fixture collision")
    item.rename(alternate)
    try:
        yield
    finally:
        require(not os.path.lexists(item), "created a replacement for missing data")
        alternate.rename(item)


def no_space(program, parent, payload):
    # A private, tiny RAM filesystem. Never fill the runner's real volume.
    volume = parent / "volume"
    volume.mkdir(mode=0o700)
    options = f"nodev,nosuid,noexec,size=64k,mode=0700,uid={os.getuid()}"
    subprocess.run(["sudo", "-n", "mount", "-t", "tmpfs", "-o", options, "tmpfs", volume],
                   timeout=15, check=True)
    try:
        stats = os.statvfs(volume)
        require(os.path.ismount(volume) and 0 < stats.f_blocks * stats.f_frsize <= 65536,
                "incorrect private volume size")
        target = volume / "limited"
        require(call(program, "restore-copy", target, payload, reject=True) == "storage",
                "unexpected refusal on full disk")
        require(not os.path.lexists(target), "failed restore left a partial home")
    finally:
        subprocess.run(["sudo", "-n", "umount", volume], timeout=15, check=True)


def exercise(program, parent, payload):
    original = json.loads(payload)
    receipt = original["receipt"]
    archive = Path(original["file"])

    def unchanged():
        with archive.open("rb") as stream:
            require(hashlib.file_digest(stream, "sha256").hexdigest() == receipt["archive_sha256"],
                    "source backup changed")

    unchanged()
    if sys.platform == "linux":
        no_space(program, parent, payload)
        unchanged()

    root = parent / "isolated"
    restored = call(program, "restore-copy", root, payload)["summary"]
    identity = call(program, "check-home", root)
    require(identity["home"] == restored["imported_home"] != receipt["source_home"], "unexpected identity")
    if sys.platform == "linux":
        require((root / "home/home.sqlite").stat().st_size > 65536, "fixture fits the limited volume")

    for name, absent in (("owner.key", "missing"), ("home", "partial")):
        with unavailable(root / name, root / absent):
            call(program, "check-home", root, reject=True)
            call(program, "init", root, reject=True)
            require(call(program, "restore-copy", root, payload, reject=True) == "conflict",
                    "restore did not preserve occupied root")
        require(call(program, "check-home", root) == identity, "home changed after recovery")
        unchanged()
    print(f"recovery-safe platform={sys.platform} missing-key=refused partial=refused "
          f"reopen=confirmed archive={receipt['archive_sha256']}")
    with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as stream:
        stream.write("### Recovery on " + sys.platform + "\n\n")
        stream.write("Missing owner key and unpublished directory refused; original identity reopened.\n\n")
        if sys.platform == "linux":
            print("recovery-safe tmpfs=65536 storage=refused destination=clean")
            stream.write("Private 64 KiB tmpfs: insufficient capacity refused; fresh restore passed.\n\n")
        stream.write("Original archive: `" + receipt["archive_sha256"] + "`\n\n")


if __name__ == "__main__":
    require(os.environ.get("GITHUB_ACTIONS") == "true" and
            os.environ.get("RUNNER_ENVIRONMENT") == "github-hosted" and
            (os.environ.get("GITHUB_EVENT_NAME") == "workflow_dispatch" or
             os.environ.get("GITHUB_EVENT_NAME") == "push" and os.environ.get("GITHUB_REF") == "refs/heads/main"), "disposable VM only")
    with tempfile.TemporaryDirectory(dir=os.environ["RUNNER_TEMP"]) as folder:
        exercise(Path(sys.argv[1]), Path(folder).resolve(), sys.stdin.buffer.read())
