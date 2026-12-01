"""Tests for privacy_audit.py. Standard library only, no device and no adb.

All identifiers are synthetic: test PLMN 001-01, IMSI 001010000000001, a Luhn-valid test IMEI
built on 00101, and made-up ICCID and number.
"""

import io
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest import mock

import privacy_audit as pa

IMSI = "001010000000001"
IMEI = "001010000000008"
ICCID = "8900101000000000017"
MSISDN = "15550000001"


def parcel(text: str) -> str:
    units = [ord(char) for char in text]
    if len(units) % 2:
        units.append(0)
    words = ["00000000", f"{len(text):08x}"]
    words += [f"{(units[i + 1] << 16) | units[i]:08x}" for i in range(0, len(units), 2)]
    lines = []
    for start in range(0, len(words), 4):
        lines.append(f"  0x{start * 4:08x}: {' '.join(words[start:start + 4])} '....'")
    return "Result: Parcel(\n" + "\n".join(lines) + ")\n"


def identifiers():
    return [
        pa.Identifier("imsi", IMSI),
        pa.Identifier("imei", IMEI),
        pa.Identifier("iccid", ICCID),
        pa.Identifier("msisdn", MSISDN),
        pa.Identifier("home_plmn", "00101"),
    ]


class IdentifierFormats(unittest.TestCase):
    def test_mask_shows_only_the_last_four(self):
        self.assertEqual("***...0001", pa.mask(IMSI))
        self.assertEqual("***", pa.mask("12"))

    def test_repr_never_holds_the_value(self):
        self.assertNotIn(IMSI, repr(pa.Identifier("imsi", IMSI)))

    def test_luhn_checks_the_imei(self):
        self.assertTrue(pa.valid_imei(IMEI))
        self.assertFalse(pa.valid_imei("001010000000009"))
        self.assertFalse(pa.valid_imei("00101000000000"))
        self.assertFalse(pa.valid_imei(""))

    def test_other_formats(self):
        self.assertTrue(pa.valid_imsi(IMSI))
        self.assertFalse(pa.valid_imsi("12345"))
        self.assertTrue(pa.valid_iccid(ICCID))
        self.assertFalse(pa.valid_iccid("1234"))
        self.assertTrue(pa.valid_msisdn(MSISDN))


class ParcelAndContent(unittest.TestCase):
    def test_a_parcel_string_decodes(self):
        self.assertEqual(IMEI, pa.parse_parcel_string(parcel(IMEI)))
        self.assertEqual("ab", pa.parse_parcel_string(parcel("ab")))

    def test_an_exception_or_null_gives_none(self):
        self.assertIsNone(pa.parse_parcel_string("Result: Parcel(  0x00000000: ffffffb5 00000000 '....')"))
        self.assertIsNone(pa.parse_parcel_string("Result: Parcel(  0x00000000: 00000000 ffffffff '....')"))
        self.assertIsNone(pa.parse_parcel_string("service: not found"))
        self.assertIsNone(pa.parse_parcel_string(""))

    def test_a_truncated_parcel_gives_none(self):
        self.assertIsNone(pa.parse_parcel_string("Result: Parcel(  0x00000000: 00000000 0000000f 00300030 '..')"))

    def test_content_rows_parse_and_drop_null(self):
        out = (f"Row: 0 imsi={IMSI}, icc_id={ICCID}, number=NULL\n"
               "Row: 1 imsi=NULL, icc_id=, number=\n")
        rows = pa.parse_content_rows(out, ("imsi", "icc_id", "number"))
        self.assertEqual([{"imsi": IMSI, "icc_id": ICCID}, {}], rows)


