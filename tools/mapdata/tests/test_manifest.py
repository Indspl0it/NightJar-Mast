import base64
import copy
import json
import tempfile
import unittest
from pathlib import Path

from mapdata import ed25519, geometry
from mapdata.build import run_build, verify_site
from mapdata.manifest import (
    ManifestError,
    RegionEntry,
    build_manifest,
    canonical_bytes,
    sign_manifest,
    slugify,
    validate,
    verify_manifest,
)

SEED = bytes.fromhex("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60")
PUBLIC = bytes.fromhex("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a")
SIGNATURE_OF_EMPTY = bytes.fromhex(
    "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e065224901555fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b"
)
SQUARE = [(77.0, 12.0), (78.0, 12.0), (78.0, 13.0), (77.0, 13.0), (77.0, 12.0)]
SHA = "ab" * 32


def entry(region_id="in-karnataka", build="20261201", size=1000) -> RegionEntry:
    return RegionEntry(
        id=region_id, name="Karnataka", country="IN", bbox=(77.0, 12.0, 78.0, 13.0),
        polygon=[SQUARE], bytes=size, sha256=SHA, build=build,
    )


class Ed25519Test(unittest.TestCase):
    def test_rfc8032_vector(self):
        self.assertEqual(ed25519.public_key(SEED), PUBLIC)
        self.assertEqual(ed25519.sign(SEED, b""), SIGNATURE_OF_EMPTY)
        self.assertTrue(ed25519.verify(PUBLIC, b"", SIGNATURE_OF_EMPTY))

    def test_changed_message_or_signature_fails(self):
        self.assertFalse(ed25519.verify(PUBLIC, b"x", SIGNATURE_OF_EMPTY))
        broken = bytearray(SIGNATURE_OF_EMPTY)
        broken[10] ^= 1
        self.assertFalse(ed25519.verify(PUBLIC, b"", bytes(broken)))
        self.assertFalse(ed25519.verify(PUBLIC, b"", SIGNATURE_OF_EMPTY[:63]))

    def test_spki_form_is_44_bytes_with_the_fixed_prefix(self):
        spki = ed25519.public_key_spki(PUBLIC)
        self.assertEqual(len(spki), 44)
        self.assertTrue(spki.startswith(bytes.fromhex("302a300506032b6570032100")))
        self.assertTrue(spki.endswith(PUBLIC))


class ManifestTest(unittest.TestCase):
    def test_same_input_gives_same_bytes_in_any_order(self):
        first = canonical_bytes(build_manifest("20261201", [entry("b-two"), entry("a-one")]))
        second = canonical_bytes(build_manifest("20261201", [entry("a-one"), entry("b-two")]))
        self.assertEqual(first, second)
        self.assertTrue(first.endswith(b"\n"))
        self.assertLess(first.index(b"a-one"), first.index(b"b-two"))

    def test_signature_checks_the_exact_bytes(self):
        data = canonical_bytes(build_manifest("20261201", [entry()]))
        signature = sign_manifest(SEED, data)
        self.assertEqual(len(signature), 64)
        self.assertTrue(verify_manifest(PUBLIC, data, signature))
        self.assertFalse(verify_manifest(PUBLIC, data.replace(b"Karnataka", b"Karnatakb"), signature))

    def test_entry_fields_and_path(self):
        document = build_manifest("20261201", [entry()])
        region = document["regions"][0]
        self.assertEqual(region["path"], "regions/in-karnataka/20261201.pmtiles")
        self.assertEqual(region["bbox"], [77.0, 12.0, 78.0, 13.0])
        self.assertEqual(region["maxzoom"], 15)

    def test_validate_rejects_each_broken_rule(self):
        good = build_manifest("20261201", [entry()])
        cases = {
            "schema": lambda d: d.update(schema=2),
            "build": lambda d: d.update(build="2026-12"),
            "no regions": lambda d: d.update(regions=[]),
            "id": lambda d: d["regions"][0].update(id="Bad Id"),
            "path": lambda d: d["regions"][0].update(path="../x.pmtiles"),
            "sha": lambda d: d["regions"][0].update(sha256="zz"),
            "size": lambda d: d["regions"][0].update(bytes=0),
            "country": lambda d: d["regions"][0].update(country="india"),
            "zoom": lambda d: d["regions"][0].update(maxzoom=16),
            "bounds": lambda d: d["regions"][0].update(bbox=[10, 0, 5, 1]),
            "open ring": lambda d: d["regions"][0]["polygon"][0].pop(),
            "outside bounds": lambda d: d["regions"][0]["polygon"][0].__setitem__(1, [90.0, 12.0]),
            "duplicate": lambda d: d["regions"].append(copy.deepcopy(d["regions"][0])),
        }
        for label, mutate in cases.items():
            broken = copy.deepcopy(good)
            mutate(broken)
            with self.subTest(label), self.assertRaises(ManifestError):
                validate(broken)

    def test_slugify(self):
        self.assertEqual(slugify("IN-Tamil Nadu"), "in-tamil-nadu")
        self.assertEqual(slugify("  Côte d'Ivoire "), "cte-d-ivoire")
        with self.assertRaises(ManifestError):
            slugify("***")


