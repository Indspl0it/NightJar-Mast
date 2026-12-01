//! Limits and refusals: payload size, reserved kind, seq overflow, locking,
//! symbolic links, overwrite counters and bounded size.

use std::fs;
use std::os::unix::fs::symlink;

use nj_ringbuf::ring::{
    HEADER_LEN, MAX_PAYLOAD_LEN, MIN_ENTRY_LEN, RING_DIR, Ring, RingConfig, RingError, WRAP_KIND,
};

use crate::support::*;

#[test]
fn too_large_payload_is_refused_and_counted_without_change() {
    let dir = TempDir::new("too-large");
    let mut ring = open_small(&dir);
    let max = ring.max_payload();
    assert_eq!(max, SMALL_DATA_LEN - MIN_ENTRY_LEN);
    let before = read_image(dir.path());
    let err = ring.append(0, 0, &vec![1u8; max + 1]).unwrap_err();
    assert!(
        matches!(err, RingError::PayloadTooLarge { len, max: m } if len == max + 1 && m == max)
    );
    assert_eq!(ring.stats().rejected_too_large, 1);
    assert_eq!(read_image(dir.path()), before);
    assert_eq!(ring.commit_seq(), 0);
}

#[test]
fn large_ring_caps_payload_at_one_mib() {
    let dir = TempDir::new("cap-1mib");
    let config = RingConfig::with_capacity_bytes(4 * 1024 * 1024).unwrap();
    let (mut ring, _) = Ring::open(dir.path(), config).unwrap();
    assert_eq!(ring.max_payload(), MAX_PAYLOAD_LEN);
    assert!(ring.append(0, 0, &vec![2u8; MAX_PAYLOAD_LEN]).is_ok());
    assert!(ring.append(0, 0, &vec![2u8; MAX_PAYLOAD_LEN + 1]).is_err());
}

#[test]
fn record_as_big_as_the_ring_evicts_everything_and_is_kept() {
    let dir = TempDir::new("ring-sized");
    let mut ring = open_small(&dir);
    let mut model = Model::default();
    for i in 0..10u64 {
        model.append(&mut ring, 0, i, 100);
    }
    let max = ring.max_payload();
    let big = model.append(&mut ring, 1, 99, max);
    let records = all_records(&mut ring);
    assert_eq!(seqs(&records), vec![big]);
    model.check(&records);
    assert_eq!(ring.stats().overwritten_records, 10);

    let small = model.append(&mut ring, 2, 100, 5);
    assert_eq!(seqs(&all_records(&mut ring)), vec![small]);
    drop(ring);
    let (mut ring, _) = Ring::open(dir.path(), small_config()).unwrap();
    assert_eq!(seqs(&all_records(&mut ring)), vec![small]);
}

#[test]
fn reserved_kind_is_refused() {
    let dir = TempDir::new("reserved-kind");
    let mut ring = open_small(&dir);
    assert!(
        matches!(ring.append(WRAP_KIND, 0, b"x"), Err(RingError::ReservedKind(k)) if k == WRAP_KIND)
    );
    assert_eq!(ring.stats().rejected_reserved_kind, 1);
    assert_eq!(ring.append(WRAP_KIND - 1, 0, b"x").unwrap(), 1);
}

#[test]
fn empty_payload_and_extreme_values_round_trip() {
    let dir = TempDir::new("extremes");
    let mut ring = open_small(&dir);
    ring.append(0, 0, b"").unwrap();
    ring.append(u16::MAX - 1, u64::MAX, b"z").unwrap();
    let records = all_records(&mut ring);
    assert_eq!(records[0].payload, Vec::<u8>::new());
    assert_eq!(
        (records[1].kind, records[1].ts_elapsed_ns),
        (u16::MAX - 1, u64::MAX)
    );
}

