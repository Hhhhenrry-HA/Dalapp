"""Offline tests. ELF-shaped fixtures are synthetic and never made executable."""

import configparser
import json
import os
from pathlib import Path
import struct
import tempfile
import unittest

import release as r
import layout as h
import build_linux as b


def fixture(arch, version=b"A", *, kind=2, flags=5, entry=0x400078, size=121):
    ident = b"\x7fELF\x02\x01\x01" + bytes(9)
    header = struct.pack("<HHIQQQIHHHHHH", kind, r.MACHINE[arch], 1, entry, 64, 0, 0, 64, 56, 1, 0, 0, 0)
    segment = struct.pack("<IIQQQQQQ", 1, flags, 0, 0x400000, 0, size, size, 4096)
    return ident + header + segment + version


def gnu_image(arch, loader):
    offset = 64 + 2 * 56
    path = loader.encode("ascii") + b"\0"
    data = bytearray(fixture(arch, b"", entry=0x400000 + offset, size=offset + len(path)))
    struct.pack_into("<H", data, 56, 2)
    data.extend(struct.pack("<IIQQQQQQ", 3, 4, offset, 0, 0, len(path), len(path), 1))
    return data + path


class Offline(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory(dir=h.BASE, prefix=".test-input-")
        self.addCleanup(directory.cleanup)
        self.input = Path(directory.name)
        self.manifest = self.populate(b"A")
        self.pin = r.digest(self.manifest)

    def populate(self, version):
        for arch in r.MACHINE:
            (self.input / r.filename(arch)).write_bytes(fixture(arch, version))
        return r.generate(self.input)

    def test_manifest_reproducible_from_exact_bytes(self):
        self.assertEqual(r.generate(self.input), self.manifest)
        targets = r.read_manifest(self.manifest, self.pin)
        for arch in r.MACHINE:
            data = fixture(arch)
            self.assertEqual(r.elf_arch(data), arch)
            self.assertEqual(targets[arch], {"file": r.filename(arch), "size": len(data), "sha256": r.digest(data)})
        r.verify(self.input, self.manifest, self.pin)
        self.assertEqual(r.kernel_arch("Linux", "aarch64"), "arm64")
        with self.assertRaises(r.Invalid):
            r.kernel_arch("Windows", "amd64")

    def test_apk_input_uses_same_manifest_pin_and_rejects_drift(self):
        data = {arch: fixture(arch) for arch in r.MACHINE}
        staging = self.input / "staging"
        staging.mkdir()
        pin = b.staged_apk(staging, data)
        self.assertEqual(pin, self.pin)
        apk = staging / r.APK_ROOT
        payload = r.apk_payload(apk)
        self.assertEqual({x.name for x in payload.iterdir()}, {r.MANIFEST, *(r.filename(arch) for arch in r.MACHINE)})
        self.assertEqual((payload / r.MANIFEST).read_bytes(), self.manifest)
        r.verify_assets(apk, pin)
        with self.assertRaises(r.Invalid):
            r.verify_assets(apk, "0" * 64)
        unexpected = payload / "extra"
        unexpected.touch()
        with self.assertRaises(r.Invalid):
            r.verify_assets(apk, pin)
        unexpected.unlink()
        amd64 = payload / r.filename("amd64")
        amd64.write_bytes(fixture("amd64", b"B"))
        with self.assertRaises(r.Invalid):
            r.verify_assets(apk, pin)
        amd64.unlink()
        with self.assertRaises(r.Invalid):
            r.verify_assets(apk, pin)

    def test_incomplete_or_wrong_arch_build_never_writes_apk_resources(self):
        products = {"amd64": fixture("amd64")}
        for bad in (products, dict(products, arm64=fixture("amd64"))):
            with self.subTest(arches=list(bad)), self.assertRaises(r.Invalid):
                b.staged_apk(self.input, bad)
            self.assertFalse((self.input / r.APK_ROOT).exists())

    def test_rejects_swapped_architecture_even_with_matching_digest(self):
        swapped = fixture("arm64")
        (self.input / r.filename("amd64")).write_bytes(swapped)
        manifest = json.loads(self.manifest)
        manifest["targets"]["amd64"]["sha256"] = r.digest(swapped)
        raw = r.canonical(manifest)
        with self.assertRaises(r.Invalid):
            r.verify(self.input, raw, r.digest(raw))
        with self.assertRaises(r.Invalid):
            r.generate(self.input)

    def test_rejects_non_executable_malformed_and_truncated_elf(self):
        for sample in (b"MZ" + bytes(256), fixture("amd64", kind=1), fixture("amd64", flags=4),
                       fixture("arm64", entry=0x500000), fixture("amd64", size=1 << 63), fixture("amd64")[:100]):
            with self.subTest(sample=sample[:20]), self.assertRaises(r.Invalid):
                r.elf_arch(sample)
        self.assertEqual(r.elf_arch(fixture("arm64", kind=3)), "arm64")

    # A matching CPU is not a runnable GNU host. Never invoke a loader
    # supplied by the downloaded ELF (wrong ABI or unexpected executable).
    def test_runtime_requires_the_exact_target_interpreter(self):
        for arch, target in r.TARGETS.items():
            self.assertEqual(r.elf_arch(gnu_image(arch, target.loader), runtime=True), arch)
            for bad in (fixture(arch), gnu_image(arch, "/tmp/wrong-loader")):
                with self.assertRaises(r.Invalid):
                    r.elf_arch(bad, runtime=True)

    # Mixing checkouts, dependencies or rebuilds would distribute bytes from
    # a different release despite each file being individually well formed.
    def test_pair_rejects_drift_between_builds_and_between_architectures(self):
        expected = dict(source_tree_sha256="a" * 64, cargo_lock_sha256="b" * 64)
        inputs = dict(expected, vendor_tree_sha256="c" * 64)
        for arch, target in r.TARGETS.items():
            folder = self.input / arch
            folder.mkdir()
            data = gnu_image(arch, target.loader)
            (folder / r.filename(arch)).write_bytes(data)
            product = {arch: r.metadata(arch, data)}
            report = dict(schema=1, native=arch, inputs=inputs, first=product, second=product,
                          commands={arch: dict(target=target.triple)})
            (folder / "build.json").write_bytes(r.canonical(report))
        b.verified_pair(self.input, expected)
        for bad in (dict(report, second={}), *(dict(report, inputs={**inputs, key: "0" * 64}) for key in inputs)):
            (folder / "build.json").write_bytes(r.canonical(bad))
            with self.assertRaises(r.Invalid):
                b.verified_pair(self.input, expected)

    # A skipped CPU, a failed recovery, or receipts from a different pair
    # must not ship an untested server.
    def test_release_requires_two_live_receipts_bound_to_the_manifest(self):
        folder = self.input / "evidence"
        folder.mkdir()
        receipt = dict(manifest=self.pin, frontend="a" * 64, runtime=True, ready_peer=True, enabled_with_linger=True,
                       refused_live_replacement=True, graceful_exit=True, restarted_after_crash=True,
                       retained_assistant_after_reinstall=True, isolated_restore=True, web_portal=True)
        (folder / "one").write_bytes(r.canonical(dict(receipt, arch="amd64")))
        with self.assertRaises(r.Invalid):
            r.verify_evidence(folder, self.pin)
        other = dict(receipt, arch="arm64")
        for invalid in (dict(other, arch="amd64"), dict(other, manifest="f" * 64),
                        dict(other, frontend="b" * 64), dict(other, frontend=""),
                        dict(other, restarted_after_crash=False), dict(other, isolated_restore=False),
                        dict(other, web_portal=False)):
            (folder / "two").write_bytes(r.canonical(invalid))
            with self.assertRaises(r.Invalid):
                r.verify_evidence(folder, self.pin)
        (folder / "two").write_bytes(r.canonical(other))
        self.assertEqual(r.verify_evidence(folder, self.pin), receipt["frontend"])

    def test_rejects_modified_file_and_independently_unpinned_manifest(self):
        with self.assertRaises(r.Invalid):
            r.verify(self.input, self.manifest, "0" * 64)
        (self.input / r.filename("arm64")).write_bytes(fixture("arm64", b"B"))
        with self.assertRaises(r.Invalid):
            r.verify(self.input, self.manifest, self.pin)
        self.assertEqual(r.verify_selected(self.input, self.manifest, self.pin, "amd64"), fixture("amd64"))

    def test_rejects_schema_path_escape_and_duplicate_fields_with_valid_pin(self):
        manifest = json.loads(self.manifest)
        manifest["targets"]["amd64"]["file"] = "../outside"
        bad = [r.canonical(manifest), self.manifest.replace(b'"schema":1', b'"schema":1,"schema":1'),
               self.manifest.replace(b'"schema":1', b'"schema":true')]
        for raw in bad:
            with self.subTest(raw=raw), self.assertRaises(r.Invalid):
                r.verify(self.input, raw, r.digest(raw))

    def test_hardlinked_artifact_and_non_directory_are_rejected(self):
        artifact = self.input / r.filename("amd64")
        alias = self.input / "alias"
        os.link(artifact, alias)
        with self.assertRaises(r.Invalid):
            r.generate(self.input)
        with self.assertRaises(r.Invalid):
            r.generate(artifact)

    def test_unit_reopens_the_same_home_and_never_initializes_or_acknowledges_an_early_stop(self):
        token = self.pin + "-amd64-" + "1" * 32
        with self.assertRaises(r.Invalid):
            h.render_unit('../not-a-slot\nExecStart=bad')
        # External format contract only; no systemd process is invoked.
        ini = configparser.ConfigParser(interpolation=None)
        ini.read_string(h.render_unit(token))
        service = ini["Service"]
        base = "%h/.local/share/dalapp-host-candidate"
        executable = f'"{base}/slots/{token}/dalapp-host"'
        root = f'"{base}/home"'
        self.assertEqual(service["ExecStart"], f"{executable} serve {root}")
        self.assertEqual(service["ExecStartPost"], f"{executable} wait-ready {root}")
        self.assertNotIn("ExecStop", service)
        self.assertEqual(service["KillMode"], "mixed")
        self.assertEqual(service["KillSignal"], "SIGTERM")
        self.assertEqual(service["Restart"], "on-failure")
        self.assertEqual(service["WorkingDirectory"], f"{base}/home")
        self.assertEqual(service["UMask"], "0077")
        self.assertEqual(ini["Install"]["WantedBy"], "default.target")


if __name__ == "__main__":
    unittest.main()
