"""Tests for corpus_tool.py. Standard library only. All values are synthetic."""

import base64
import hashlib
import hmac
import json
import tempfile
import unittest
from pathlib import Path

import corpus_tool as ct

SHA = "a" * 64

GOOD = """# comment
entries:
  - id: ref-device-benign-one
    sha256: {sha}
    source: reference-device
    license: GPL-3.0-only
    labels: [benign]
    days: 7
    redacted: true
    path: ref-device-benign-one.events.jsonl
    fast: true
  - id: lab-sim-id-request
    sha256: "{sha}"
    source: lab-srsran
    license: 'GPL-3.0-only'
    labels:
      - SIM_ID_REQUESTED
      - DOWNGRADE  # trailing comment
    redacted: true
    path: lab/lab-sim-id-request.events.jsonl
  - id: public-snoop-one
    sha256: {sha}
    source: snoopsnitch-public
    license: GPL-3.0-or-later
    labels: [IMSI_CATCHER]
    redacted: true
    url: https://example.org/capture.qmdl
"""


def entry(**overrides):
    base = {
        "id": "ref-device-benign-one",
        "sha256": SHA,
        "source": "reference-device",
        "license": "GPL-3.0-only",
        "labels": ["benign"],
        "days": 7,
        "redacted": True,
        "path": "x.events.jsonl",
    }
    base.update(overrides)
    return {k: v for k, v in base.items() if v is not None}


class Yaml(unittest.TestCase):
    def test_the_supported_subset_parses(self):
        manifest = ct.parse_manifest_yaml(GOOD.format(sha=SHA))
        entries = manifest["entries"]
        self.assertEqual(3, len(entries))
        self.assertEqual(["benign"], entries[0]["labels"])
        self.assertEqual(7, entries[0]["days"])
        self.assertIs(True, entries[0]["fast"])
        self.assertEqual(SHA, entries[1]["sha256"])
        self.assertEqual("GPL-3.0-only", entries[1]["license"])
        self.assertEqual(["SIM_ID_REQUESTED", "DOWNGRADE"], entries[1]["labels"])
        self.assertEqual("https://example.org/capture.qmdl", entries[2]["url"])

    def test_the_committed_manifest_parses(self):
        text = (ct.REPO_CORPUS / "manifest.yaml").read_text(encoding="utf-8")
        self.assertEqual({"entries": []}, ct.parse_manifest_yaml(text))

    def test_bad_forms_fail_with_a_line_number(self):
        for text in (
            "",
            "items: []",
            "entries:\n  id: x",
            "entries:\n  - id: x\n     sha256: y",
            "entries:\n  - id: x\n    id: y",
            "entries:\n  - id: {x: 1}",
            "entries:\n  - id: \"open",
            "entries: [] \n  - id: x",
            "entries:\n\t- id: x",
        ):
            with self.assertRaises(ct.ManifestError, msg=repr(text)):
                ct.parse_manifest_yaml(text)


