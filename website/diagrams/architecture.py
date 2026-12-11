"""System architecture: the app and system processes, the root domain, the Linux kernel and the modem."""
from njdiagram import Diagram

d = Diagram(1040, 860, "NightJar Mast system architecture")

# Outside the phone: the one network peer, and the key.
d.box(20, 10, 180, 36, "Map tile host", nj=False)
d.legend(230, 18)
d.frame(10, 60, 1020, 785, "Rooted Android phone")

# Layer 1: processes in the Android user space.
d.zone(30, 100, 640, 200, "App sandbox · dev.nightjar.mast")
d.box(50, 140, 140, 52, "Encrypted store", "history · alerts", cylinder=True)
d.box(220, 140, 180, 52, "Screens", "widgets · notifications")
d.box(460, 140, 190, 52, "Detection pipeline", "analyzers · correlation · verdict")
d.box(50, 225, 140, 52, "Downloader", "only INTERNET module")
d.box(220, 225, 180, 52, "Enforcement runtime", "journal · call check")
d.box(460, 225, 190, 52, "Bridge client", "EventBatch · WriteRequest")

d.zone(690, 100, 160, 200, "com.android.phone")
d.box(705, 140, 130, 52, "Telephony stack", nj=False)
d.box(705, 225, 130, 52, "LSPosed hook", "telephony events")

d.zone(870, 100, 150, 200, "Framework")
d.box(885, 140, 120, 52, "Telephony APIs", nj=False)
d.box(885, 225, 120, 52, "Connectivity APIs", nj=False)

d.arrow([(555, 225), (555, 192)])
d.label(563, 213, "events")
d.arrow([(460, 166), (400, 166)])
d.label(430, 160, "verdict", anchor="middle")
d.arrow([(500, 140), (500, 124), (120, 124), (120, 134)])
d.label(310, 119, "findings · alerts", anchor="middle")
d.arrow([(310, 192), (310, 225)])
d.label(318, 213, "level · toggles")
d.arrow([(400, 251), (460, 251)])
d.label(430, 245, "write", anchor="middle")
d.arrow([(770, 192), (770, 225)])
d.arrow([(705, 251), (680, 251), (680, 172), (650, 172)])
d.label(684, 214, "binder", anchor="middle")
d.arrow([(945, 100), (945, 92), (600, 92), (600, 140)])
d.label(772, 87, "callbacks", anchor="middle")
d.arrow([(50, 251), (40, 251), (40, 46)])
d.label(48, 70, "HTTPS GET, download only")

# Layer 2: the root domain.
d.zone(30, 350, 990, 230, "Root domain · UID 0 · seccomp socket filter")
d.zone(50, 380, 680, 165, "nightjar-mast-bridge · Rust", accent=True)
d.box(65, 420, 115, 44, "Readers", "one per transport")
d.box(200, 420, 120, 44, "Decoders", "frame to event")
d.box(340, 420, 120, 44, "Event ring", "bounded queue")
d.box(480, 420, 160, 44, "IPC server", "peer check · Hello")
d.box(480, 485, 160, 44, "Guarded writer", "IMEI ban · allow table")
d.arrow([(180, 442), (200, 442)])
d.arrow([(320, 442), (340, 442)])
d.arrow([(460, 442), (480, 442)])
d.arrow([(560, 464), (560, 485)])
d.box(790, 380, 215, 44, "Boot module", "starts bridge · njmast_* chains")
d.box(790, 440, 215, 44, "Exec helper", "cmd phone · iptables · fixed args")
d.box(790, 500, 215, 44, "mutations.jsonl", "journal for Restore", cylinder=True)
d.arrow([(790, 402), (730, 402)])
d.label(760, 396, "starts", anchor="middle")
d.arrow([(640, 495), (715, 495), (715, 462), (790, 462)])
d.arrow([(640, 519), (790, 519)])
d.label(700, 514, "before · after", anchor="middle")

# The boundary crossing between the app and the bridge.
d.arrow([(560, 277), (560, 420)], both=True)
d.label(570, 318, "AF_UNIX @nightjar_mast_bridge", color="#e2e6ee")
d.label(570, 334, "SO_PEERCRED UID · certificate pin")

# Layer 3: the Linux kernel.
d.zone(30, 610, 990, 92, "Linux kernel")
d.box(65, 640, 150, 44, "Netlink", "uevent", nj=False)
d.box(235, 640, 150, 44, "remoteproc", "modem state", nj=False)
d.box(405, 640, 600, 44, "QRTR · AF_QIPCRTR", "QMI and DIAG transport", nj=False)
d.arrow([(90, 640), (90, 464)])
d.arrow([(310, 640), (310, 600), (120, 600), (120, 464)])
d.arrow([(450, 640), (450, 592), (165, 592), (165, 464)], both=True)
d.label(300, 587, "QMI · DIAG reads", anchor="middle")
d.arrow([(600, 529), (600, 640)])
d.label(608, 600, "NV · QMI writes")

# Layer 4: the modem processor.
d.zone(30, 730, 990, 100, "Modem processor")
d.box(405, 765, 290, 48, "QMI services", "DMS · NAS · UIM · PDC · VOICE", nj=False)
d.box(715, 765, 290, 48, "DIAG", "log packets · F3 debug · EFS2", nj=False)
d.arrow([(550, 684), (550, 765)], both=True)
d.arrow([(860, 684), (860, 765)], both=True)

print("wrote", d.write("architecture"))
