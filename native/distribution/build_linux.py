"""Build both isolated Linux host candidates offline. Run under Linux/WSL, not Windows Python."""

import argparse
from pathlib import Path
import json
import os
import platform
import re
import shutil
import subprocess
import sys
import tempfile

import release as r
from rehearsal import exclusive

BASE = Path(__file__).absolute().parent
NATIVE = BASE.parent
TARGETS = {"amd64": "x86_64-unknown-linux-gnu", "arm64": "aarch64-unknown-linux-gnu"}
MAX_INPUT = 64 * 1024 * 1024
READY = "ready"
RUN_NAME = re.compile(r"[a-z0-9][a-z0-9-]{0,31}")


def planned_run(name):
    r.require(RUN_NAME.fullmatch(name), "RUN_NAME")
    return r.unsymlinked_dir(BASE) / f".candidate-{name}"


def staged_apk(root, products):
    """Stage only bytes from this invocation's two successful Cargo builds."""
    # Pin the Cargo bytes before any copy; verification below rereads the staged files.
    raw = r.manifest_for(products)
    apk = root / r.APK_ROOT
    payload = r.apk_payload(apk)
    apk.mkdir(mode=0o700)
    payload.parent.mkdir(mode=0o700)
    payload.mkdir(mode=0o700)
    for arch, data in products.items():
        exclusive(payload / r.filename(arch), data)
    exclusive(payload / r.MANIFEST, raw)
    pin = r.digest(raw)
    r.verify_assets(apk, pin)
    return pin


def copy_inputs(origin, destination, inputs, *, preserve_executable=False):
    fingerprints = {}
    for original in sorted(inputs):
        name = original.relative_to(origin)
        data = r.read_file(original, MAX_INPUT, allow_empty=True)
        dest = destination / name
        dest.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
        with dest.open("xb") as handle:
            handle.write(data)
        # Normalize workspace modes across DrvFS and native Linux. Preserve the vendor
        # executable bit only because a vendored crate itself may ship an executable tool.
        executable = preserve_executable and bool(original.stat().st_mode & 0o111)
        dest.chmod(0o700 if executable else 0o600)
        fingerprints[name.as_posix()] = {"sha256": r.digest(data), "executable": executable}
    return r.digest(r.canonical(fingerprints))


def tree_files(root):
    # Refuse links in the dependency/source tree instead of following them.
    for entry in sorted(r.unsymlinked_dir(root).iterdir()):
        if entry.is_dir() and not entry.is_symlink():
            yield from tree_files(entry)
        else:
            yield entry


def snapshot_source(destination):
    # The isolated workspace uses direct-member manifests and their src/ inputs.
    # Never copy target/, test output, dotfiles, Cargo configuration or app data.
    inputs = [NATIVE / "Cargo.toml", NATIVE / "Cargo.lock"]
    for child in sorted(NATIVE.iterdir()):
        if child.name.startswith(".") or not (child / "Cargo.toml").is_file():
            continue
        inputs.append(child / "Cargo.toml")
        if (child / "build.rs").exists():
            inputs.append(child / "build.rs")
        inputs.extend(tree_files(child / "src"))
    # Probe's compile-time synthetic input is outside src/ in the current workspace.
    inputs.append(NATIVE / "probe/fixtures/week.json")
    fingerprint = copy_inputs(NATIVE, destination, inputs)
    return {"source_tree_sha256": fingerprint, "cargo_lock_sha256": r.digest((destination / "Cargo.lock").read_bytes())}


def snapshot_vendor(origin, destination):
    origin = r.unsymlinked_dir(origin)
    crates = sorted(origin.iterdir())
    r.require(crates and all((entry / "Cargo.toml").is_file() and (entry / ".cargo-checksum.json").is_file()
                             for entry in crates), "VENDOR_LAYOUT")
    return copy_inputs(origin, destination, (file for crate in crates for file in tree_files(crate)),
                       preserve_executable=True)


def capture(command, env, cwd):
    return subprocess.run([str(item) for item in command], env=env, cwd=cwd, check=True,
                          text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT).stdout.strip()