class ReadIdentifiers(unittest.TestCase):
    def fake_shell(self, imei_answer):
        def shell(command, serial, check=False):
            if command.startswith("content query"):
                return f"Row: 0 imsi={IMSI}, icc_id={ICCID}, number=+{MSISDN}\nRow: 1 imsi=NULL, icc_id=old, number=\n"
            if command.startswith("service call iphonesubinfo 5 "):
                return imei_answer
            return "Result: Parcel(  0x00000000: ffffffb5 00000000 '....')"
        return shell

    def test_reads_every_kind_and_the_home_plmn(self):
        found, missing = pa.read_identifiers("s", shell=self.fake_shell(parcel(IMEI)))
        kinds = {(ident.kind, ident.value) for ident in found}
        self.assertIn(("imsi", IMSI), kinds)
        self.assertIn(("iccid", ICCID), kinds)
        self.assertIn(("msisdn", MSISDN), kinds)
        self.assertIn(("imei", IMEI), kinds)
        self.assertIn(("home_plmn", "00101"), kinds)
        self.assertEqual([], missing)

    def test_an_imei_that_fails_luhn_counts_as_missing(self):
        found, missing = pa.read_identifiers("s", shell=self.fake_shell(parcel("001010000000009")))
        self.assertIn("imei", missing)
        self.assertNotIn("imei", {ident.kind for ident in found})

    def test_an_empty_sim_table_leaves_everything_missing(self):
        def shell(command, serial, check=False):
            return ""
        _, missing = pa.read_identifiers("s", shell=shell)
        self.assertEqual(["imsi", "iccid", "msisdn", "imei"], missing)

    def test_missing_required_identifiers_are_undecided(self):
        self.assertEqual(pa.UNDECIDED, pa.check_identifiers([], ["imsi"], require_msisdn=False))
        self.assertIsNone(pa.check_identifiers([], ["msisdn"], require_msisdn=False))
        self.assertEqual(pa.UNDECIDED, pa.check_identifiers([], ["msisdn"], require_msisdn=True))


class TextScan(unittest.TestCase):
    def test_each_identifier_is_found_and_reported_without_its_value(self):
        scan = pa.line_scanner(identifiers())
        self.assertEqual(["imsi"], scan(f"I/Tag: imsi={IMSI}"))
        self.assertEqual(["imei"], scan(f"imei {IMEI}"))
        self.assertEqual(["iccid"], scan(f"iccid:{ICCID}"))
        self.assertEqual(["msisdn"], scan("tel:5550000001"))
        self.assertEqual([], scan("I/Tag: nothing here IMSI ***...0001"))

    def test_the_home_plmn_matches_its_forms_but_not_inside_longer_numbers(self):
        scan = pa.line_scanner([pa.Identifier("home_plmn", "00101")])
        self.assertEqual(["home_plmn"], scan("plmn 00101"))
        self.assertEqual(["home_plmn"], scan("plmn 001-01"))
        self.assertEqual(["home_plmn"], scan("plmn 001/01"))
        self.assertEqual([], scan("value 9001019"))

    def test_allowed_fields_are_not_findings(self):
        scan = pa.line_scanner(identifiers(), allow=["imsi"], mmgsdi=True)
        self.assertEqual([], scan(f"imsi={IMSI}"))
        self.assertEqual(["mmgsdi"], scan("F3 mmgsdi_card_init done"))
        allowed = pa.line_scanner(identifiers(), allow=["mmgsdi"], mmgsdi=True)
        self.assertEqual([], allowed("F3 MMGSDI line"))

    def test_hits_are_bounded_and_counted(self):
        scan = pa.line_scanner([pa.Identifier("imsi", IMSI)])
        lines = [IMSI] * (pa.MAX_HITS_KEPT + 7)
        hits, total, count = pa.scan_lines(lines, scan)
        self.assertEqual(pa.MAX_HITS_KEPT, len(hits))
        self.assertEqual(pa.MAX_HITS_KEPT + 7, total)
        self.assertEqual(pa.MAX_HITS_KEPT + 7, count)
        self.assertEqual("line 1", hits[0].where)