#[test]
fn seq_exhaustion_is_an_error_not_a_wrap() {
    let dir = TempDir::new("seq-max");
    drop(open_small(&dir));
    let mut image = read_image(dir.path());
    set_u64(&mut image, H_COMMIT_SEQ, u64::MAX - 1);
    write_image(dir.path(), &image);
    let (mut ring, report) = Ring::open(dir.path(), small_config()).unwrap();
    assert_eq!(report.next_seq, u64::MAX);
    assert_eq!(ring.append(0, 0, b"last").unwrap(), u64::MAX);
    assert!(matches!(
        ring.append(0, 0, b"more"),
        Err(RingError::SeqExhausted)
    ));
    let records = all_records(&mut ring);
    assert_eq!(seqs(&records), vec![u64::MAX]);
    let batch = ring.read_batch(u64::MAX, 10, 100);
    assert!(batch.gap.is_none());
    assert_eq!(batch.records.len(), 1);
}

#[test]
fn second_open_of_the_same_file_is_locked() {
    let dir = TempDir::new("locked");
    let ring = open_small(&dir);
    assert!(matches!(
        Ring::open(dir.path(), small_config()),
        Err(RingError::Locked)
    ));
    drop(ring);
    assert!(Ring::open(dir.path(), small_config()).is_ok());
}

#[test]
fn symbolic_links_are_refused() {
    let dir = TempDir::new("symlink-file");
    let target = dir.path().join("elsewhere.bin");
    fs::write(&target, b"").unwrap();
    fs::create_dir_all(dir.path().join(RING_DIR)).unwrap();
    symlink(&target, ring_file(dir.path())).unwrap();
    assert!(Ring::open(dir.path(), small_config()).is_err());
    assert_eq!(
        fs::metadata(&target).unwrap().len(),
        0,
        "the link target must not change"
    );

    let dir = TempDir::new("symlink-dir");
    let real = dir.path().join("real");
    fs::create_dir_all(&real).unwrap();
    symlink(&real, dir.path().join(RING_DIR)).unwrap();
    assert!(matches!(
        Ring::open(dir.path(), small_config()),
        Err(RingError::NotRegular)
    ));
}

#[test]
fn ring_path_that_is_a_directory_is_refused() {
    let dir = TempDir::new("dir-as-file");
    fs::create_dir_all(ring_file(dir.path())).unwrap();
    assert!(Ring::open(dir.path(), small_config()).is_err());
}

#[test]
fn missing_state_directory_is_an_error() {
    let dir = TempDir::new("missing");
    assert!(matches!(
        Ring::open(&dir.path().join("absent"), small_config()),
        Err(RingError::Io(_))
    ));
}

#[test]
fn overwrite_counters_account_for_every_record() {
    let dir = TempDir::new("counters");
    let mut ring = open_small(&dir);
    let mut model = Model::default();
    let mut payload_total = 0u64;
    for i in 0..2_000u64 {
        let len = (i as usize * 29) % 500;
        payload_total += len as u64;
        model.append(&mut ring, 0, i, len);
    }
    let stats = ring.stats();
    assert_eq!(stats.appended, 2_000);
    assert_eq!(stats.appended, stats.overwritten_records + ring.len());
    let kept_bytes: u64 = all_records(&mut ring)
        .iter()
        .map(|r| r.payload.len() as u64)
        .sum();
    assert_eq!(stats.overwritten_bytes + kept_bytes, payload_total);
    assert!(stats.wraps > 0);
    assert_eq!(stats.corrupt_bytes_skipped, 0);
    // The file never grows.
    assert_eq!(
        fs::metadata(ring_file(dir.path())).unwrap().len(),
        SMALL_CAPACITY
    );
    assert_eq!(read_image(dir.path()).len(), HEADER_LEN + SMALL_DATA_LEN);
}

#[test]
fn every_write_offset_stays_in_bounds_while_wrapping() {
    let dir = TempDir::new("bounds");
    let mut ring = open_small(&dir);
    let mut model = Model::default();
    let mut rng = XorShift(7);
    for i in 0..3_000u64 {
        let len = (rng.next() % 1800) as usize;
        model.append(&mut ring, 0, i, len);
        if i % 97 == 0 {
            let image = read_image(dir.path());
            let w = get_u64(&image, H_WRITE_OFF) as usize;
            assert!(w.is_multiple_of(8) && w + MIN_ENTRY_LEN <= SMALL_DATA_LEN);
            let records = all_records(&mut ring);
            assert_contiguous(&seqs(&records));
            model.check(&records);
            assert_eq!(records.last().unwrap().seq, ring.commit_seq());
            assert_eq!(records.len() as u64, ring.len());
        }
    }
}