def compiler_tools(path, native):
    names = {"cargo": ("cargo",), "rustc": ("rustc",)}
    for arch, triple in TARGETS.items():
        prefix = triple.replace("-unknown", "")
        names[f"{arch}-cc"] = (f"{prefix}-gcc",) + (("cc", "gcc") if arch == native else ())
        names[f"{arch}-ar"] = (f"{prefix}-ar",) + (("ar",) if arch == native else ())
    tools = {key: next((found for name in choices if (found := shutil.which(name, path=path))), None)
             for key, choices in names.items()}
    missing = ["/".join(names[key]) for key in tools if tools[key] is None]
    r.require(not missing, "MISSING_LINUX_TOOLS: " + ", ".join(missing))
    return tools


def preflight(env, work):
    native = r.kernel_arch(platform.system(), platform.machine())
    tools = compiler_tools(env["PATH"], native)
    probes = {"cargo": ["-Vv"], "rustc": ["-Vv"]}
    for arch in TARGETS:
        probes[f"{arch}-cc"] = ["--version"]
        probes[f"{arch}-ar"] = ["--version"]
    for key in ("cargo", "rustc"):
        r.require(Path(tools[key]).resolve(strict=True).name != "rustup", "USE_INSTALLED_TOOLCHAIN_BIN")
    versions = {}
    for key, args in probes.items():
        versions[key] = {"path": tools[key], "version": capture([tools[key], *args], env, work)}
    for arch, target in TARGETS.items():
        std = Path(capture([tools["rustc"], "--print", "target-libdir", "--target", target], env, work))
        r.require(std.is_absolute() and any(std.glob("libstd-*.rlib")), f"MISSING_RUST_TARGET: {target}")
        cc_target = capture([tools[f"{arch}-cc"], "-dumpmachine"], env, work)
        r.require(cc_target.split("-", 1)[0] == target.split("-", 1)[0] and cc_target.endswith("linux-gnu"),
                  f"LINKER_TARGET: {target}: {cc_target}")
    return tools, versions


def compile_both(work, run, vendor, tool_bin):
    # Cargo searches parent .cargo directories before CARGO_HOME; refuse external
    # configuration instead of inheriting wrappers, registries, or compiler flags.
    for ancestor in work.parents:
        for name in ("config", "config.toml"):
            r.require(not os.path.lexists(ancestor / ".cargo" / name), "ANCESTOR_CARGO_CONFIG")
    path = os.pathsep.join((str(r.unsymlinked_dir(tool_bin)), "/usr/bin", "/bin"))
    env = {"PATH": path, "LC_ALL": "C", "TZ": "UTC", "SOURCE_DATE_EPOCH": "0", "ZERO_AR_DATE": "1",
           "CARGO_NET_OFFLINE": "true", "CARGO_INCREMENTAL": "0", "RUSTUP_AUTO_INSTALL": "0",
           "GIT_CONFIG_NOSYSTEM": "1", "GIT_CONFIG_GLOBAL": "/dev/null",
           "CARGO_ENCODED_RUSTFLAGS": f"--remap-path-prefix={work}=/dalapp-candidate"}
    for key in ("HOME", "CARGO_HOME", "RUSTUP_HOME", "TMPDIR"):
        directory = work / key.lower()
        directory.mkdir(mode=0o700)
        env[key] = str(directory)
    tools, versions = preflight(env, work)
    exclusive(run / "toolchain.json", r.canonical(versions))
    source = work / "source"
    vendored = work / "vendor"
    inputs = snapshot_source(source)
    inputs["vendor_tree_sha256"] = snapshot_vendor(vendor, vendored)
    exclusive(run / "inputs.json", r.canonical(inputs))
    config = ('[source.crates-io]\nreplace-with = "dalapp-vendored"\n'
              '[source.dalapp-vendored]\ndirectory = ' + json.dumps(str(vendored), ensure_ascii=False) + '\n')
    (Path(env["CARGO_HOME"]) / "config.toml").write_text(config, encoding="utf-8")
    products, commands = {}, {}
    for arch, target in TARGETS.items():
        target_dir = work / ("target-" + arch)
        target_dir.mkdir(mode=0o700)
        cc, ar = tools[f"{arch}-cc"], tools[f"{arch}-ar"]
        key = target.replace("-", "_")
        target_env = dict(env, RUSTC=tools["rustc"], CARGO_TARGET_DIR=str(target_dir),
                          **{f"CARGO_TARGET_{key.upper()}_LINKER": cc, f"CC_{key}": cc, f"AR_{key}": ar})
        args = [tools["cargo"], "build", "--release", "--offline", "--locked", "--manifest-path", "Cargo.toml",
                "--package", r.PROGRAM, "--bin", r.PROGRAM, "--target", target]
        commands[arch] = {"argv": args, "target": target, "cc": cc, "ar": ar, "log": f"{arch}.log"}
        with (run / commands[arch]["log"]).open("xb") as log:
            log.write(r.canonical(commands[arch]))
            log.flush()
            subprocess.run(args, cwd=source, env=target_env, check=True, stdout=log, stderr=subprocess.STDOUT)
        # Cargo can hardlink this binary to deps/. Read it from the *fresh private* target dir;
        # delivered files are new writes, and the release verifier rejects external hardlinks.
        data = r.read_file(target_dir / target / "release" / r.PROGRAM, r.MAX_BINARY, allow_hardlinks=True)
        r.metadata(arch, data)
        products[arch] = data
    return products, {"schema": 1, "inputs": inputs, "commands": commands, "toolchain": versions}


