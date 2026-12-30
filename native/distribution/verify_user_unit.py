"""Static systemd parser check in a throwaway HOME. No manager or host is run."""

from pathlib import Path
import os
import subprocess
import sys
import tempfile

from layout import IDENTITY, ROOT, SLOTS, UNIT, exclusive, identity_file, render_unit
from release import PROGRAM


def check():
    if sys.platform != "linux" or os.geteuid() == 0:
        raise RuntimeError("run as an ordinary Linux user")
    with tempfile.TemporaryDirectory(dir="/tmp", prefix="dalapp-unit-") as folder:
        root = Path(folder)
        if root.resolve() != root or root.parent != Path("/tmp") or not root.name.startswith("dalapp-unit-"):
            raise RuntimeError("unexpected temporary path")
        token = "0" * 64 + "-amd64-" + "1" * 32
        unit = root / UNIT
        unit.write_text(render_unit(token), encoding="utf-8")
        (root / ROOT).mkdir(mode=0o700, parents=True)
        exclusive(root / IDENTITY, identity_file("2" * 32))
        slot = root / SLOTS / token
        slot.mkdir(mode=0o700, parents=True)
        # verify requires an executable at the expanded path even for a syntax
        # check. This inert stand-in is NEVER submitted to release verification.
        (slot / PROGRAM).symlink_to("/usr/bin/false")
        env = {"HOME": folder, "XDG_RUNTIME_DIR": folder, "PATH": "/usr/bin:/bin",
               "SYSTEMD_UNIT_PATH": folder + ":", "LC_ALL": "C"}
        subprocess.run(["/usr/bin/systemd-analyze", "--user", "--man=no", "--generators=no",
                        "verify", str(unit)], env=env, cwd=root, check=True, timeout=20)


if __name__ == "__main__":
    check()
