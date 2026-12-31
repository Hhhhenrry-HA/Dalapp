"""Build the Linux host offline or combine two independently rebuilt native products."""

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
from layout import exclusive

BASE = Path(__file__).absolute().parent
NATIVE = BASE.parent
TARGETS = {arch: target.triple for arch, target in r.TARGETS.items()}
MAX_INPUT = 64 * 1024 * 1024
READY = "ready"
INSTALLER = ("hostctl.py", "layout.py", "release.py", "linux_runtime.py", "user_service.py",
             "dalapp-host.service.in", "family.py", "owner_archive.py", "README.md")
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
    # Preserve the Cargo target layout for every member. Cargo resolves the
    # workspace even when only dalapp-host is selected for compilation.
    # Never copy target/, test output, dotfiles, Cargo configuration or app data.
    inputs = [NATIVE / "Cargo.toml", NATIVE / "Cargo.lock"]
    for child in sorted(NATIVE.iterdir()):
        if child.name.startswith(".") or not (child / "Cargo.toml").is_file():
            continue
        inputs.append(child / "Cargo.toml")
        if (child / "build.rs").exists():
            inputs.append(child / "build.rs")
        inputs.extend(tree_files(child / "src"))
        for directory in ("examples", "tests", "benches"):
            if (child / directory).is_dir():
                inputs.extend(file for file in tree_files(child / directory) if file.suffix == ".rs")
    # Compile-time inputs outside member src/: the SSH manager embedded in
    # the phone and Probe's synthetic example.
    inputs.extend(NATIVE / "distribution" / name for name in (*INSTALLER, "phone.py", "phone_switch.py", "root_bridge.py")
                  if name != "README.md")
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


def compiler_tools(path, native, targets):
    names = {"cargo": ("cargo",), "rustc": ("rustc",)}
    for arch, triple in targets.items():
        prefix = triple.replace("-unknown", "")
        names[f"{arch}-cc"] = (f"{prefix}-gcc",) + (("cc", "gcc") if arch == native else ())
        names[f"{arch}-ar"] = (f"{prefix}-ar",) + (("ar",) if arch == native else ())
    tools = {key: next((found for name in choices if (found := shutil.which(name, path=path))), None)
             for key, choices in names.items()}
    missing = ["/".join(names[key]) for key in tools if tools[key] is None]
    r.require(not missing, "MISSING_LINUX_TOOLS: " + ", ".join(missing))
    return tools


def preflight(env, work, targets):
    native = r.kernel_arch(platform.system(), platform.machine())
    tools = compiler_tools(env["PATH"], native, targets)
    probes = {"cargo": ["-Vv"], "rustc": ["-Vv"]}
    for arch in targets:
        probes[f"{arch}-cc"] = ["--version"]
        probes[f"{arch}-ar"] = ["--version"]
    for key in ("cargo", "rustc"):
        r.require(Path(tools[key]).resolve(strict=True).name != "rustup", "USE_INSTALLED_TOOLCHAIN_BIN")
    versions = {}
    for key, args in probes.items():
        versions[key] = {"path": tools[key], "version": capture([tools[key], *args], env, work)}
    for arch, target in targets.items():
        std = Path(capture([tools["rustc"], "--print", "target-libdir", "--target", target], env, work))
        r.require(std.is_absolute() and any(std.glob("libstd-*.rlib")), f"MISSING_RUST_TARGET: {target}")
        cc_target = capture([tools[f"{arch}-cc"], "-dumpmachine"], env, work)
        r.require(cc_target.split("-", 1)[0] == target.split("-", 1)[0] and cc_target.endswith("linux-gnu"),
                  f"LINKER_TARGET: {target}: {cc_target}")
    return tools, versions


def compile_targets(work, run, vendor, tool_bin, targets):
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
    tools, versions = preflight(env, work, targets)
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
    for arch, target in targets.items():
        target_dir = work / ("target-" + arch)
        target_dir.mkdir(mode=0o700)
        cc, ar = tools[f"{arch}-cc"], tools[f"{arch}-ar"]
        key = target.replace("-", "_")
        target_env = dict(env, RUSTC=tools["rustc"], CARGO_TARGET_DIR=str(target_dir),
                          **{f"CARGO_TARGET_{key.upper()}_LINKER": cc, f"CC_{key}": cc, f"AR_{key}": ar,
                             f"CFLAGS_{key}": f"-ffile-prefix-map={work}=/dalapp-candidate"})
        args = [tools["cargo"], "build", "--release", "--offline", "--locked", "--manifest-path", "Cargo.toml",
                "--package", r.PROGRAM, "--bin", r.PROGRAM, "--target", target]
        commands[arch] = {"argv": args, "target": target, "cc": cc, "ar": ar, "log": f"{arch}.log"}
        with (run / commands[arch]["log"]).open("x+b") as log:
            log.write(r.canonical(commands[arch]))
            log.flush()
            try:
                subprocess.run(args, cwd=source, env=target_env, check=True, stdout=log, stderr=subprocess.STDOUT)
            except subprocess.CalledProcessError as error:
                # The isolated source disappears with the worker. Preserve the full
                # log in this run and include the actual Cargo error in failed.txt.
                log.seek(max(0, log.tell() - 32768))
                tail = log.read().decode("utf-8", errors="replace").strip()
                raise r.Invalid(f"{run.name}/{arch}: {error}\n{tail}") from None
        # Cargo can hardlink this binary to deps/. Read it from the *fresh private* target dir;
        # delivered files are new writes, and the release verifier rejects external hardlinks.
        data = r.read_file(target_dir / target / "release" / r.PROGRAM, r.MAX_BINARY, allow_hardlinks=True)
        r.require(r.elf_arch(data, runtime=True) == arch, "BUILD_TARGET")
        products[arch] = data
    return products, {"inputs": inputs, "commands": commands, "toolchain": versions}


