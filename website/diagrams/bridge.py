"""Root bridge internals: reader threads, queues, decode pool, writer thread, sinks, IPC server and writer gate."""
from njdiagram import LINE, Diagram

d = Diagram(1040, 880, "Internals of the NightJar Mast root bridge")


def line(points: list[tuple[float, float]]) -> None:
    """A connector without an arrow head, for a shared bus line."""
    path = "M" + " L".join(f"{px},{py}" for px, py in points)
    d.parts.append(f'<path d="{path}" fill="none" stroke="{LINE}" stroke-width="1.3"/>')


d.legend(20, 14)

# The kernel and modem interfaces that the readers open.
d.zone(20, 40, 840, 92, "Kernel and modem interfaces")
SOURCES = [
    ("DIAG log files", "diag_mdlog · HDLC"),
    ("QRTR", "QMI NAS · two SIMs"),
    ("QRTR", "QMI UIM · two SIMs"),
    ("remoteproc", "sysfs · uevent"),
    ("/proc", "channel owners"),
]
READERS = [
    ("mdlog", "reader thread"),
    ("qmi-nas", "sub0 · sub1"),
    ("qmi-uim", "sub0 · sub1"),
    ("remoteproc", "reader thread"),
    ("sockaudit", "reader thread"),
]
XS = [40, 205, 370, 535, 700]

d.zone(20, 150, 840, 715, "", accent=True)
d.label(32, 857, "NIGHTJAR-MAST-BRIDGE · SECCOMP SOCKET FILTER", size=12, weight=600, spacing="0.04em")
for x, (title, sub) in zip(XS, SOURCES):
    d.box(x, 74, 150, 44, title, sub, nj=False)
    d.arrow([(x + 75, 118), (x + 75, 190)])
for x, (title, sub) in zip(XS, READERS):
    d.box(x, 190, 150, 46, title, sub)
    d.arrow([(x + 75, 236), (x + 75, 268)])

# Decode stage.
d.box(40, 268, 810, 40, "Frame queues", "one per decode thread · 1,024 frames each · a full queue drops and counts")
d.arrow([(280, 308), (280, 338)])
d.box(40, 338, 480, 52, "Decode pool · 2 threads", "one thread per transport · decoders · normalizers")
d.box(560, 338, 290, 52, "Raw data ring", "131,072 entries · 16 MiB", cylinder=True)
d.arrow([(520, 364), (560, 364)])
d.label(540, 358, "raw", anchor="middle")
d.arrow([(280, 390), (280, 420)])
d.box(40, 420, 480, 40, "Event queue", "4,096 events · a full queue drops and counts")
d.arrow([(280, 460), (280, 490)])
d.box(40, 490, 480, 44, "Writer thread", "each event to every sink, in order")

# Sinks on the writer thread.
SINKS = [
    ("ipc", "event ring"),
    ("health", "health board"),
    ("crash", "last 60 s"),
    ("qrtr", "service watcher"),
    ("restarts", "restart record"),
]
SX = [40, 180, 320, 460, 600]
line([(280, 534), (280, 552)])
line([(104, 552), (664, 552)])
for x, (title, sub) in zip(SX, SINKS):
    d.arrow([(x + 64, 552), (x + 64, 570)])
    d.box(x, 570, 128, 46, title, sub)

# The app endpoint.
d.box(40, 650, 160, 52, "Event ring", "file in state directory", cylinder=True)
d.arrow([(104, 616), (104, 650)])
d.box(230, 650, 300, 52, "IPC server", "@nightjar_mast_bridge · peer check")
d.arrow([(200, 676), (230, 676)])
d.arrow([(800, 390), (800, 662), (530, 662)])
d.label(792, 520, "research streams", anchor="end")
d.label(792, 536, "research mode only", anchor="end")

# Requests from the app.
d.box(40, 750, 220, 52, "Read service", "EFS2 allow-list · QMI read list")
d.box(290, 750, 230, 52, "Guarded writer", "gate · previous value · read-back")
d.box(550, 750, 180, 52, "mutations.jsonl", "pending · verified · failed", cylinder=True)
d.arrow([(300, 702), (300, 726), (150, 726), (150, 750)])
d.arrow([(405, 702), (405, 750)])
d.label(413, 730, "WriteRequest")
d.arrow([(520, 776), (550, 776)])

# Outside the filter: the app and the exec helper.
d.zone(870, 150, 150, 110, "App sandbox")
d.box(880, 190, 130, 52, "NightJar Mast", "dev.nightjar.mast")
d.arrow([(945, 242), (945, 690), (530, 690)], both=True)
d.label(540, 708, "AF_UNIX · peer UID · certificate pin", color="#e2e6ee")

d.zone(870, 730, 150, 135, "Exec helper")
d.box(880, 770, 130, 60, "Fixed commands", "iptables · cmd phone")
d.arrow([(405, 802), (405, 845), (945, 845), (945, 830)])
d.label(675, 838, "mutating commands · writer key", anchor="middle")

print("wrote", d.write("bridge"))
