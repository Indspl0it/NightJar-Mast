//! Corrupt files: no input makes the ring panic, and every record it returns
//! is one that was written.

use std::fs;
use std::os::unix::fs::FileExt;

use nj_ringbuf::ring::{HEADER_LEN, OpenOutcome, ReinitReason, Ring, RingConfig};
use proptest::prelude::*;

use crate::support::*;

/// A filled small ring image and the model of what was written.
fn filled_image(appends: usize) -> (Vec<u8>, Model) {
    let dir = TempDir::new("corrupt-src");
    let mut ring = open_small(&dir);
    let mut model = Model::default();
    for i in 0..appends {
        model.append(&mut ring, (i % 4) as u16, i as u64, 10 + (i * 53) % 600);
    }
    drop(ring);
    (read_image(dir.path()), model)
}

/// Opens `image`, reads everything and checks it against `model`. Returns the report outcome.
fn open_and_check(image: &[u8], model: &Model) -> OpenOutcome {
    let dir = TempDir::new("corrupt");
    write_image(dir.path(), image);
    let (mut ring, report) = Ring::open(dir.path(), small_config()).unwrap();
    let mut from = 0;
    let mut got = Vec::new();
    for _ in 0..10_000 {
        let batch = ring.read_batch(from, 16, 4096);
        if batch.records.is_empty() {
            break;
        }
        model.check(&batch.records);
        got.extend(batch.records.iter().map(|r| r.seq));
        from = batch.next_seq;
    }
    assert!(
        got.windows(2).all(|w| w[0] < w[1]),
        "seqs must increase: {got:?}"
    );
    // The ring still takes records after any damage.
    let seq = ring.append(3, 3, b"after damage").unwrap();
    assert_eq!(seq, report.next_seq);
    report.outcome
}

proptest! {
    #![proptest_config(ProptestConfig {
        cases: 1_000,
        failure_persistence: None,
        ..ProptestConfig::default()
    })]

    /// Random byte damage in the data region.
    #[test]
    fn damaged_data_never_panics_and_never_invents_records(
        appends in 1usize..120,
        flips in prop::collection::vec((0usize..SMALL_DATA_LEN, any::<u8>()), 1..40),
    ) {
        let (mut image, model) = filled_image(appends);
        for (off, byte) in flips {
            image[HEADER_LEN + off] ^= byte | 1;
        }
        let outcome = open_and_check(&image, &model);
        prop_assert_eq!(outcome, OpenOutcome::Recovered);
    }

    /// Random runs of garbage in the data region.
    #[test]
    fn garbage_runs_never_panic(
        appends in 1usize..120,
        start in 0usize..SMALL_DATA_LEN,
        len in 1usize..4000,
        seed in any::<u64>(),
    ) {
        let (mut image, model) = filled_image(appends);
        let mut rng = XorShift(seed);
        let end = (start + len).min(SMALL_DATA_LEN);
        for b in &mut image[HEADER_LEN + start..HEADER_LEN + end] {
            *b = rng.next() as u8;
        }
        open_and_check(&image, &model);
    }

    /// Random damage anywhere, header included.
    #[test]
    fn damage_anywhere_never_panics(
        appends in 0usize..80,
        flips in prop::collection::vec((0usize..SMALL_CAPACITY as usize, any::<u8>()), 1..16),
    ) {
        let (mut image, model) = filled_image(appends);
        for (off, byte) in flips {
            image[off] ^= byte | 1;
        }
        open_and_check(&image, &model);
    }

    /// Random header values with a valid identity.
    #[test]
    fn wild_header_offsets_never_panic(
        appends in 0usize..80,
        write_off in any::<u64>(),
        commit_seq in any::<u64>(),
    ) {
        let (mut image, model) = filled_image(appends);
        set_u64(&mut image, H_WRITE_OFF, write_off);
        set_u64(&mut image, H_COMMIT_SEQ, commit_seq.min(u64::MAX - 1));
        open_and_check(&image, &model);
    }
}

#[test]
fn damaged_magic_or_salt_sets_the_ring_up_again() {
    let (image, model) = filled_image(50);
    let mut bad_magic = image.clone();
    bad_magic[H_MAGIC] ^= 0xFF;
    assert_eq!(
        open_and_check(&bad_magic, &model),
        OpenOutcome::Reinitialized(ReinitReason::HeaderInvalid)
    );
    let mut bad_salt = image.clone();
    bad_salt[H_SALT] ^= 0x01;
    assert_eq!(
        open_and_check(&bad_salt, &model),
        OpenOutcome::Reinitialized(ReinitReason::HeaderInvalid)
    );
    let mut bad_version = image;
    bad_version[H_VERSION] = 99;
    assert_eq!(
        open_and_check(&bad_version, &model),
        OpenOutcome::Reinitialized(ReinitReason::HeaderInvalid)
    );
}

#[test]
fn unaligned_or_out_of_range_write_offset_sets_the_ring_up_again() {
    let (image, model) = filled_image(50);
    for w in [
        3u64,
        SMALL_DATA_LEN as u64,
        SMALL_DATA_LEN as u64 - 8,
        u64::MAX / 2,
    ] {
        let mut bad = image.clone();
        set_u64(&mut bad, H_WRITE_OFF, w);
        assert_eq!(
            open_and_check(&bad, &model),
            OpenOutcome::Reinitialized(ReinitReason::MutableFieldsInvalid),
            "write_off {w}"
        );
    }
}

