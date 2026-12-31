"""H02/H03: only a single restricted login, leaving unrelated user keys intact."""
import base64
import os
from pathlib import Path
import tempfile
import unittest

import family
import release


@unittest.skipUnless(os.name == "posix", "Linux user service")
class RelayKey(unittest.TestCase):
    def test_no_duplicate_or_other_key_removal_and_no_option_injection(self):
        with tempfile.TemporaryDirectory() as directory:
            user = Path(directory)
            prior = b"# preserved account entry\n"
            family.replace(user, b"", prior)
            public = base64.b64encode(b"\0\0\0\x0bssh-ed25519\0\0\0 " + os.urandom(32)).decode()
            add = dict(op="add", desktop="a" * 32, key=public, port=56789)
            family.relay(user, add)
            family.relay(user, add)
            line = family.keys(user)[len(prior):]
            self.assertEqual(line.count(b"\n"), 1)
            self.assertIn(b'restrict,port-forwarding,permitlisten="127.0.0.1:56789"', line)
            self.assertIn(b'command="/bin/false"', line)
            for change in (dict(key=public + "\nextra"), dict(port=22), dict(desktop="b" * 32)):
                with self.assertRaises(release.Invalid):
                    family.relay(user, {**add, **change})
                self.assertEqual(family.keys(user), prior + line)
            family.relay(user, dict(op="remove", desktop=add["desktop"]))
            self.assertEqual(family.keys(user), prior)