class Rules(unittest.TestCase):
    def test_a_good_manifest_has_no_errors(self):
        manifest = ct.parse_manifest_yaml(GOOD.format(sha=SHA))
        self.assertEqual([], ct.check_manifest(manifest, corpus_dir=None))

    def test_each_required_field_is_checked(self):
        for key in ct.REQUIRED_KEYS:
            errors = ct.check_entry(entry(**{key: None}), 0, None)
            self.assertTrue(any(f"missing {key}" in e for e in errors), key)

    def test_field_values_are_checked(self):
        cases = {
            "id": "Bad_ID",
            "sha256": "ABC",
            "source": "somewhere",
            "license": " ",
            "labels": [],
            "redacted": False,
        }
        for key, value in cases.items():
            self.assertTrue(ct.check_entry(entry(**{key: value}), 0, None), key)
        self.assertTrue(ct.check_entry(entry(extra=1), 0, None))
        self.assertTrue(ct.check_entry(entry(labels=["benign", "DOWNGRADE"]), 0, None))
        self.assertTrue(ct.check_entry(entry(labels=["lowercase"]), 0, None))
        self.assertTrue(ct.check_entry(entry(labels=["A", "A"], days=None), 0, None))
        self.assertTrue(ct.check_entry(entry(fast="yes"), 0, None))

    def test_benign_entries_need_days(self):
        self.assertTrue(ct.check_entry(entry(days=None), 0, None))
        self.assertTrue(ct.check_entry(entry(days=0), 0, None))
        self.assertTrue(ct.check_entry(entry(days=True), 0, None))
        self.assertEqual([], ct.check_entry(entry(days=7.5), 0, None))
        self.assertEqual([], ct.check_entry(entry(labels=["DOWNGRADE"], days=None), 0, None))

    def test_gpl_public_captures_are_never_committed(self):
        gpl = entry(source="rayhunter-public", path=None, url="https://example.org/a")
        self.assertEqual([], ct.check_entry(gpl, 0, None))
        self.assertTrue(ct.check_entry(dict(gpl, path="a.jsonl"), 0, None))
        self.assertTrue(ct.check_entry(dict(gpl, url="http://example.org/a"), 0, None))
        self.assertTrue(ct.check_entry(entry(url="https://example.org/a"), 0, None))

    def test_paths_stay_inside_the_corpus(self):
        self.assertTrue(ct.check_entry(entry(path="../secret.jsonl"), 0, None))
        self.assertTrue(ct.check_entry(entry(path="/abs.jsonl"), 0, None))

    def test_duplicate_ids_fail(self):
        errors = ct.check_manifest({"entries": [entry(), entry()]}, None)
        self.assertTrue(any("duplicate id" in e for e in errors))

    def test_files_and_digests_are_checked(self):
        with tempfile.TemporaryDirectory() as tmp:
            corpus = Path(tmp)
            (corpus / "x.events.jsonl").write_bytes(b"{}\n")
            digest = hashlib.sha256(b"{}\n").hexdigest()
            self.assertEqual([], ct.check_manifest({"entries": [entry(sha256=digest)]}, corpus))
            self.assertTrue(ct.check_manifest({"entries": [entry()]}, corpus))
            self.assertTrue(ct.check_manifest({"entries": [entry(path="missing.jsonl")]}, corpus))
            gpl = entry(id="gpl-one", source="snoopsnitch-public", path=None,
                        url="https://example.org/a", sha256=digest)
            errors = ct.check_manifest({"entries": [gpl]}, corpus)
            self.assertTrue(any("never commit" in e for e in errors))


