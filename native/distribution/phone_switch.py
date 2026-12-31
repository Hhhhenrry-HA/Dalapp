"""A phone publishes one verified slot. Caller holds the host manager lock."""
import json
import os

import hostctl
import layout
import release as r
import user_service as system
from linux_runtime import native_arch, private_file, receipt, verified_slot


def pending(user):
    file = user / layout.SWITCH
    if not os.path.lexists(file):
        return None
    raw = private_file(file, r.MAX_MANIFEST, 0o600)
    value = json.loads(raw)
    r.require(r.canonical(value) == raw and layout.HOME_ID.fullmatch(value["home"]), "IDENTITY")
    layout.slot_name(value["next"])
    if value["old"]:
        layout.slot_name(value["old"])
    return value


def publish(user, plan):
    layout.atomic_file(user / layout.INSTALL, layout.SWITCH.name, r.canonical(plan))


def stage(user, old, home, pin, manifest, payload, *, legacy, transfer=None):
    # Fully verify the upload and loader before disturbing the running host.
    arch = native_arch()
    r.require(r.metadata(arch, payload) == r.read_manifest(manifest, pin)[arch]
              and r.elf_arch(payload, runtime=True) == arch, "ARTIFACT_MISMATCH")
    if home:
        hostctl.old_host_absent(user)
    else:
        hostctl.previous(user)
    unit = hostctl.ensure(user, layout.UNIT_DIR) / layout.UNIT
    if old:
        previous = verified_slot(user, old)
        state = system.managed_state(unit)
        r.require(state["ActiveState"] == "active" or system.stopped(state), "INACTIVE")
        if state["ActiveState"] == "active":
            system.confirm_running(unit, previous, user / layout.ROOT, home)
    else:
        r.require(system.properties()["LoadState"] == "not-found", "FOREIGN_UNIT")
    token, program = hostctl.stage_slot(user, arch, pin, manifest, payload)
    initialize = not home
    if initialize:
        # No partial initialization can become the live home. Only a verified
        # receipt permits moving this private directory into place.
        destination = user / layout.SLOTS / token / "initial"
        if transfer:
            home = transfer.transfer(program, destination)
        else:
            home = hostctl.initialize_home(user, program, destination, expected_legacy=legacy)
        layout.sync_dir(program.parent)
    plan = {"home": home, "next": token, "old": old, "initial": initialize,
            "enable": state["UnitFileState"] == "enabled" if old else system.linger(),
            "active": state["ActiveState"] == "active" if old else True}
    publish(user, plan)
    return plan


def initialize_home(user, plan):
    root = user / layout.ROOT
    if plan["initial"]:
        fresh = user / layout.SLOTS / plan["next"] / "initial"
        if os.path.lexists(fresh):
            layout.private_dir(fresh)
            r.require(not os.path.lexists(root) and not os.path.lexists(user / layout.IDENTITY), "EXISTING_HOME")
            fresh.rename(root)
            layout.sync_dir(root.parent)
            layout.sync_dir(fresh.parent)
        layout.private_dir(root)
        if not os.path.lexists(user / layout.IDENTITY):
            layout.atomic_file(root.parent, layout.IDENTITY.name, layout.identity_file(plan["home"]))
    r.require(hostctl.expected_home(user) == plan["home"], "IDENTITY")


def finish(user, plan, rollback=False):
    if plan["initial"]:
        prior = hostctl.previous(user)
        if prior:
            r.require(hostctl.legacy_stopped(prior) and prior["UnitFileState"] == "disabled", "OLD_WRITER")
    else:
        hostctl.old_host_absent(user)
    unit = user / layout.UNIT_DIR / layout.UNIT
    wanted = plan["old"] if rollback else plan["next"]
    r.require(wanted, "NO_PREVIOUS")
    program = verified_slot(user, wanted)
    initialize_home(user, plan)
    hostctl.old_host_absent(user)
    current = system.managed_unit(unit) if os.path.lexists(unit) else None
    r.require(current in (plan["old"], plan["next"]), "FOREIGN_UNIT")
    if current:
        system.control("daemon-reload")
        state = system.managed_state(unit)
        r.require(state["ActiveState"] in ("active", "inactive", "failed"), "BUSY")
        if state["ActiveState"] == "failed":
            system.control("reset-failed")
        elif state["ActiveState"] == "active":
            system.confirm_running(unit, verified_slot(user, current), user / layout.ROOT, plan["home"])
            if current != wanted or not plan["active"]:
                system.stop(unit)
        else:
            r.require(system.stopped(state), "UNCLEAN_EXIT")
    else:
        r.require(system.properties()["LoadState"] == "not-found", "FOREIGN_UNIT")
    if current != wanted:
        hostctl.publish_unit(unit, wanted)
    if plan["active"]:
        hostctl.manage_locked(user, "start")
    else:
        r.require(system.stopped(system.managed_state(unit)), "ACTIVE")
        observed = receipt(program, "check-home", user / layout.ROOT, expected=plan["home"])
        r.require(observed == plan["home"], "IDENTITY")
    enabled = system.managed_state(unit)["UnitFileState"] == "enabled"
    if enabled != plan["enable"]:
        if plan["enable"]:
            r.require(system.linger(), "LINGER")
        system.control("enable" if plan["enable"] else "disable")
    state = system.managed_state(unit)
    r.require(state["UnitFileState"] == ("enabled" if plan["enable"] else "disabled"), "BOOT")
    if plan["active"]:
        system.confirm_running(unit, program, user / layout.ROOT, plan["home"])
    (user / layout.SWITCH).unlink()
    layout.sync_dir(user / layout.INSTALL)