def build(name, vendor, tool_bin):
    r.require(sys.platform == "linux" and os.geteuid() != 0, "USE_ORDINARY_LINUX_USER")
    r.require(set(TARGETS) == set(r.MACHINE), "TARGET_SET")
    run = planned_run(name)
    # Claim a brand-new directory. There is no overwrite, reuse, or arbitrary output destination.
    run.mkdir(mode=0o700)
    print(f"run: {run}", file=sys.stderr, flush=True)
    pending = run / ".staging"
    try:
        with tempfile.TemporaryDirectory(dir="/tmp", prefix="dalapp-linux-build-") as folder:
            products, audit = compile_both(Path(folder), run, vendor, tool_bin)
        pending.mkdir(mode=0o700)
        pin = staged_apk(pending, products)
        exclusive(pending / "build.json", r.canonical(dict(audit, manifest_sha256=pin)))
        # The run was exclusively reserved above. No consumer path exists before this
        # same-filesystem rename, and no cleanup runs after this publication point.
        r.require(not os.path.lexists(run / READY), "OUTPUT_EXISTS")
        pending.rename(run / READY)
    except (r.Invalid, OSError, subprocess.CalledProcessError) as exc:
        detail = exc.stdout if isinstance(exc, subprocess.CalledProcessError) and exc.stdout else str(exc)
        if pending.is_dir():
            try:
                shutil.rmtree(r.unsymlinked_dir(pending))  # Only this invocation's fresh stage.
            except (r.Invalid, OSError) as cleanup:
                detail += f"\nSTAGING_CLEANUP: {cleanup}"
        exclusive(run / "failed.txt", (detail + "\n").encode("utf-8"))
        raise r.Invalid(detail) from None
    return run / READY, pin


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("name", help="fresh run name (lowercase letters, digits and hyphens)")
    parser.add_argument("--vendor", type=Path, required=True, help="existing offline Cargo vendor directory; never fetched")
    parser.add_argument("--tool-bin", type=Path, default=Path("/usr/bin"),
                        help="installed Linux toolchain bin directory; /usr/bin also searched (no rustup shims)")
    args = parser.parse_args()
    try:
        ready, pin = build(args.name, args.vendor, args.tool_bin)
    except (r.Invalid, OSError) as exc:
        parser.exit(1, f"{exc}\n")
    print(f"APK input (contents verified; binaries not executed): {ready / r.APK_ROOT}")
    print(f"manifest SHA-256: {pin}")


if __name__ == "__main__":
    main()