class Redaction(unittest.TestCase):
    def test_the_test_salt_hash_is_hmac_sha256_cut_to_16_bytes(self):
        expected = hmac.new(b"nightjar-test-salt", b"imsihash-1", hashlib.sha256).digest()[:16]
        self.assertEqual(base64.b64encode(expected).decode(), ct.test_salt_hash("imsihash-1"))
        self.assertEqual(16, len(base64.b64decode(ct.test_salt_hash("x"))))

    # Invented input values: MCC 999 and 998 are not public networks, and the location is an
    # open-ocean point. The redactor must still replace them with the synthetic test values.
    def event(self, imsi_hash="AAAAAAAAAAAAAAAAAAAAAA==", mcc=999, mnc=99, ci=123456):
        return json.dumps({
            "seq": "7",
            "tsElapsedNs": "123456789012345",
            "simContext": {"imsiHash": {"value": imsi_hash}},
            "cell": {"plmn": {"mcc": mcc, "mnc": mnc}, "ci": ci, "pci": 12},
            "location": {"lat": -30.0, "lon": -20.0},
            "raw": "AQID",
            "plmn": "999-99",
        })

    def test_identifiers_location_and_payloads_are_replaced_or_removed(self):
        redactor = ct.Redactor()
        out = [json.loads(line) for line in ct.redact_lines([self.event(), self.event()], redactor)]
        first = out[0]
        self.assertEqual({"value": ct.test_salt_hash("imsihash-1")}, first["simContext"]["imsiHash"])
        self.assertEqual({"mcc": 1, "mnc": 1}, first["cell"]["plmn"])
        self.assertEqual(1, first["cell"]["ci"])
        self.assertEqual(12, first["cell"]["pci"])
        self.assertEqual("00101", first["plmn"])
        self.assertNotIn("location", first)
        self.assertNotIn("raw", first)
        self.assertEqual("123456789012345", first["tsElapsedNs"])
        self.assertEqual(first, out[1], "the same input maps to the same output")
        self.assertEqual({"location": 2, "raw": 2}, redactor.dropped)

    def test_different_values_get_different_synthetic_values(self):
        lines = [self.event(), self.event(imsi_hash="BBBBBBBBBBBBBBBBBBBBBB==", mcc=998, mnc=123, ci=99)]
        out = [json.loads(line) for line in ct.redact_lines(lines, ct.Redactor())]
        self.assertNotEqual(out[0]["simContext"]["imsiHash"], out[1]["simContext"]["imsiHash"])
        self.assertEqual({"mcc": 2, "mnc": 1}, out[1]["cell"]["plmn"])
        self.assertEqual(2, out[1]["cell"]["ci"])

    def test_a_leftover_digit_run_refuses_without_printing_it(self):
        line = json.dumps({"seq": "1", "note": "id 001010000000001"})
        with self.assertRaises(ct.RedactionError) as raised:
            ct.redact_lines([line], ct.Redactor())
        self.assertIn("line 1", str(raised.exception))
        self.assertIn("$.note", str(raised.exception))
        self.assertNotIn("001010000000001", str(raised.exception))

    def test_named_identifier_fields_are_dropped(self):
        line = json.dumps({"seq": "1", "imsi": "001010000000001", "imei": "001010000000008"})
        out = json.loads(ct.redact_lines([line], ct.Redactor())[0])
        self.assertEqual({"seq": "1"}, out)

    def test_bad_input_refuses_with_a_line_number(self):
        for lines, text in (
            (["not json"], "line 1"),
            (["[1, 2]"], "line 1"),
            (['{"seq": "1"}', '{"context": {}}'], "line 2"),
            ([""], "no events"),
            ([json.dumps({"plmn": "4-4"})], "line 1"),
        ):
            with self.assertRaises(ct.RedactionError) as raised:
                ct.redact_lines(lines, ct.Redactor())
            self.assertIn(text, str(raised.exception))

    def test_a_context_first_line_is_kept_and_redacted(self):
        lines = [json.dumps({"context": {"homePlmn": "00101", "iccidHash": {"value": "x"}}}),
                 json.dumps({"seq": "1"})]
        out = [json.loads(line) for line in ct.redact_lines(lines, ct.Redactor())]
        self.assertEqual("00101", out[0]["context"]["homePlmn"])
        self.assertEqual({"value": ct.test_salt_hash("iccidhash-1")}, out[0]["context"]["iccidHash"])

    def test_deep_nesting_is_refused(self):
        value = {}
        node = value
        for _ in range(ct.MAX_DEPTH + 2):
            node["a"] = {}
            node = node["a"]
        with self.assertRaises(ct.RedactionError):
            ct.redact_lines([json.dumps(value)], ct.Redactor())


class Commands(unittest.TestCase):
    def test_redact_writes_once_and_refuses_to_overwrite(self):
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp) / "export.jsonl"
            src.write_text(json.dumps({"seq": "1"}) + "\n", encoding="utf-8")
            out = Path(tmp) / "out"
            self.assertEqual(0, ct.main(["redact", str(src), str(out), "--name", "ref-one"]))
            self.assertTrue((out / "ref-one.events.jsonl").is_file())
            self.assertEqual(2, ct.main(["redact", str(src), str(out), "--name", "ref-one"]))
            self.assertEqual(2, ct.main(["redact", str(src), str(out), "--name", "Bad Name"]))

    def test_check_on_the_committed_manifest_passes(self):
        self.assertEqual(0, ct.main(["check"]))


if __name__ == "__main__":
    unittest.main()
