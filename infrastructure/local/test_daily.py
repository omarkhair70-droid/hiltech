import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import daily


class DailyDevelopmentTests(unittest.TestCase):
    def test_credentials_are_reused_across_starts(self):
        with tempfile.TemporaryDirectory() as temporary, patch.object(daily, "STATE", Path(temporary)):
            first = daily.credentials()
            self.assertEqual(first, daily.credentials())
            self.assertEqual(set(first[2]), {"design-admin", "design-viewer"})
            self.assertNotEqual(first[2]["design-admin"], first[2]["design-viewer"])

    def test_identity_not_owned_by_design_lab_is_rejected_without_mutation(self):
        values = {"HILTECH_LOCAL_KEYCLOAK_ADMIN_USERNAME": "admin", "HILTECH_LOCAL_KEYCLOAK_ADMIN_PASSWORD": "test"}
        with patch.object(daily, "request", side_effect=[{"access_token": "test"}, [{"username": "design-admin"}]]) as call:
            with self.assertRaisesRegex(RuntimeError, "not owned by the design lab"):
                daily.identity_subjects(values, {"design-admin": "never-written"})
            self.assertEqual(call.call_count, 2)
            self.assertNotIn("json_body", call.call_args.kwargs)

    def test_restart_refuses_unowned_listener(self):
        with tempfile.TemporaryDirectory() as temporary, patch.object(daily, "STATE", Path(temporary)):
            (daily.STATE / "api.json").write_text(json.dumps({"pid": 7, "marker": "f" * 32}), encoding="utf-8")
            with patch.object(daily, "application_up", return_value=True), \
                 patch.object(daily, "daily_api_is_owned", return_value=False), patch.object(daily.os, "kill") as kill:
                with self.assertRaisesRegex(RuntimeError, "outside the design lab"):
                    daily.launch_api("java", Path("candidate.jar"), {}, {}, restart=True)
                kill.assert_not_called()


if __name__ == "__main__":
    unittest.main()