#[test]
fn file_of_random_bytes_sets_the_ring_up_again() {
    let mut rng = XorShift(42);
    let image: Vec<u8> = (0..SMALL_CAPACITY).map(|_| rng.next() as u8).collect();
    let dir = TempDir::new("random-file");
    write_image(dir.path(), &image);
    let (mut ring, report) = Ring::open(dir.path(), small_config()).unwrap();
    assert_eq!(
        report.outcome,
        OpenOutcome::Reinitialized(ReinitReason::HeaderInvalid)
    );
    assert_eq!(report.next_seq, 1);
    assert!(all_records(&mut ring).is_empty());
    assert!(read_image(dir.path())[HEADER_LEN..].iter().all(|&b| b == 0));
}

#[test]
fn file_of_another_size_is_resized_and_keeps_seq() {
    let (image, _) = filled_image(20);
    for len in [0usize, 10, 4096, 8192, image.len() + 4096] {
        let dir = TempDir::new("resize");
        let mut resized = image.clone();
        resized.resize(len, 0);
        write_image(dir.path(), &resized);
        let (mut ring, report) = Ring::open(dir.path(), small_config()).unwrap();
        let expected = if len == 0 {
            OpenOutcome::Created
        } else {
            OpenOutcome::Reinitialized(ReinitReason::SizeChanged {
                old_len: len as u64,
            })
        };
        assert_eq!(report.outcome, expected);
        assert_eq!(
            fs::metadata(ring_file(dir.path())).unwrap().len(),
            SMALL_CAPACITY
        );
        // The old header survives in files of at least one header field set, so seq continues.
        let expected_next = if len >= 44 { 21 } else { 1 };
        assert_eq!(report.next_seq, expected_next, "old length {len}");
        assert!(all_records(&mut ring).is_empty());
    }
}

#[test]
fn record_damaged_while_open_is_skipped_with_a_gap() {
    let dir = TempDir::new("damage-live");
    let mut ring = open_small(&dir);
    let mut model = Model::default();
    for i in 0..20u64 {
        model.append(&mut ring, 0, i, 100);
    }
    // Record 5 starts at 4 * 128 bytes into the data region (126-byte entries pad to 128).
    // Write one byte in place. Truncating a mapped file is not allowed.
    let image = read_image(dir.path());
    let off = HEADER_LEN + 4 * 128 + 30;
    let file = fs::OpenOptions::new()
        .write(true)
        .open(ring_file(dir.path()))
        .unwrap();
    file.write_all_at(&[image[off] ^ 0xFF], off as u64).unwrap();
    drop(file);

    let first = ring.read_batch(1, usize::MAX, usize::MAX);
    assert!(first.gap.is_none());
    assert_eq!(seqs(&first.records), vec![1, 2, 3, 4]);
    let second = ring.read_batch(first.next_seq, usize::MAX, usize::MAX);
    assert_eq!(second.gap.map(|g| g.requested_from), Some(5));
    assert_eq!(seqs(&second.records), (6..=20).collect::<Vec<_>>());
    model.check(&second.records);
    assert!(ring.stats().read_bad_entries_skipped >= 1);

    // Reading from the start again gives the same result, without a loop.
    let again = ring.read_batch(0, usize::MAX, usize::MAX);
    assert_eq!(seqs(&again.records), vec![1, 2, 3, 4]);

    // Appends that overwrite the damaged record keep working.
    for i in 0..200u64 {
        model.append(&mut ring, 1, i, 100);
    }
    let records = ring.read_batch(0, usize::MAX, usize::MAX).records;
    assert_contiguous(&seqs(&records));
    model.check(&records);

    // After a reopen the scan checks the file again.
    drop(ring);
    let (mut ring, report) = Ring::open(dir.path(), small_config()).unwrap();
    assert_eq!(report.outcome, OpenOutcome::Recovered);
    model.check(&read_everything(&mut ring));
}

#[test]
fn kill_during_resize_keeps_seq_from_the_old_header() {
    // A ring of another size with 20 records.
    let old_dir = TempDir::new("resize-old");
    let config = RingConfig::with_capacity_bytes(2 * SMALL_CAPACITY).unwrap();
    let (mut ring, _) = Ring::open(old_dir.path(), config).unwrap();
    for i in 0..20u64 {
        ring.append(0, i, b"old").unwrap();
    }
    drop(ring);
    let old = read_image(old_dir.path());

    // A resize keeps the old header page and clears the rest. A kill before
    // the new header leaves the old header in a file of the new length.
    let mut image = vec![0u8; SMALL_CAPACITY as usize];
    image[..HEADER_LEN].copy_from_slice(&old[..HEADER_LEN]);
    let dir = TempDir::new("resize-killed");
    write_image(dir.path(), &image);
    let (mut ring, report) = Ring::open(dir.path(), small_config()).unwrap();
    assert_eq!(
        report.outcome,
        OpenOutcome::Reinitialized(ReinitReason::HeaderInvalid)
    );
    assert_eq!(report.next_seq, 21);
    assert!(all_records(&mut ring).is_empty());
    assert_eq!(ring.append(0, 0, b"new").unwrap(), 21);
}
