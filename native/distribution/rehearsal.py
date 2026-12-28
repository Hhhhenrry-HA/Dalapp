"""Filesystem rehearsal only: never executes Dalapp, SSH, or a service manager."""

import json
import os
from pathlib import Path
import re
import stat
import tempfile
import uuid

from release import (MANIFEST, MAX_BINARY, MAX_MANIFEST, PROGRAM, canonical, metadata, read_file,
                     read_manifest, require, unsymlinked_dir, verify_selected)

BASE = Path(__file__).absolute().parent
MARKER = b"dalapp-distribution-rehearsal-v2\n"
STATE = "state.json"
DATA = "fixture-data"
PROJECTION = "restricted-projection.json"
GRANT = re.compile(r"synthetic-[a-z0-9-]{1,32}")
MAX_GRANTS = 32  # Includes retired IDs; never recycle IDs in a rehearsal.
SLOT = re.compile(r"([a-f0-9]{64})-(amd64|arm64)-[a-f0-9]{32}")
PHASES = {"idle", "staged", "switching", "held"}
PROTOCOL = 1


def private_dir(path):
    path = unsymlinked_dir(path)
    info = path.lstat()
    if os.name == "posix":
        require(info.st_uid == os.geteuid() and stat.S_IMODE(info.st_mode) == 0o700, "PRIVATE_DIR")
    return path


def exclusive(path, data):
    flags = os.O_WRONLY | os.O_CREAT | os.O_EXCL | getattr(os, "O_BINARY", 0)
    with os.fdopen(os.open(path, flags, 0o600), "wb") as stream:
        stream.write(data)
        stream.flush()
        os.fsync(stream.fileno())


