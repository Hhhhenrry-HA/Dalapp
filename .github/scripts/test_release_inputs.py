"""Release contracts: a proof-only fix must not rebuild or approve stale products."""
import subprocess
import unittest

from release_inputs import JOBS, build_record, eligible, native_inputs


class ReleaseInputs(unittest.TestCase):
    def test_proof_changes_do_not_hide_a_product_change(self):
        proof = "native/distribution/verify_phone_management.py"
        manager = "native/mobile/src/devices/host-bootstrap.sh"
        files = subprocess.check_output(["git", "ls-files", "-z", "--", *native_inputs()]).decode().split("\0")
        self.assertNotIn(proof, files)
        self.assertIn(manager, files)
        self.assertEqual(eligible([proof, "docs/dev/STATUS.md"]), set(JOBS))
        self.assertEqual(eligible([proof, "native/mobile/product/src/main/res/values/vps.xml"]), set(JOBS) - {"android"})
        self.assertEqual(eligible([proof, manager]), set())
        self.assertEqual(eligible(["native/mobile/product/src/main/assets/china-rules/domains.txt"]), set())
        self.assertNotIn("linux", eligible(["native/distribution/verify_live.py", proof]))

    def test_failed_service_can_only_forward_verified_native_builds(self):
        jobs = {name: {"result": "skipped", "outputs": {}} for name in JOBS.values()}
        jobs["version"] = {"outputs": {"version_name": "0.0.42", "plan": "{}"}}
        jobs["android-native"] = {"result": "success"}
        linux = jobs[JOBS["linux"]]
        linux["result"] = "failure"
        self.assertNotIn("linux", build_record(jobs)["native"])
        linux["outputs"]["manifest"] = "a" * 64
        record = build_record(jobs)
        self.assertIn("linux", record["native"])
        self.assertNotIn("linux", record["groups"])


if __name__ == "__main__":
    unittest.main()
