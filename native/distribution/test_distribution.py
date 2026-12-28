"""Offline tests. ELF-shaped fixtures are synthetic and never made executable."""

import configparser
import json
import os
from pathlib import Path
import shutil
import stat
import struct
import tempfile
import unittest
from unittest.mock import patch

import release as r
import rehearsal as h
import build_linux as b


ID = {"ok": {"home": "fixture-home", "protocol": 1}}
OTHER = {"ok": {"home": "other-fixture-home", "protocol": 1}}
GUEST = "synthetic-guest"
OTHER_GUEST = "synthetic-other"


def fixture(arch, version=b"A", *, kind=2, flags=5, entry=0x400078, size=121):
    ident = b"\x7fELF\x02\x01\x01" + bytes(9)
    header = struct.pack("<HHIQQQIHHHHHH", kind, r.MACHINE[arch], 1, entry, 64, 0, 0, 64, 56, 1, 0, 0, 0)
    segment = struct.pack("<IIQQQQQQ", 1, flags, 0, 0x400000, 0, size, size, 4096)
    return ident + header + segment + version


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

    def create_rehearsal(self):
        result = h.Rehearsal.create()
        root = result.root

        def cleanup_fixture():
            self.assertEqual(root.resolve(strict=True), root)
            self.assertEqual(root.parent, h.BASE)
            self.assertTrue(root.name.startswith(".rehearsal-"))
            self.assertEqual((root / "owner").read_bytes(), h.MARKER)
            shutil.rmtree(root)  # Only the exact scratch tree created by this test.

        self.addCleanup(cleanup_fixture)
        return result

    def stage(self, work, version=b"A", arch="amd64"):
        manifest = self.populate(version)
        return work.stage(self.input, manifest, r.digest(manifest), arch)

    def committed(self):
        work = self.create_rehearsal()
        slot = self.stage(work)
        work.begin(slot, old_service="absent", expected=ID)
        self.assertEqual(work.confirm(slot, ID), "confirmed")
        work.publish_projection()
        return work, slot

    def grant_guest(self, work, synthetic_id=GUEST):
        work.grant(synthetic_id)
        work.publish_projection()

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

    def test_staging_is_not_activation_and_rejects_unknown_or_old_writer(self):
        work = self.create_rehearsal()
        token = self.stage(work)
        path = work.root / token / r.PROGRAM
        self.assertEqual(path.read_bytes(), fixture("amd64"))
        if os.name == "posix":
            self.assertFalse(stat.S_IMODE(path.stat().st_mode) & 0o111)
        for old_service in ("legacy-running", "managed-running", "unknown"):
            with self.assertRaises(r.Invalid):
                work.begin(token, old_service=old_service, expected=ID)
        self.assertIsNone(work.state()["active"])
        self.assertEqual(work.state()["phase"], "staged")
        with self.assertRaises(r.Invalid):
            h.Rehearsal(self.input)

    def test_upgrade_reopen_confirm_and_no_implicit_new_identity(self):
        work, old = self.committed()
        token = self.stage(work, b"B")
        self.assertEqual(work.state()["active"], old)
        with self.assertRaises(r.Invalid):
            work.begin(token, old_service="managed-stopped", expected=OTHER)
        work.begin(token, old_service="managed-stopped", expected=ID)
        reopened = h.Rehearsal(work.root)
        self.assertEqual(reopened.state()["phase"], "switching")
        self.assertEqual(reopened.confirm(token, ID), "confirmed")
        self.assertEqual(reopened.state()["active"], token)
        self.assertEqual((reopened.root / old / r.PROGRAM).read_bytes(), fixture("amd64"))

    def test_wrong_architecture_cannot_upgrade_existing_slot(self):
        work, old = self.committed()
        token = self.stage(work, b"B", "arm64")
        with self.assertRaises(r.Invalid):
            work.begin(token, old_service="managed-stopped", expected=ID)
        self.assertEqual(work.state()["active"], old)

    def test_known_safe_failure_retains_old_release_and_does_not_delete(self):
        work, old = self.committed()
        token = self.stage(work, b"B")
        work.begin(token, old_service="managed-stopped", expected=ID)
        self.assertEqual(work.fail(token, stopped=True, no_effects=True), "rolled-back")
        self.assertEqual(work.state()["active"], old)
        self.assertEqual(work.state()["phase"], "idle")
        self.assertTrue((work.root / token / r.PROGRAM).exists())

    def test_unknown_or_identity_mismatch_freezes_both_refs_after_reopen(self):
        for unknown in (True, False):
            with self.subTest(unknown=unknown):
                work, old = self.committed()
                token = self.stage(work, b"B")
                work.begin(token, old_service="managed-stopped", expected=ID)
                result = work.fail(token, stopped=True, no_effects=None) if unknown else work.confirm(token, OTHER)
                self.assertEqual(result, "held")
                reopened = h.Rehearsal(work.root)
                self.assertEqual(reopened.state()["phase"], "held")
                self.assertEqual(reopened.state()["active"], old)
                self.assertEqual(reopened.state()["pending"], token)
                with self.assertRaises(r.Invalid):
                    reopened.fail(token, stopped=True, no_effects=True)
                with self.assertRaises(r.Invalid):
                    self.stage(reopened, b"C")

    def test_interrupted_publish_keeps_prior_state_and_does_not_adopt_orphan(self):
        work, old = self.committed()
        real_replace = os.replace

        def interrupt(source, destination):
            if Path(destination) == work.root / h.STATE:
                raise OSError("synthetic interrupted state publication")
            return real_replace(source, destination)

        with patch.object(h.os, "replace", side_effect=interrupt), self.assertRaises(OSError):
            self.stage(work, b"B")
        reopened = h.Rehearsal(work.root)
        self.assertEqual(reopened.state()["active"], old)
        self.assertIsNone(reopened.state()["pending"])
        self.assertEqual(reopened.state()["phase"], "idle")
        self.assertCountEqual([program.read_bytes() for program in work.root.glob(f"*/{r.PROGRAM}")],
                              [fixture("amd64"), fixture("amd64", b"B")])

    def test_changed_staged_bytes_never_become_active(self):
        work, old = self.committed()
        token = self.stage(work, b"B")
        work.begin(token, old_service="managed-stopped", expected=ID)
        (work.root / token / r.PROGRAM).write_bytes(fixture("amd64", b"C"))
        with self.assertRaises(r.Invalid):
            work.confirm(token, ID)
        reopened = h.Rehearsal(work.root)
        self.assertEqual(reopened.state()["active"], old)
        self.assertEqual(reopened.state()["phase"], "switching")
        self.assertEqual(reopened.hold(token), "held")

    def test_stale_token_does_not_drop_current_pending_slot(self):
        work = self.create_rehearsal()
        old = self.stage(work)
        work.discard_staged(old)
        current = self.stage(work, b"B")
        with self.assertRaises(r.Invalid):
            work.discard_staged(old)
        self.assertEqual(work.state()["pending"], current)

    def test_projection_revisions_bind_committed_grants_to_active_release(self):
        work, old = self.committed()
        path = work.root / h.PROJECTION
        revision = json.loads(path.read_bytes())["revision"]
        for guest in (OTHER_GUEST, GUEST):
            work.grant(guest)
            self.assertEqual(h.Rehearsal(work.root).projected_grants(), ())
            work.publish_projection()
        old_projection = path.read_bytes()
        self.assertEqual(json.loads(old_projection), {"home": ID["ok"]["home"], "slot": old,
                                                      "grants": [GUEST, OTHER_GUEST], "revision": revision + 2})
        if os.name == "posix":
            self.assertEqual(stat.S_IMODE(path.stat().st_mode), 0o600)
            path.chmod(0o644)
            self.assertEqual(work.projected_grants(), ())
            path.chmod(0o600)
        token = self.stage(work, b"B")
        work.begin(token, old_service="managed-stopped", expected=ID)
        self.assertEqual(work.projected_grants(), ())
        self.assertEqual(work.confirm(token, ID), "confirmed")
        reopened = h.Rehearsal(work.root)
        self.assertEqual(reopened.projected_grants(), ())
        self.assertEqual(path.read_bytes(), old_projection)
        reopened.publish_projection()
        self.assertEqual(reopened.projected_grants(), (GUEST, OTHER_GUEST))
        self.assertEqual(json.loads(path.read_bytes()), dict(json.loads(old_projection), slot=token))

    def test_revoke_commits_despite_projection_write_failure_and_stale_files_cannot_grant(self):
        work, old = self.committed()
        self.grant_guest(work)
        self.grant_guest(work, OTHER_GUEST)
        projection = work.root / h.PROJECTION
        stale = projection.read_bytes()
        work.revoke(GUEST)
        # Real NTFS/ext4 obstacle: a second directory entry points at the old file.
        alias = work.root / "stale-fixture"
        os.link(projection, alias)
        reopened = h.Rehearsal(work.root)
        with self.assertRaises(r.Invalid):
            reopened.publish_projection()
        with self.assertRaises(r.Invalid):
            self.stage(reopened, b"B")
        self.assertEqual(reopened.state()["active"], old)
        self.assertEqual(reopened.projected_grants(), ())
        self.assertEqual(alias.read_bytes(), stale)
        self.assertEqual(alias.resolve(strict=True), alias)
        alias.unlink()
        reopened.publish_projection()
        self.assertEqual(reopened.projected_grants(), (OTHER_GUEST,))
        self.assertEqual(json.loads(projection.read_bytes())["revision"], json.loads(stale)["revision"] + 1)
        projection.write_bytes(stale)
        self.assertEqual(h.Rehearsal(work.root).projected_grants(), ())
        reopened.publish_projection()
        self.assertEqual(reopened.projected_grants(), (OTHER_GUEST,))
        with self.assertRaises(r.Invalid):
            reopened.grant(GUEST)

    def test_projection_write_without_ack_blocks_staged_upgrade_after_reopen(self):
        work, old = self.committed()
        self.grant_guest(work)
        token = self.stage(work, b"B")
        work.revoke(GUEST)
        real_replace = os.replace

        def interrupt(source, destination):
            if Path(destination) == work.root / h.STATE:
                raise OSError("synthetic interruption before projection acknowledgement")
            return real_replace(source, destination)

        with patch.object(h.os, "replace", side_effect=interrupt), self.assertRaises(OSError):
            work.publish_projection()
        self.assertEqual(json.loads((work.root / h.PROJECTION).read_bytes())["grants"], [])
        reopened = h.Rehearsal(work.root)
        with self.assertRaises(r.Invalid):
            reopened.begin(token, old_service="managed-stopped", expected=ID)
        self.assertEqual(reopened.state()["active"], old)
        self.assertEqual(reopened.state()["pending"], token)
        reopened.publish_projection()
        reopened.begin(token, old_service="managed-stopped", expected=ID)
        self.assertEqual(reopened.fail(token, stopped=True, no_effects=True), "rolled-back")
        self.assertEqual(reopened.projected_grants(), ())

    def test_revoke_during_switch_preserves_refs_and_refuses_confirm_or_rollback(self):
        work, old = self.committed()
        self.grant_guest(work)
        token = self.stage(work, b"B")
        work.begin(token, old_service="managed-stopped", expected=ID)
        work.revoke(GUEST)
        reopened = h.Rehearsal(work.root)
        self.assertEqual(reopened.projected_grants(), ())
        self.assertIs(reopened.state()["grants"][GUEST], False)
        self.assertEqual((reopened.state()["phase"], reopened.state()["active"], reopened.state()["pending"]),
                         ("held", old, token))
        for operation in (lambda: reopened.confirm(token, ID), lambda: reopened.fail(token, stopped=True, no_effects=True),
                          reopened.publish_projection, lambda: reopened.uninstall(stopped=True)):
            with self.assertRaises(r.Invalid):
                operation()

    def test_changed_projection_during_switch_blocks_even_otherwise_safe_rollback(self):
        work, old = self.committed()
        self.grant_guest(work)
        token = self.stage(work, b"B")
        work.begin(token, old_service="managed-stopped", expected=ID)
        (work.root / h.PROJECTION).write_bytes(b"{}\n")
        self.assertEqual(h.Rehearsal(work.root).fail(token, stopped=True, no_effects=True), "held")
        self.assertEqual(work.state()["active"], old)
        self.assertEqual(work.state()["pending"], token)
        self.assertEqual(work.projected_grants(), ())

    def test_uninstall_requires_stop_and_confirmed_retirement_then_reopen_keeps_data_not_grants(self):
        work, old = self.committed()
        sample = work.root / h.DATA / "history"
        content = b"synthetic saved history\x00\xff"
        sample.write_bytes(content)
        projection = work.root / h.PROJECTION
        self.grant_guest(work)
        stale = projection.read_bytes()
        with self.assertRaises(r.Invalid):
            work.uninstall(stopped=True)
        work.revoke(GUEST)
        with self.assertRaises(r.Invalid):
            work.uninstall(stopped=True)
        self.assertEqual(projection.read_bytes(), stale)
        work.publish_projection()
        for stopped in (None, False, 1):
            with self.assertRaises(r.Invalid):
                work.uninstall(stopped=stopped)
        work.uninstall(stopped=True)
        reopened = h.Rehearsal(work.root)
        self.assertIsNone(reopened.state()["active"])
        self.assertFalse(projection.exists())
        self.assertEqual(sample.read_bytes(), content)
        self.assertEqual((work.root / old / r.PROGRAM).read_bytes(), fixture("amd64"))
        h.exclusive(projection, stale)  # A dormant old copy is not authoritative, even on reinstall.
        self.assertEqual(reopened.projected_grants(), ())
        token = self.stage(reopened, b"B")
        with self.assertRaises(r.Invalid):
            reopened.begin(token, old_service="absent", expected=OTHER)
        reopened.begin(token, old_service="absent", expected=ID)
        self.assertEqual(reopened.confirm(token, ID), "confirmed")
        reopened.publish_projection()
        self.assertEqual(reopened.projected_grants(), ())
        with self.assertRaises(r.Invalid):
            reopened.grant(GUEST)
        self.grant_guest(reopened, OTHER_GUEST)
        self.assertEqual(h.Rehearsal(work.root).projected_grants(), (OTHER_GUEST,))
        self.assertEqual(sample.read_bytes(), content)

    def test_interrupted_uninstall_cannot_reactivate_access_or_start_an_upgrade(self):
        work, old = self.committed()
        self.grant_guest(work)
        work.revoke(GUEST)
        work.publish_projection()
        sample = work.root / h.DATA / "history"
        sample.write_bytes(b"keep this fixture")
        with patch.object(h.os, "replace", side_effect=OSError("synthetic interruption after projection removal")):
            with self.assertRaises(OSError):
                work.uninstall(stopped=True)
        reopened = h.Rehearsal(work.root)
        self.assertEqual(reopened.state()["active"], old)
        self.assertFalse((work.root / h.PROJECTION).exists())
        self.assertEqual(reopened.projected_grants(), ())
        with self.assertRaises(r.Invalid):
            self.stage(reopened, b"B")
        reopened.publish_projection()
        self.assertEqual(reopened.projected_grants(), ())
        reopened.uninstall(stopped=True)
        self.assertIsNone(reopened.state()["active"])
        self.assertEqual(sample.read_bytes(), b"keep this fixture")

    def test_unit_only_previews_fixed_commands_and_paths(self):
        work = self.create_rehearsal()
        token = self.stage(work)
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
        self.assertEqual(service["ExecStop"], f"{executable} shutdown {root}")
        self.assertEqual(service["WorkingDirectory"], f"{base}/home")
        self.assertEqual(service["UMask"], "0077")
        self.assertNotIn("Install", ini)


if __name__ == "__main__":
    unittest.main()