class GeometryTest(unittest.TestCase):
    def test_simplify_drops_collinear_points_and_closes_the_ring(self):
        ring = [(0.0, 0.0), (0.5, 0.0), (1.0, 0.0), (1.0, 1.0), (0.0, 1.0), (0.0, 0.0)]
        simple = geometry.simplify_ring(ring, 0.01)
        self.assertEqual(simple[0], simple[-1])
        self.assertNotIn((0.5, 0.0), simple)
        self.assertEqual(len(simple), 5)

    def test_tiny_ring_is_dropped(self):
        tiny = [(0.0, 0.0), (0.001, 0.0), (0.001, 0.001), (0.0, 0.001), (0.0, 0.0)]
        self.assertEqual(geometry.simplify_outline([tiny]), [])

    def test_point_in_outline_and_bounds(self):
        self.assertTrue(geometry.point_in_outline(77.5, 12.5, [SQUARE]))
        self.assertFalse(geometry.point_in_outline(79.0, 12.5, [SQUARE]))
        self.assertEqual(geometry.bounds([SQUARE]), (77.0, 12.0, 78.0, 13.0))

    def test_area_of_one_degree_square_near_equator(self):
        square = [(0.0, 0.0), (1.0, 0.0), (1.0, 1.0), (0.0, 1.0), (0.0, 0.0)]
        self.assertAlmostEqual(geometry.ring_area_km2(square), 12_364, delta=200)


def _feature(name, iso, ring, **extra):
    props = {"NAME": name, "ISO_A2_EH": iso}
    props.update(extra)
    return {
        "type": "Feature",
        "properties": props,
        "geometry": {"type": "Polygon", "coordinates": [[[x, y] for x, y in ring]]},
    }


def _box(west, south, east, north):
    return [(west, south), (east, south), (east, north), (west, north), (west, south)]


class BuildTest(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.TemporaryDirectory()
        self.root = Path(self.dir.name)
        admin0 = {
            "type": "FeatureCollection",
            "features": [
                _feature("Smallland", "SL", _box(5.0, 45.0, 6.0, 46.0)),
                _feature("Bigland", "BL", _box(20.0, 0.0, 60.0, 30.0)),
            ],
        }
        admin1 = {
            "type": "FeatureCollection",
            "features": [
                _feature("West", "BL", _box(20.0, 0.0, 40.0, 30.0)),
                _feature("East", "BL", _box(40.0, 0.0, 60.0, 30.0)),
            ],
        }
        self.admin0 = self.root / "a0.geojson"
        self.admin1 = self.root / "a1.geojson"
        self.admin0.write_text(json.dumps(admin0), encoding="utf-8")
        self.admin1.write_text(json.dumps(admin1), encoding="utf-8")
        self.calls = []

    def tearDown(self):
        self.dir.cleanup()

    def extract(self, planet, region_file, output, zoom):
        self.calls.append((output.parent.name, zoom))
        output.parent.mkdir(parents=True, exist_ok=True)
        output.write_bytes((output.parent.name + str(zoom)).encode() * 10)

    def build(self, out, **kwargs):
        return run_build(
            planet=self.root / "planet.pmtiles", admin0=self.admin0, admin1=self.admin1,
            build="20261201", seed=SEED, out=out, extract=self.extract, **kwargs,
        )

    def test_large_country_is_split_and_small_country_is_whole(self):
        report = self.build(self.root / "out1")
        self.assertEqual([r["id"] for r in report["regions"]], ["bl-east", "bl-west", "sl"])

    def test_two_builds_are_byte_identical_and_verify(self):
        self.build(self.root / "out1")
        self.build(self.root / "out2")
        for name in ("manifest.json", "manifest.json.sig"):
            self.assertEqual((self.root / "out1/v1" / name).read_bytes(), (self.root / "out2/v1" / name).read_bytes())
        public_b64 = base64.b64encode(ed25519.public_key_spki(PUBLIC)).decode()
        self.assertEqual(verify_site(self.root / "out1/v1", public_b64), [])

    def test_verify_finds_a_changed_region_file(self):
        self.build(self.root / "out1")
        (self.root / "out1/v1/regions/sl/20261201.pmtiles").write_bytes(b"changed")
        public_b64 = base64.b64encode(ed25519.public_key_spki(PUBLIC)).decode()
        problems = verify_site(self.root / "out1/v1", public_b64)
        self.assertEqual(len(problems), 1)
        self.assertIn("sl", problems[0])

    def test_region_over_budget_is_cut_again_at_zoom_14(self):
        report = self.build(self.root / "out1", budget_bytes=10, only=["sl"])
        self.assertEqual([(z) for _, z in self.calls], [15, 14])
        self.assertEqual(report["regions"][0]["maxzoom"], 14)
        self.assertTrue(report["regions"][0]["over_budget"])

    def test_dry_run_cuts_nothing_and_unknown_id_is_an_error(self):
        report = self.build(self.root / "out1", dry_run=True)
        self.assertEqual(self.calls, [])
        self.assertEqual(len(report["regions"]), 3)
        with self.assertRaises(ManifestError):
            self.build(self.root / "out3", only=["nope"])


if __name__ == "__main__":
    unittest.main()
