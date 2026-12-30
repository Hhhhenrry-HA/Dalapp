"""Generate and verify an offline Dalapp Linux candidate release (stdlib only)."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import stat
import struct
import sys
from typing import NamedTuple


class LinuxTarget(NamedTuple):
    cpu: str
    machine: int
    loader: str

    @property
    def triple(self):
        return self.cpu + "-unknown-linux-gnu"


TARGETS = {
    "amd64": LinuxTarget("x86_64", 62, "/lib64/ld-linux-x86-64.so.2"),
    "arm64": LinuxTarget("aarch64", 183, "/lib/ld-linux-aarch64.so.1"),
}
MACHINE = {arch: target.machine for arch, target in TARGETS.items()}
KERNEL_ARCH = {alias: arch for arch, target in TARGETS.items() for alias in (arch, target.cpu)}
PROGRAM = "dalapp-host"
MANIFEST = "manifest.json"
APK_ROOT = "apk"
APK_ASSETS = "assets"
APK_NAMESPACE = f"{PROGRAM}-linux"
MAX_BINARY = 128 * 1024 * 1024
MAX_MANIFEST = 4096
SHA256 = re.compile(r"[a-f0-9]{64}")


class Invalid(ValueError):
    pass


def require(condition, code):
    if not condition:
        raise Invalid(code)


def digest(data):
    return hashlib.sha256(data).hexdigest()


def canonical(value):
    return (json.dumps(value, sort_keys=True, separators=(",", ":"), ensure_ascii=True) + "\n").encode("ascii")


def filename(arch):
    require(arch in MACHINE, "ARCH")
    return f"{PROGRAM}-linux-{arch}"


def kernel_arch(os_name, machine):
    require(os_name == "Linux" and machine in KERNEL_ARCH, "PLATFORM")
    return KERNEL_ARCH[machine]


def reparse(info):
    return bool(getattr(info, "st_file_attributes", 0) & stat.FILE_ATTRIBUTE_REPARSE_POINT)


def unsymlinked_dir(path):
    path = Path(path).absolute()
    require(".." not in path.parts, "DIR")
    for directory in (*reversed(path.parents), path):
        info = directory.lstat()
        require(stat.S_ISDIR(info.st_mode) and not reparse(info), "DIR")
    return path


def regular(info, *, allow_hardlinks=False):
    return stat.S_ISREG(info.st_mode) and (allow_hardlinks or info.st_nlink == 1) and not reparse(info)


def read_file(path, limit, *, allow_hardlinks=False, allow_empty=False):
    path = Path(path).absolute()
    unsymlinked_dir(path.parent)
    before = path.lstat()
    is_regular = lambda info: regular(info, allow_hardlinks=allow_hardlinks)
    require(is_regular(before) and (0 if allow_empty else 1) <= before.st_size <= limit, "FILE")
    flags = os.O_RDONLY | getattr(os, "O_BINARY", 0) | getattr(os, "O_NOFOLLOW", 0) | getattr(os, "O_NONBLOCK", 0)
    with os.fdopen(os.open(path, flags), "rb") as stream:
        opened = os.fstat(stream.fileno())
        require(is_regular(opened) and os.path.samestat(before, opened), "FILE_CHANGED")
        data = stream.read(limit + 1)
        after = os.fstat(stream.fileno())
        named = path.lstat()
    # Compare time stamps from the same API: Windows path and handle stat can differ in precision.
    require(is_regular(after) and is_regular(named) and os.path.samestat(after, named)
            and len(data) == before.st_size == opened.st_size == after.st_size == named.st_size
            and (opened.st_mtime_ns, opened.st_ctime_ns) == (after.st_mtime_ns, after.st_ctime_ns)
            and (before.st_mtime_ns, before.st_ctime_ns) == (named.st_mtime_ns, named.st_ctime_ns), "FILE_CHANGED")
    return data


def elf_arch(data, *, runtime=False):
    """Inspect executable ELF64-LE bytes, not filename, uname, or section labels."""
    require(len(data) >= 64 and data[:7] == b"\x7fELF\x02\x01\x01" and data[7] in (0, 3), "ELF_HEADER")
    kind, machine, version, entry, phoff, _, _, ehsize, phsize, phnum, *_ = struct.unpack_from("<HHIQQQIHHHHHH", data, 16)
    require(kind in (2, 3) and version == 1 and entry > 0 and ehsize == 64 and phsize == 56
            and 0 < phnum < 65535 and 64 <= phoff <= len(data) - phsize * phnum, "ELF_PROGRAM_HEADERS")
    require(machine in MACHINE.values(), "ELF_MACHINE")
    arch = next(arch for arch, value in MACHINE.items() if value == machine)
    has_entry = has_interpreter = False
    for i in range(phnum):
        typ, flags, offset, vaddr, _, size, memsz, align = struct.unpack_from("<IIQQQQQQ", data, phoff + i * phsize)
        if typ == 1:  # PT_LOAD; require the entry in file-backed executable bytes.
            require(offset <= len(data) and size <= len(data) - offset and memsz >= size
                    and vaddr + memsz <= 1 << 64
                    and (align <= 1 or (align & (align - 1) == 0 and offset % align == vaddr % align)), "ELF_LOAD")
            has_entry |= bool(flags & 1 and vaddr <= entry < vaddr + size)
        elif typ == 3:  # PT_INTERP; validate bounds, and reject known Android loaders.
            require(not has_interpreter and 2 <= size <= 4096 and offset <= len(data) - size, "ELF_INTERPRETER")
            interpreter = data[offset:offset + size]
            require(interpreter.startswith(b"/") and interpreter.endswith(b"\0") and b"\0" not in interpreter[:-1]
                    and not interpreter.startswith((b"/system/", b"/apex/")), "ELF_INTERPRETER")
            if runtime:
                require(interpreter == TARGETS[arch].loader.encode("ascii") + b"\0", "ELF_GNU_LOADER")
            has_interpreter = True
    require(has_entry, "ELF_ENTRY")
    require(not runtime or has_interpreter, "ELF_GNU_LOADER")
    return arch


def metadata(arch, data):
    require(0 < len(data) <= MAX_BINARY, "ARTIFACT_SIZE")
    require(elf_arch(data) == arch, "ARCH_MISMATCH")
    return {"file": filename(arch), "size": len(data), "sha256": digest(data)}


def manifest_for(products):
    require(set(products) == set(MACHINE), "TARGET_SET")
    return canonical({"schema": 1, "program": PROGRAM, "os": "linux", "targets": {
        arch: metadata(arch, products[arch]) for arch in MACHINE}})


def generate(source):
    source = unsymlinked_dir(source)
    return manifest_for({arch: read_file(source / filename(arch), MAX_BINARY) for arch in MACHINE})


def read_manifest(raw, pin):
    require(isinstance(pin, str) and SHA256.fullmatch(pin) and len(raw) <= MAX_MANIFEST and digest(raw) == pin,
            "MANIFEST_PIN")
    try:
        value = json.loads(raw)
    except (ValueError, RecursionError):
        raise Invalid("MANIFEST_FORMAT") from None
    require(isinstance(value, dict) and set(value) == {"schema", "program", "os", "targets"}
            and type(value["schema"]) is int and value["schema"] == 1 and value["program"] == PROGRAM
            and value["os"] == "linux" and isinstance(value["targets"], dict)
            and set(value["targets"]) == set(MACHINE), "MANIFEST_SCHEMA")
    for arch, expected in value["targets"].items():
        require(isinstance(expected, dict) and set(expected) == {"file", "size", "sha256"}
                and expected["file"] == filename(arch) and type(expected["size"]) is int
                and 0 < expected["size"] <= MAX_BINARY and isinstance(expected["sha256"], str)
                and SHA256.fullmatch(expected["sha256"]), "MANIFEST_TARGET")
    require(canonical(value) == raw, "MANIFEST_CANONICAL")  # Also rejects duplicate JSON keys.
    return value["targets"]


def verify_target(source, arch, expected):
    data = read_file(Path(source) / filename(arch), MAX_BINARY)
    require(metadata(arch, data) == expected, "ARTIFACT_MISMATCH")
    return data


def verify(source, raw, pin):
    for arch, expected in read_manifest(raw, pin).items():
        verify_target(source, arch, expected)


def verify_selected(source, raw, pin, arch):
    filename(arch)
    return verify_target(source, arch, read_manifest(raw, pin)[arch])


def apk_payload(apk_root):
    return Path(apk_root) / APK_ASSETS / APK_NAMESPACE


def verify_assets(apk_root, pin):
    """Verify an exact standalone APK input tree (not a built or signed APK)."""
    apk_root = unsymlinked_dir(apk_root)
    require(apk_root.name == APK_ROOT, "APK_LAYOUT")
    payload = apk_payload(apk_root)
    for directory, names in ((apk_root, {APK_ASSETS}),
                             (payload.parent, {APK_NAMESPACE}),
                             (payload, {MANIFEST, *(filename(arch) for arch in MACHINE)})):
        require({entry.name for entry in unsymlinked_dir(directory).iterdir()} == names, "APK_LAYOUT")
    verify(payload, read_file(payload / MANIFEST, MAX_MANIFEST), pin)


def verify_evidence(evidence, pin):
    checks = {"runtime", "ready_peer", "enabled_with_linger", "refused_live_replacement",
              "graceful_exit", "restarted_after_crash", "retained_assistant_after_reinstall",
              "isolated_restore", "web_portal"}
    seen = set()
    frontend = None
    for report in unsymlinked_dir(evidence).iterdir():
        raw = read_file(report, MAX_MANIFEST)
        try:
            value = json.loads(raw)
        except ValueError:
            raise Invalid("EVIDENCE_FORMAT") from None
        require(isinstance(value, dict) and set(value) == {"arch", "manifest", "frontend", *checks}
                and canonical(value) == raw and value["manifest"] == pin
                and isinstance(value["arch"], str) and value["arch"] in TARGETS
                and value["arch"] not in seen and all(value[key] is True for key in checks), "EVIDENCE")
        require(isinstance(value["frontend"], str) and SHA256.fullmatch(value["frontend"])
                and frontend in (None, value["frontend"]), "FRONTEND_MISMATCH")
        frontend = value["frontend"]
        seen.add(value["arch"])
    require(seen == set(TARGETS), "EVIDENCE_TARGETS")
    return frontend


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("generate").add_argument("source", type=Path)
    accept = commands.add_parser("verify")
    accept.add_argument("source", type=Path)
    accept.add_argument("manifest", type=Path)
    accept.add_argument("pin")
    assets = commands.add_parser("verify-assets", help="verify APK input files, not execution or a signed APK")
    assets.add_argument("apk_root", type=Path)
    assets.add_argument("pin")
    assets.add_argument("--evidence", type=Path, help="also require native service receipts for this exact pair")
    args = parser.parse_args()
    try:
        if args.command == "generate":
            sys.stdout.buffer.write(generate(args.source))
        elif args.command == "verify-assets":
            verify_assets(args.apk_root, args.pin)
            if args.evidence:
                verify_evidence(args.evidence, args.pin)
            print("APK asset contents verified; binaries not executed.")
        else:
            verify(args.source, read_file(args.manifest, MAX_MANIFEST), args.pin)
    except (Invalid, OSError) as error:
        parser.exit(1, (str(error) if isinstance(error, Invalid) else "IO") + "\n")


if __name__ == "__main__":
    main()
