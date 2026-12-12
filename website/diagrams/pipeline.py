"""Detection pipeline: sources, event bus, context stage, SIM lanes, correlation, alerts and their stores."""
from njdiagram import Diagram

d = Diagram(1040, 700, "Stages of the NightJar Mast detection pipeline and the tables they keep")
d.legend(20, 14)

# Sources: every one translates its data into NormalizedEvent before the bus.
d.zone(20, 40, 1000, 96, "Sources")
SOURCES = [
    ("Bridge client", "root bridge events"),
    ("Android framework", "towers · signal · SIM"),
    ("LSPosed hook", "radio interface 3.0"),
    ("OEM extension", "OEM key log"),
]
for i, (title, sub) in enumerate(SOURCES):
    x = 40 + i * 245
    d.box(x, 74, 225, 46, title, sub)
    d.arrow([(x + 112, 120), (x + 112, 160)])

d.box(40, 160, 960, 44, "Event bus", "one lane per SIM and one device lane · 4,096 events per queue")

# Middle column: the stages.
d.box(300, 262, 340, 50, "Context stage", "security state per SIM · seen · count")
d.box(300, 352, 340, 50, "SIM lanes · analyzers", "one thread per SIM · 10 ms budget")
d.box(300, 442, 340, 50, "Signals and grouping", "merge · join 10 min · close 15 min")
d.box(300, 532, 340, 50, "Alert manager", "verdict table · gates · fold 30 min")
d.box(300, 622, 340, 50, "Alerts module", "notification · mute · digest")
d.arrow([(470, 204), (470, 262)])
d.arrow([(470, 312), (470, 352)])
d.label(478, 336, "event with context")
d.arrow([(470, 402), (470, 442)])
d.label(478, 426, "findings")
d.arrow([(470, 492), (470, 532)])
d.label(478, 516, "groups")
d.arrow([(470, 582), (470, 622)])
d.label(478, 606, "verdict changes")

# Left column: the recorder and the context data behind the gates.
d.box(40, 262, 210, 50, "Recorder", "every event of every SIM")
d.arrow([(145, 204), (145, 262)])
d.box(40, 352, 210, 50, "events", "serving tower key per row", cylinder=True)
d.arrow([(145, 312), (145, 352)])
d.box(40, 442, 210, 50, "Place history", "two_g_presence · wifi_familiar", cylinder=True)
d.box(40, 532, 210, 50, "Gates", "10 normal causes")
d.arrow([(145, 492), (145, 532)])
d.arrow([(250, 557), (300, 557)])
d.label(275, 551, "fired", anchor="middle")

# Right column: the stores of the stages.
d.box(720, 352, 280, 50, "analyzer_state", "checkpoints · analyzer_history", cylinder=True)
d.box(720, 442, 280, 50, "baselines", "bins per SIM, network and area", cylinder=True)
d.box(720, 532, 280, 50, "Alert tables", "findings · finding_evidence", cylinder=True)
d.box(720, 622, 280, 50, "notifications", "notifications · mutes", cylinder=True)
d.arrow([(640, 377), (720, 377)], both=True)
d.label(680, 371, "saved state", anchor="middle")
d.arrow([(640, 392), (690, 392), (690, 467), (720, 467)], both=True)
d.label(698, 432, "rate tests")
d.arrow([(640, 557), (720, 557)])
d.label(680, 551, "store first", anchor="middle")
d.arrow([(640, 647), (720, 647)])

print("wrote", d.write("pipeline"))