class Sockets(unittest.TestCase):
    TCP = (
        "  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode\n"
        "   0: 0100007F:1F90 00000000:0000 0A 00000000:00000000 00:00000000 00000000 10234        0 5555 1\n"
        "   1: 0100007F:1F91 00000000:0000 0A 00000000:00000000 00:00000000 00000000  1000        0 7777 1\n"
        "   2: broken line\n"
        "   3: 0100007F:1F92 00000000:0000 0A 00000000:00000000 00:00000000 00000000     0        0 9999 1\n"
    )

    def test_proc_net_parses_and_skips_bad_lines(self):
        rows = pa.parse_proc_net("/proc/net/tcp", self.TCP)
        self.assertEqual([10234, 1000, 0], [row.uid for row in rows])
        self.assertEqual([5555, 7777, 9999], [row.inode for row in rows])

    def test_app_uid_and_bridge_inodes_are_hits(self):
        rows = pa.parse_proc_net("/proc/net/tcp", self.TCP)
        hits = pa.socket_hits(rows, app_uid=10234, bridge_inodes={9999})
        self.assertEqual([5555, 9999], [row.inode for row in hits])
        self.assertEqual([], pa.socket_hits(rows, app_uid=10999, bridge_inodes=set()))

    def test_package_uid_pids_and_fd_inodes(self):
        self.assertEqual(10234, pa.parse_package_uid("package:dev.nightjar.mast uid:10234\n", "dev.nightjar.mast"))
        self.assertIsNone(pa.parse_package_uid("package:dev.nightjar.mastx uid:1\n", "dev.nightjar.mast"))
        self.assertIsNone(pa.parse_package_uid("", "dev.nightjar.mast"))
        ps = "  PID ARGS\n  812 /data/adb/nightjar-mast/nightjar-bridge --serve\n  900 /system/bin/sh\n"
        self.assertEqual([812], pa.parse_pids(ps, pa.BRIDGE_NAMES))
        fd = "lrwx 0 -> socket:[9999]\nlrwx 1 -> /dev/null\nlrwx 2 -> socket:[12]\n"
        self.assertEqual({9999, 12}, pa.parse_fd_inodes(fd))


class Bundle(unittest.TestCase):
    def test_a_redacted_zip_passes_and_a_leaky_one_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            clean = Path(tmp) / "clean.zip"
            with zipfile.ZipFile(clean, "w") as archive:
                archive.writestr("events.json", '{"imsi":"***...0001"}\n')
            hits, total, files = pa.scan_bundle(clean, identifiers(), allow=[])
            self.assertEqual((0, 1), (total, files))

            leaky = Path(tmp) / "leaky.zip"
            with zipfile.ZipFile(leaky, "w") as archive:
                archive.writestr("events.json", f'{{"imsi":"{IMSI}"}}\n')
                archive.writestr("f3.txt", "mmgsdi card inserted\n")
            hits, total, files = pa.scan_bundle(leaky, identifiers(), allow=[])
            self.assertEqual(2, total)
            self.assertEqual({"imsi", "mmgsdi"}, {hit.kind for hit in hits})
            self.assertTrue(all(IMSI not in hit.where for hit in hits))

            hits, total, _ = pa.scan_bundle(leaky, identifiers(), allow=["imsi"])
            self.assertEqual(["mmgsdi"], [hit.kind for hit in hits])

    def test_a_folder_and_a_single_file_are_scanned(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp) / "bundle"
            folder.mkdir()
            (folder / "a.txt").write_text(f"iccid {ICCID}\n", encoding="utf-8")
            _, total, files = pa.scan_bundle(folder, identifiers(), allow=[])
            self.assertEqual((1, 1), (total, files))
            _, total, files = pa.scan_bundle(folder / "a.txt", identifiers(), allow=[])
            self.assertEqual((1, 1), (total, files))

    def test_a_nested_archive_is_refused(self):
        inner = io.BytesIO()
        with zipfile.ZipFile(inner, "w") as archive:
            archive.writestr("x.txt", IMSI)
        with tempfile.TemporaryDirectory() as tmp:
            outer = Path(tmp) / "outer.zip"
            with zipfile.ZipFile(outer, "w") as archive:
                archive.writestr("inner.zip", inner.getvalue())
            with self.assertRaises(ValueError):
                pa.scan_bundle(outer, identifiers(), allow=[])


