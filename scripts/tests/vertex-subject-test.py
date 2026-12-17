import base64
import json
from pathlib import Path
import runpy
import unittest

validate = runpy.run_path(str(Path(__file__).resolve().parents[1] / "publish-vertex-subject.py"))["validate_assertion"]


class VertexSubjectTest(unittest.TestCase):
    def assertion(self, **overrides):
        claims = {"tid": "tenant", "oid": "principal", "aud": "api://vertex", "exp": 600}
        claims.update(overrides)
        encoded = base64.urlsafe_b64encode(json.dumps(claims).encode()).decode().rstrip("=")
        return f"header.{encoded}.signature"

    def test_all_expected_claims(self):
        validate(self.assertion(), "tenant", "principal", "api://vertex", 0)

    def test_rejects_wrong_identity_or_expiring_assertion(self):
        for overrides in ({"tid": "other"}, {"oid": "other"}, {"aud": "other"}, {"exp": 300}):
            with self.subTest(overrides=overrides), self.assertRaises(ValueError):
                validate(self.assertion(**overrides), "tenant", "principal", "api://vertex", 0)

    def test_rejects_unsafe_header_input(self):
        with self.assertRaises(ValueError):
            validate(self.assertion() + "\n", "tenant", "principal", "api://vertex", 0)


if __name__ == "__main__":
    unittest.main()
