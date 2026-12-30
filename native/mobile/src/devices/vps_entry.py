# Only compile-time sources pinned in the authenticated exec command become
# imports. The next record is always data; it cannot choose a file or module.
import hashlib
import json
import os
from pathlib import Path
import sys
import tempfile

os.umask(0o077)
sys.dont_write_bytecode = True
if sys.version_info < (3, 9):
    raise SystemExit(1)
expected = "@SOURCES@"
print(expected, flush=True)
source = sys.stdin.buffer.readline(256 * 1024)
if not source.endswith(b"\n") or hashlib.sha256(source[:-1]).hexdigest() != expected:
    raise SystemExit(1)
with tempfile.TemporaryDirectory(dir="/tmp", prefix="dalapp-manager-") as folder:
    for name, text in json.loads(source).items():
        (Path(folder) / name).write_bytes(text.encode())
    sys.path.insert(0, folder)
    import phone
    phone.main()