class Commands(unittest.TestCase):
    def test_bad_interval_is_undecided(self):
        self.assertEqual(pa.UNDECIDED, pa.main(["sockets", "--interval", "0"]))

    def test_an_unknown_package_is_undecided(self):
        with mock.patch.object(pa.adb, "select_device", return_value="s"), \
                mock.patch.object(pa.adb, "shell", return_value=""):
            self.assertEqual(pa.UNDECIDED, pa.main(["sockets", "--minutes", "0"]))

    def test_a_missing_bundle_is_undecided(self):
        self.assertEqual(pa.UNDECIDED, pa.main(["bundle", "/no/such/bundle.zip"]))


class LogcatScope(unittest.TestCase):
    CLEAN = ["11-22 10:00:00.000  100  100 I NightJar: IMSI ***...0001\n"]
    LEAKY = [f"11-22 10:00:00.000  200  200 I Other: imsi={IMSI}\n"]

    def test_package_names_are_checked(self):
        self.assertTrue(pa.valid_package("dev.nightjar.mast"))
        for bad in ("dev.nightjar.mast; reboot", "nightjar", "1dev.mast", "dev..mast", "dev.mast$(id)", ""):
            self.assertFalse(pa.valid_package(bad), bad)

    def test_filters_are_the_app_uid_then_each_bridge_pid(self):
        self.assertEqual([["--uid=10234"], ["--pid=55"], ["--pid=56"]], pa.logcat_filters(10234, [55, 56]))
        self.assertEqual([["--uid=10234"]], pa.logcat_filters(10234, []))

    def test_a_bad_package_never_reaches_the_device(self):
        with mock.patch.object(pa.adb, "select_device", side_effect=AssertionError("device used")):
            self.assertEqual(pa.UNDECIDED, pa.main(["logcat", "--package", "dev.mast;reboot"]))
            self.assertEqual(pa.UNDECIDED, pa.main(["sockets", "--package", "dev.mast;reboot"]))

    def _run(self, scoped_lines, extra=()):
        calls = []

        def fake_stream(serial, minutes, filters=((),)):
            calls.append([list(f) for f in filters])
            return iter(scoped_lines if filters != ((),) else self.LEAKY)

        with mock.patch.object(pa.adb, "select_device", return_value="s"), \
                mock.patch.object(pa.adb, "shell", return_value="package:dev.nightjar.mast uid:10234\n"), \
                mock.patch.object(pa, "read_identifiers", return_value=(identifiers(), [])), \
                mock.patch.object(pa, "bridge_pids", return_value=[55]), \
                mock.patch.object(pa, "stream_logcat", side_effect=fake_stream):
            code = pa.main(["logcat", *extra])
        return code, calls

    def test_the_gate_scans_only_the_app_and_the_bridge(self):
        code, calls = self._run(self.CLEAN)
        self.assertEqual(pa.PASS, code)
        self.assertEqual([[["--uid=10234"], ["--pid=55"]]], calls)

    def test_an_identifier_in_the_app_lines_is_a_finding(self):
        code, _ = self._run(self.LEAKY)
        self.assertEqual(pa.FINDING, code)

    def test_the_whole_device_scan_is_a_report_that_never_fails(self):
        code, calls = self._run(self.CLEAN, extra=["--whole-device"])
        self.assertEqual(pa.PASS, code)
        self.assertEqual(2, len(calls))

    def test_no_app_lines_is_undecided(self):
        code, _ = self._run([])
        self.assertEqual(pa.UNDECIDED, code)


if __name__ == "__main__":
    unittest.main()
