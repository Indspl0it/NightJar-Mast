//! The MediaTek stub opens and closes its node, reads nothing and decodes nothing.

use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::sync::atomic::{AtomicUsize, Ordering};

use nj_core::{BridgeError, Frame, IdleWait, ProtocolCodec, Transport};
use nj_mtk::{
    AT_CODEC_NAME, AtCodec, CANDIDATE_NODES, ELT_CODEC_NAME, EltCodec, MtkTransport,
    TRANSPORT_NAME, find_node_in,
};

/// A shutdown wait that returns at once, so that a test never sleeps.
fn no_wait() -> IdleWait {
    Arc::new(|| {})
}

/// A regular file that stands in for the CCCI node.
fn fake_node(name: &str) -> Result<PathBuf, std::io::Error> {
    let dir = PathBuf::from(env!("CARGO_TARGET_TMPDIR")).join("nj-mtk");
    std::fs::create_dir_all(&dir)?;
    let path = dir.join(name);
    std::fs::write(&path, b"modem bytes that the stub must not read")?;
    Ok(path)
}

#[test]
fn node_choice_takes_the_first_present_candidate() {
    let second = CANDIDATE_NODES.get(1).copied();
    let found = find_node_in(CANDIDATE_NODES, |path| Some(path) == second.map(Path::new));
    assert_eq!(found.as_deref(), second.map(Path::new));
    assert_eq!(find_node_in(CANDIDATE_NODES, |_| false), None);
    assert_eq!(find_node_in(&[], |_| true), None);
    let first = find_node_in(CANDIDATE_NODES, |_| true);
    assert_eq!(first.as_deref(), CANDIDATE_NODES.first().map(Path::new));
}

#[test]
fn open_and_close_the_node() -> Result<(), Box<dyn std::error::Error>> {
    let mut transport = MtkTransport::new(fake_node("open_close")?, no_wait());
    assert_eq!(transport.name(), TRANSPORT_NAME);
    assert!(!transport.is_open());
    transport.open()?;
    assert!(transport.is_open());
    // A second open is a no-op, not a second descriptor.
    transport.open()?;
    assert!(transport.is_open());
    transport.close()?;
    assert!(!transport.is_open());
    // Close again and on a transport that never opened.
    transport.close()?;
    MtkTransport::new(fake_node("never_open")?, no_wait()).close()?;
    Ok(())
}

#[test]
fn a_missing_node_is_an_io_error() {
    let missing = PathBuf::from(env!("CARGO_TARGET_TMPDIR")).join("no-ccci-node");
    let mut transport = MtkTransport::new(missing, no_wait());
    match transport.open() {
        Err(BridgeError::Io { op, .. }) => assert_eq!(op, "mtk open"),
        other => panic!("expected an I/O error, got {other:?}"),
    }
    assert!(!transport.is_open());
}

#[test]
fn read_gives_no_data_and_times_out() -> Result<(), Box<dyn std::error::Error>> {
    let waits = Arc::new(AtomicUsize::new(0));
    let counter = Arc::clone(&waits);
    let waiter: IdleWait = Arc::new(move || {
        counter.fetch_add(1, Ordering::SeqCst);
    });
    let mut transport = MtkTransport::new(fake_node("read")?, waiter);
    transport.open()?;
    let mut frame = Frame::from_bytes(b"old", 7)?;
    match transport.read(&mut frame) {
        Err(BridgeError::Timeout { op, limit_ms }) => {
            assert_eq!(op, "mtk read");
            assert_eq!(limit_ms, 0);
        }
        other => panic!("expected a timeout, got {other:?}"),
    }
    assert!(frame.is_empty());
    // The read blocked on the shutdown wait once and used no timer.
    assert_eq!(waits.load(Ordering::SeqCst), 1);
    Ok(())
}

#[test]
fn read_and_write_need_an_open_node() -> Result<(), Box<dyn std::error::Error>> {
    let mut transport = MtkTransport::new(fake_node("closed")?, no_wait());
    let mut frame = Frame::new();
    assert!(matches!(
        transport.read(&mut frame),
        Err(BridgeError::NotOpen {
            name: TRANSPORT_NAME
        })
    ));
    assert!(matches!(
        transport.write(&frame),
        Err(BridgeError::NotOpen {
            name: TRANSPORT_NAME
        })
    ));
    Ok(())
}

#[test]
fn write_is_refused_on_an_open_node() -> Result<(), Box<dyn std::error::Error>> {
    let path = fake_node("write")?;
    let before = std::fs::read(&path)?;
    let mut transport = MtkTransport::new(path.clone(), no_wait());
    transport.open()?;
    let frame = Frame::from_bytes(b"AT+CFUN=0\r", 0)?;
    assert!(matches!(
        transport.write(&frame),
        Err(BridgeError::Unsupported { .. })
    ));
    transport.close()?;
    assert_eq!(std::fs::read(&path)?, before);
    Ok(())
}

/// Every non-empty input is refused, counted, and adds no frame.
fn check_codec(codec: &mut dyn ProtocolCodec) {
    let mut frames = Vec::new();
    let inputs: [&[u8]; 4] = [&[0x55], &[0x00; 16], &[0xff; 4096], b"OK\r\n"];
    for (count, input) in (1u64..).zip(inputs) {
        assert!(matches!(
            codec.decode(input, 42, &mut frames),
            Err(BridgeError::Unsupported { .. })
        ));
        assert!(frames.is_empty());
        assert_eq!(codec.dropped_frames(), count);
    }
    codec.reset();
    assert_eq!(codec.dropped_frames(), 4);
}

#[test]
fn elt_and_at_decode_are_unsupported_for_every_input() {
    let mut elt = EltCodec::new();
    assert_eq!(elt.name(), ELT_CODEC_NAME);
    check_codec(&mut elt);
    let mut at = AtCodec::new();
    assert_eq!(at.name(), AT_CODEC_NAME);
    check_codec(&mut at);
}

#[test]
fn elt_and_at_encode_are_unsupported_and_leave_the_frame() -> Result<(), BridgeError> {
    let mut out = Frame::from_bytes(b"keep", 3)?;
    assert!(matches!(
        EltCodec::new().encode(b"payload", &mut out),
        Err(BridgeError::Unsupported { .. })
    ));
    assert!(matches!(
        AtCodec::new().encode(b"AT\r", &mut out),
        Err(BridgeError::Unsupported { .. })
    ));
    assert_eq!(out.bytes(), b"keep");
    Ok(())
}
