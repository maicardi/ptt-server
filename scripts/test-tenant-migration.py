import importlib.util
from pathlib import Path
import unittest

spec = importlib.util.spec_from_file_location("migration", Path(__file__).with_name("plan-tenant-migration.py"))
migration = importlib.util.module_from_spec(spec)
spec.loader.exec_module(migration)

class MigrationTest(unittest.TestCase):
    def setUp(self):
        self.data = {"revision": 8, "channels": [
            {"id": 1, "name": "Family", "verifier": "hash1"},
            {"id": 21, "name": "Other", "verifier": "hash2"},
        ]}
    def test_unmapped_blocker(self):
        _, outside, missing = migration.plan(self.data, {}, set())
        self.assertEqual(outside, [21])
        self.assertEqual(missing, [21])
    def test_remap_keeps_verifier(self):
        result, _, missing = migration.plan(self.data, {21: 2}, set())
        self.assertEqual(missing, [])
        self.assertEqual(result["channels"][1]["id"], 2)
        self.assertEqual(result["channels"][1]["verifier"], "hash2")
        self.assertEqual(self.data["channels"][1]["id"], 21)
    def test_collision_fails(self):
        with self.assertRaises(ValueError):
            migration.plan(self.data, {21: 1}, set())
    def test_discard_explicit(self):
        result, _, missing = migration.plan(self.data, {}, {21})
        self.assertEqual(missing, [])
        self.assertEqual(len(result["channels"]), 1)

if __name__ == "__main__":
    unittest.main()