def rebuild(run, vendor, tool_bin, native_only):
    arch = r.kernel_arch(platform.system(), platform.machine())
    targets = {arch: TARGETS[arch]} if native_only else TARGETS

    # Do not share Cargo output, a mutable vendor snapshot or a build cache.
    def once(logs):
        logs.mkdir(mode=0o700)
        with tempfile.TemporaryDirectory(dir="/tmp", prefix="dalapp-linux-build-") as folder:
            return compile_targets(Path(folder), logs, vendor, tool_bin, targets)

    products, audit = once(run / "first")
    repeated, second = once(run / "second")
    r.require(audit == second, "BUILD_INPUT_CHANGED")
    r.require(products == repeated, "NON_REPRODUCIBLE")

    def outputs(files):
        return {name: r.metadata(name, data) for name, data in files.items()}

    return products, {"schema": 1, "native": arch, "first": outputs(products), "second": outputs(repeated), **audit}


def combine(source):
    """Join only this checkout's byte-identical, native GNU builds."""
    with tempfile.TemporaryDirectory(dir="/tmp", prefix="dalapp-linux-inputs-") as folder:
        expected = snapshot_source(Path(folder))
    return verified_pair(source, expected)


def verified_pair(source, expected):
    source = r.unsymlinked_dir(source)
    products, reports = {}, {}
    vendor = None
    for arch, triple in TARGETS.items():
        folder = source / arch
        raw = r.read_file(folder / "build.json", 64 * 1024)
        report = json.loads(raw)
        data = r.read_file(folder / r.filename(arch), r.MAX_BINARY)
        r.require(r.elf_arch(data, runtime=True) == arch, "BUILD_TARGET")
        product = {arch: r.metadata(arch, data)}
        r.require(r.canonical(report) == raw and type(report["schema"]) is int
                  and report["schema"] == 1 and report["native"] == arch
                  and report["commands"][arch]["target"] == triple
                  and report["first"] == report["second"] == product, "BUILD_MISMATCH")
        inputs = report["inputs"]
        if vendor is None:
            vendor = inputs["vendor_tree_sha256"]
        r.require(isinstance(vendor, str) and r.SHA256.fullmatch(vendor)
                  and inputs == dict(expected, vendor_tree_sha256=vendor), "BUILD_INPUT_CHANGED")
        products[arch] = data
        reports[arch] = report
    return products, {"schema": 1, "builds": reports}


def build(name, vendor, tool_bin, *, native_only=False, assemble=None):
    r.require(sys.platform == "linux" and os.geteuid() != 0, "USE_ORDINARY_LINUX_USER")
    r.require(set(TARGETS) == set(r.MACHINE), "TARGET_SET")
    run = planned_run(name)
    # Claim a brand-new directory. There is no overwrite, reuse, or arbitrary output destination.
    run.mkdir(mode=0o700)
    print(f"run: {run}", file=sys.stderr, flush=True)
    pending = run / ".staging"
    try:
        products, audit = (combine(assemble) if assemble is not None else
                           rebuild(run, vendor, tool_bin, native_only))
        pending.mkdir(mode=0o700)
        if native_only:
            arch = audit["native"]
            exclusive(pending / r.filename(arch), products[arch])
            pin = None
        else:
            pin = staged_apk(pending, products)
            audit["manifest_sha256"] = pin
            manager = pending / "manager"
            manager.mkdir(mode=0o700)
            for entry in INSTALLER:
                exclusive(manager / entry, r.read_file(BASE / entry, MAX_INPUT))
        exclusive(pending / "build.json", r.canonical(audit))
        # The run was exclusively reserved above. No consumer path exists before this
        # same-filesystem rename, and no cleanup runs after this publication point.
        r.require(not os.path.lexists(run / READY), "OUTPUT_EXISTS")
        pending.rename(run / READY)
    except (ValueError, KeyError, TypeError, OSError, subprocess.CalledProcessError) as exc:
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
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--vendor", type=Path, help="existing offline Cargo vendor directory; never fetched")
    mode.add_argument("--assemble", type=Path, help="directory containing one native-only ready directory per architecture")
    parser.add_argument("--native-only", action="store_true", help="build only the current native architecture for assembly")
    parser.add_argument("--tool-bin", type=Path, default=Path("/usr/bin"),
                        help="installed Linux toolchain bin directory; /usr/bin also searched (no rustup shims)")
    args = parser.parse_args()
    if args.native_only and args.assemble is not None:
        parser.error("--native-only requires --vendor")
    try:
        ready, pin = build(args.name, args.vendor, args.tool_bin,
                           native_only=args.native_only, assemble=args.assemble)
    except (r.Invalid, OSError) as exc:
        parser.exit(1, f"{exc}\n")
    if pin is None:
        print(f"Native build for assembly: {ready}")
        if os.environ.get("GITHUB_OUTPUT"):
            with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as output:
                output.write(f"arch={r.kernel_arch(platform.system(), platform.machine())}\n")
    else:
        print(f"APK input (contents verified; binaries not executed): {ready / r.APK_ROOT}")
        print(f"manifest SHA-256: {pin}")
        if args.assemble is not None and os.environ.get("GITHUB_OUTPUT"):
            with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as output:
                output.write(f"manifest={pin}\n")


if __name__ == "__main__":
    main()