def sync_dir(path):
    if os.name == "posix":
        fd = os.open(path, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
        try:
            os.fsync(fd)
        finally:
            os.close(fd)


def atomic_file(root, name, data):
    part = root / (f".{name}-" + uuid.uuid4().hex)
    exclusive(part, data)
    os.replace(part, root / name)
    sync_dir(root)


def atomic_state(root, state):
    raw = canonical(state)
    require(len(raw) <= MAX_MANIFEST, "STATE_SIZE")
    atomic_file(root, STATE, raw)


def slot_name(value):
    require(isinstance(value, str) and SLOT.fullmatch(value), "SLOT")
    return value


def render_unit(token):
    template = read_file(BASE / "dalapp-host.service.in", MAX_MANIFEST).decode("utf-8")
    return template.replace("@SLOT@", slot_name(token))


def identity(value):
    return (isinstance(value, dict) and set(value) == {"ok"} and isinstance(value["ok"], dict)
            and set(value["ok"]) == {"home", "protocol"}
            and isinstance(value["ok"]["home"], str) and 0 < len(value["ok"]["home"]) <= 128
            and type(value["ok"]["protocol"]) is int and value["ok"]["protocol"] == PROTOCOL)


def grant_id(value):
    return isinstance(value, str) and GRANT.fullmatch(value) is not None


class Rehearsal:
    """A single-writer scratch journal, not live service or login state."""

    @classmethod
    def create(cls):
        base = unsymlinked_dir(BASE)
        root = private_dir(Path(tempfile.mkdtemp(dir=base, prefix=".rehearsal-")))
        exclusive(root / "owner", MARKER)
        (root / DATA).mkdir(mode=0o700)
        atomic_state(root, {"phase": "idle", "active": None, "home_identity": None,
                            "pending": None, "expected": None, "grants": {},
                            "projection_confirmed": False})
        return cls(root)

    def __init__(self, root):
        root = Path(root).absolute()
        require(root.parent == BASE and re.fullmatch(r"\.rehearsal-[a-z0-9_]{8}", root.name), "SCOPE")
        self.root = private_dir(root)
        require(read_file(self.root / "owner", len(MARKER)) == MARKER, "OWNER")

    def state(self):
        raw = read_file(private_dir(self.root) / STATE, MAX_MANIFEST)
        try:
            state = json.loads(raw)
        except (ValueError, RecursionError):
            require(False, "STATE")
        require(isinstance(state, dict) and set(state) == {"phase", "active", "home_identity", "pending", "expected",
                                                           "grants", "projection_confirmed"}
                and isinstance(state["phase"], str) and state["phase"] in PHASES, "STATE")
        require(state["active"] is None or slot_name(state["active"]), "STATE")
        require(identity(state["home_identity"]) if state["active"] is not None else
                state["home_identity"] is None or identity(state["home_identity"]), "STATE")
        grants = state["grants"]
        require(isinstance(grants, dict) and len(grants) <= MAX_GRANTS
                and all(grant_id(key) and type(value) is bool for key, value in grants.items())
                and type(state["projection_confirmed"]) is bool, "STATE")
        if state["active"] is None:
            require(not any(grants.values()) and not state["projection_confirmed"], "STATE")
        if state["phase"] == "idle":
            require(state["pending"] is None and state["expected"] is None, "STATE")
        else:
            require(slot_name(state["pending"]) and state["pending"] != state["active"], "STATE")
            require(state["expected"] is None if state["phase"] == "staged" else identity(state["expected"]), "STATE")
        require(canonical(state) == raw, "STATE")
        return state

    def _stage_path(self, token):
        return self.root / slot_name(token)

    @staticmethod
    def _projection_bytes(state):
        grants = state["grants"]
        active = sorted(key for key, enabled in grants.items() if enabled)
        # Each ID advances once on grant and once on retirement; retired IDs never disappear.
        revision = 2 * len(grants) - len(active)
        return canonical({"home": state["home_identity"]["ok"]["home"], "slot": state["active"],
                          "revision": revision, "grants": active})

    def _read_projection(self):
        path = self.root / PROJECTION
        raw = read_file(path, MAX_MANIFEST)
        if os.name == "posix":
            info = path.lstat()
            require(info.st_uid == os.geteuid() and stat.S_IMODE(info.st_mode) == 0o600, "PRIVATE_PROJECTION")
        return raw

    def _projection_current(self, state):
        if not state["projection_confirmed"]:
            return False
        try:
            return self._read_projection() == self._projection_bytes(state)
        except (ValueError, OSError):
            return False  # A missing or untrusted file never grants access.

    def _release_projection_ready(self, state):
        return state["active"] is None or self._projection_current(state)

    def projected_grants(self):
        """Report eligible fixture IDs, never authenticate or admit a real caller."""
        state = self.state()
        if state["phase"] not in ("idle", "staged") or not self._projection_current(state):
            return ()
        return tuple(sorted(k for k, v in state["grants"].items() if v))

    def publish_projection(self):
        """Explicitly regenerate from committed facts, never from a saved projection."""
        state = self.state()
        require(state["active"] is not None and state["phase"] in ("idle", "staged"), "PROJECTION_PHASE")
        if self._projection_current(state):
            return
        if state["projection_confirmed"]:
            state = dict(state, projection_confirmed=False)
            atomic_state(self.root, state)
        try:
            self._read_projection()  # Refuse to publish over a link or non-private file.
        except FileNotFoundError:
            pass
        projected = self._projection_bytes(state)
        atomic_file(self.root, PROJECTION, projected)
        require(self._read_projection() == projected, "PROJECTION_UNCONFIRMED")
        atomic_state(self.root, dict(state, projection_confirmed=True))

    def grant(self, synthetic_id):
        state = self.state()
        require(state["active"] is not None and state["phase"] in ("idle", "staged"), "GRANT_PHASE")
        require(self._projection_current(state), "PROJECTION_UNCONFIRMED")
        require(grant_id(synthetic_id) and synthetic_id not in state["grants"]
                and len(state["grants"]) < MAX_GRANTS, "GRANT_ID")
        self._revise_grants(state, synthetic_id, True)

    def revoke(self, synthetic_id):
        """Retire first, even if the projection cannot be updated or a switch is in flight."""
        state = self.state()
        require(grant_id(synthetic_id) and state["grants"].get(synthetic_id) is True, "GRANT_ID")
        self._revise_grants(state, synthetic_id, False)

    def _revise_grants(self, state, synthetic_id, enabled):
        grants = dict(state["grants"])
        grants[synthetic_id] = enabled
        phase = "held" if state["phase"] == "switching" else state["phase"]
        atomic_state(self.root, dict(state, grants=grants, phase=phase, projection_confirmed=False))

    def _read_slot(self, token):
        slot = private_dir(self._stage_path(token))
        match = SLOT.fullmatch(token)
        pin, arch = match.groups()
        manifest = read_file(slot / MANIFEST, MAX_MANIFEST)
        expected = read_manifest(manifest, pin)[arch]
        require(metadata(arch, read_file(slot / PROGRAM, MAX_BINARY)) == expected, "STAGED_ARTIFACT")
        return arch

    def stage(self, source, manifest, pin, arch):
        state = self.state()
        require(state["phase"] == "idle", "TRANSACTION_OPEN")
        require(self._release_projection_ready(state), "PROJECTION_UNCONFIRMED")
        # The exact verified bytes, not a later reopen of the upload path, are persisted.
        data = verify_selected(source, manifest, pin, arch)
        token = f"{pin}-{arch}-{uuid.uuid4().hex}"
        slot = self._stage_path(token)
        slot.mkdir(mode=0o700)
        private_dir(slot)
        exclusive(slot / PROGRAM, data)  # Intentionally not executable, even on Linux.
        exclusive(slot / MANIFEST, manifest)
        sync_dir(slot)
        sync_dir(self.root)
        self._read_slot(token)
        atomic_state(self.root, dict(state, phase="staged", pending=token))
        return token

    def _pending(self, token, phase):
        state = self.state()
        require(state["phase"] == phase and state["pending"] == token, "TRANSACTION_MISMATCH")
        return state

    def discard_staged(self, token):
        state = self._pending(token, "staged")
        # Preserve bytes; dropping the reference is enough. No recursive cleanup entry point.
        atomic_state(self.root, dict(state, phase="idle", pending=None))

    def begin(self, token, *, old_service, expected):
        """Synthetic facts only: old_service is 'absent' or 'managed-stopped'."""
        state = self._pending(token, "staged")
        allowed = "absent" if state["active"] is None else "managed-stopped"
        require(old_service == allowed, "OLD_SERVICE_CONFLICT")
        require(identity(expected), "EXPECTED_IDENTITY")
        require(self._release_projection_ready(state), "PROJECTION_UNCONFIRMED")
        candidate_arch = self._read_slot(token)
        if state["home_identity"] is not None:
            require(expected == state["home_identity"], "UPGRADE_IDENTITY")
        if state["active"] is not None:
            require(self._read_slot(state["active"]) == candidate_arch, "UPGRADE_ARCH")
        atomic_state(self.root, dict(state, phase="switching", expected=expected))

    def confirm(self, token, observed):
        state = self._pending(token, "switching")
        if not identity(observed) or observed != state["expected"] or not self._release_projection_ready(state):
            return self.hold(token)
        # Detect changes after initial verification as well; a failed read leaves switching open.
        self._read_slot(token)
        atomic_state(self.root, dict(state, phase="idle", active=token, home_identity=observed,
                                     pending=None, expected=None, projection_confirmed=False))
        return "confirmed"

    def fail(self, token, *, stopped, no_effects):
        state = self._pending(token, "switching")
        if stopped is not True or no_effects is not True or not self._release_projection_ready(state):
            return self.hold(token)
        if state["active"] is not None:
            self._read_slot(state["active"])
        atomic_state(self.root, dict(state, phase="idle", pending=None, expected=None))
        return "rolled-back"

    def hold(self, token):
        state = self._pending(token, "switching")
        atomic_state(self.root, dict(state, phase="held"))
        return "held"

    def uninstall(self, *, stopped):
        """Retire the synthetic installation, preserving fixture data and revoked IDs."""
        state = self.state()
        require(state["phase"] == "idle" and state["active"] is not None, "UNINSTALL_PHASE")
        require(stopped is True, "STOP_UNCONFIRMED")
        require(not any(state["grants"].values()) and self._projection_current(state), "REVOCATION_UNCONFIRMED")
        path = self.root / PROJECTION
        require(path.resolve(strict=True) == path, "SCOPE")
        # Retire projection first. An interruption leaves the active reference gated by
        # the missing projection; an explicit republish can only restore an empty one.
        path.unlink()
        sync_dir(self.root)
        atomic_state(self.root, dict(state, active=None, projection_confirmed=False))
