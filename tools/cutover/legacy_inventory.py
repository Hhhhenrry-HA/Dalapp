"""Read one owner-supplied legacy Android backup copy without extracting or migrating it."""

import hashlib
import json
import os
from pathlib import Path
import stat
import sys
import zipfile
import zlib

# Frozen ZIP layout at v0.0.37. Retire with the one-time handover, not part
# of a host, backup reader, or the Android application.
MANIFEST = "manifest.json"
PROTECTED = "dalapp-aes-gcm-v1"
V5 = "dalapp-backup-v5"
V6 = "dalapp-backup-v6"
REQUIRED = {"conversations.json", "profiles.json", "mcp_servers.json",
            "ssh_environments.json", "settings.json", "assistant_home.json"}
ENTRY_LIMIT = 64 << 20
TOTAL_LIMIT = 512 << 20


class Invalid(ValueError):
    pass


def require(ok, reason):
    if not ok:
        raise Invalid(reason)


def unique(pairs):
    result = dict(pairs)
    require(len(pairs) == len(result), "duplicate_field")
    return result


def category(name, version):
    parts = name.split("/")
    require("\\" not in name and all(p.strip() and p not in (".", "..") and p.isprintable()
                                   for p in parts), "invalid_path")
    section = parts[0]
    if name in REQUIRED or name == "groups.json":
        return name.removesuffix(".json")
    if (section == "assistant_memories" and len(parts) >= 3
            or section == "assistant_portraits" and version == V6 and len(parts) == 3
            or section == "shared_memories" and len(parts) >= 2
            or section == "skills" and len(parts) == 2 and parts[-1].endswith(".md")
            or section == "attachments" and len(parts) == 2):
        return section
    raise Invalid("unknown_section")


def inventory(path):
    require(stat.S_ISREG(path.lstat().st_mode), "expected_file_copy")
    with path.open("rb") as file:
        before = os.fstat(file.fileno())
        report = {"archive_sha256": hashlib.file_digest(file, "sha256").hexdigest(),
                  "bytes": before.st_size}
        file.seek(0)
        with zipfile.ZipFile(file, "r") as archive:
            names = archive.namelist()
            require(names and len(names) == len(set(names)), "invalid_entries")
            if names[0] == PROTECTED:
                report.update(status="requires_original_app")
            else:
                report.update(check_entries(archive, set(names)))
        after = os.fstat(file.fileno())
        require((before.st_mtime_ns, before.st_size) == (after.st_mtime_ns, after.st_size)
                and os.path.samestat(after, path.lstat()), "copy_changed")
        return report


def check_entries(archive, names):
    require(MANIFEST in names and REQUIRED <= names, "missing_entries")
    require(all(not item.is_dir() and item.file_size <= ENTRY_LIMIT for item in archive.infolist())
            and sum(item.file_size for item in archive.infolist()) <= TOTAL_LIMIT, "size_limit")
    meta = json.loads(archive.read(MANIFEST), object_pairs_hook=unique)
    require(isinstance(meta, dict) and set(meta) == {"format", "createdAt", "includeSecrets", "checksums"}
            and type(meta["createdAt"]) is int and type(meta["includeSecrets"]) is bool,
            "invalid_manifest")
    version = meta["format"]
    require(version in (V5, V6), "unknown_version")
    hashes = meta["checksums"]
    require(isinstance(hashes, dict) and set(hashes) == names - {MANIFEST}, "entry_mismatch")
    counts = {}
    for name, expected in hashes.items():
        key = category(name, version)
        with archive.open(name) as src:
            hash_hex = hashlib.file_digest(src, "sha256").hexdigest()
        require(isinstance(expected, str) and expected.lower() == hash_hex, "damaged_entry")
        counts[key] = counts.get(key, 0) + 1
    return {"status": "entries_verified", "format": version, "sections": counts,
            "declared_secrets": meta["includeSecrets"]}


def main():
    try:
        require(len(sys.argv) == 2, "expected_file_copy")
        result = inventory(Path(sys.argv[1]))
    except Invalid as exc:
        result = {"status": "blocked", "error": str(exc)}
    except (OSError, ValueError, EOFError, RecursionError, RuntimeError, zlib.error, zipfile.BadZipFile):
        # Let the owner keep the original private. Don't echo a filename,
        # path, manifest fragment, archive contents, or library exception.
        result = {"status": "blocked", "error": "unreadable_copy"}
    print(json.dumps(result, sort_keys=True))
    return 0 if result["status"] == "entries_verified" else 1


if __name__ == "__main__":
    sys.exit(main())
