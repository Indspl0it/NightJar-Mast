"""Device layer: profiles, the registry, chipset backends, the OPLUS extension and capability IDs."""
from njdiagram import Diagram

d = Diagram(1040, 660, "Device layer of NightJar Mast: profiles, registry, backends, OEM extension and capability IDs")
d.legend(20, 14)

# Left: the profile data.
d.zone(20, 40, 280, 420, "profiles · JSON")
PROFILES = [
    ("devices/", "match · NV allow-list · masks"),
    ("chipsets/", "families · do-not-open folders"),
    ("f3maps/", "F3 map per firmware line"),
    ("nvfeatures/", "settings per feature"),
]
for i, (title, sub) in enumerate(PROFILES):
    d.box(40, 80 + i * 70, 240, 50, title, sub)

# Middle: the registry.
d.zone(320, 40, 310, 420, "dal/registry", accent=True)
d.box(340, 90, 270, 50, "Profile matcher", "longest fingerprint prefix wins")
d.box(340, 175, 270, 50, "Generic fallback", "QRTR diag service · SoC")
d.box(340, 260, 270, 50, "Runtime probes", "again on a new build")
d.box(340, 380, 270, 50, "Capability merger", "one status per capability")
d.arrow([(280, 115), (340, 115)])
d.arrow([(475, 140), (475, 175)])
d.label(483, 164, "no match")
d.arrow([(280, 175), (305, 175), (305, 200), (340, 200)])
d.arrow([(475, 310), (475, 380)])
d.label(483, 354, "probe results")

# Right: the providers of the dal/api interfaces.
d.zone(680, 40, 340, 220, "backend/*")
BACKENDS = [
    ("qualcomm", "bridge events"), ("aosp", "framework APIs"),
    ("iradio3", "radio security APIs"), ("bridgeclient", "root bridge client"),
    ("mediatek", "stub"), ("samsung", "stub"),
]
for i, (title, sub) in enumerate(BACKENDS):
    d.box(700 + (i % 2) * 160, 76 + (i // 2) * 60, 145, 46, title, sub)

d.zone(680, 280, 340, 180, "oem/oplus")
OEM = [
    ("keylog", "key-log events"), ("ril", "ISubsysRadio calls"),
    ("samode", "5G mode"), ("scene", "redirect skip"),
    ("pseudocell", "pseudo cell mode"), ("power", "freezer exemption"),
]
for i, (title, sub) in enumerate(OEM):
    d.box(700 + (i % 2) * 160, 314 + (i // 2) * 48, 145, 40, title, sub)

d.arrow([(610, 115), (680, 115)])
d.label(645, 109, "picks", anchor="middle")
d.arrow([(610, 200), (660, 200), (660, 300), (680, 300)])
d.label(690, 274, "oem_extension")
d.arrow([(680, 405), (610, 405)])
d.label(645, 399, "claims", anchor="middle")
d.arrow([(850, 260), (850, 280)])

# Bottom: the capability IDs and their users.
d.box(40, 500, 980, 46, "Capability IDs", "kinds sys · obs · ctl · ctx · oem · data · future")
d.arrow([(475, 430), (475, 500)])
d.box(40, 586, 300, 50, "Feature resolver", "feature state on this phone")
d.box(370, 586, 300, 50, "Detectors · policy · screens", "IDs and normalized events only")
d.box(700, 586, 320, 50, "Compatibility matrix", "tiers T1 to T5")
for x in (190, 520, 860):
    d.arrow([(x, 546), (x, 586)])

print("wrote", d.write("devicelayer"))
