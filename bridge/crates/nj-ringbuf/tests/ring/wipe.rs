//! User wipe: the file is set to zero and the ring is set up again.

use nj_ringbuf::ring::{HEADER_LEN, OpenOutcome, ReplayGap, Ring};

use crate::support::*;

#[test]
fn wipe_zero_fills_the_file_and_reinitialises_the_header() {
    let dir = TempDir::new("wipe");
    let mut ring = open_small(&dir);
    let mut model = Model::default();
    for i in 0..100u64 {
        model.append(&mut ring, 1, i, 150);
    }
    let old_salt = get_u64(&read_image(dir.path()), H_SALT);
    let cs = ring.commit_seq();

    ring.wipe().unwrap();

    let image = read_image(dir.path());
    assert_eq!(image.len() as u64, SMALL_CAPACITY);
    assert!(
        image[HEADER_LEN..].iter().all(|&b| b == 0),
        "data region must be zero"
    );
    assert!(
        image[44..HEADER_LEN].iter().all(|&b| b == 0),
        "unused header bytes must be zero"
    );
    assert_eq!(&image[H_MAGIC..H_MAGIC + 4], b"NJRB");
    assert_eq!(get_u64(&image, H_WRITE_OFF), 0);
    assert_eq!(get_u64(&image, H_COMMIT_SEQ), cs, "seq does not go back");
    assert_ne!(
        get_u64(&image, H_SALT),
        old_salt,
        "a new salt makes old bytes useless"
    );

    assert!(ring.is_empty());
    assert_eq!(ring.len(), 0);
    assert_eq!(ring.oldest_seq(), None);
    assert!(all_records(&mut ring).is_empty());
    assert_eq!(ring.stats().wipes, 1);

    // A reader that resumes from before the wipe gets a gap.
    let batch = ring.read_batch(cs - 5, 10, 10_000);
    assert_eq!(
        batch.gap,
        Some(ReplayGap {
            requested_from: cs - 5,
            oldest_kept: None
        })
    );

    // The ring keeps working and seqs continue.
    assert_eq!(model.append(&mut ring, 2, 1, 10), cs + 1);
    drop(ring);
    let (mut ring, report) = Ring::open(dir.path(), small_config()).unwrap();
    assert_eq!(report.outcome, OpenOutcome::Recovered);
    let records = all_records(&mut ring);
    assert_eq!(seqs(&records), vec![cs + 1]);
    model.check(&records);
}

#[test]
fn wipe_of_an_empty_ring_works() {
    let dir = TempDir::new("wipe-empty");
    let mut ring = open_small(&dir);
    ring.wipe().unwrap();
    ring.wipe().unwrap();
    assert!(ring.is_empty());
    assert_eq!(ring.append(0, 0, b"a").unwrap(), 1);
}

#[test]
fn wipe_then_reopen_is_empty() {
    let dir = TempDir::new("wipe-reopen");
    let mut ring = open_small(&dir);
    let mut model = Model::default();
    for i in 0..30u64 {
        model.append(&mut ring, 1, i, 400);
    }
    ring.wipe().unwrap();
    drop(ring);
    let (mut ring, report) = Ring::open(dir.path(), small_config()).unwrap();
    assert_eq!(report.outcome, OpenOutcome::Recovered);
    assert_eq!(report.records_kept, 0);
    assert_eq!(report.next_seq, 31);
    assert!(all_records(&mut ring).is_empty());
}

#[test]
fn discard_through_removes_the_oldest_records_and_zeroes_their_bytes() {
    let dir = TempDir::new("discard");
    let mut ring = open_small(&dir);
    let mut model = Model::default();
    for i in 0..40u64 {
        model.append(&mut ring, 1, i, 200);
    }
    let cs = ring.commit_seq();
    let overwritten = ring.stats().overwritten_records;

    let removed = ring.discard_through(10).unwrap();

    assert_eq!(removed, 10);
    assert_eq!(ring.oldest_seq(), Some(11));
    assert_eq!(ring.newest_seq(), Some(cs));
    assert_eq!(ring.len(), 30);
    assert_eq!(
        ring.stats().overwritten_records,
        overwritten,
        "not an overwrite"
    );
    let records = all_records(&mut ring);
    assert_eq!(seqs(&records), (11..=cs).collect::<Vec<u64>>());
    model.check(&records);
    // The removed payloads are gone from the file.
    let image = read_image(dir.path());
    for removed_seq in 1..=10u64 {
        let needle = payload(removed_seq, 200);
        assert!(
            !image.windows(needle.len()).any(|w| w == needle.as_slice()),
            "the payload of seq {removed_seq} must not stay in the file"
        );
    }
    let kept = payload(11, 200);
    assert!(
        image.windows(kept.len()).any(|w| w == kept.as_slice()),
        "a kept payload stays in the file"
    );

    // A reader that resumes inside the removed range gets a gap.
    let batch = ring.read_batch(5, 10, 10_000);
    assert_eq!(
        batch.gap,
        Some(ReplayGap {
            requested_from: 5,
            oldest_kept: Some(11)
        })
    );

    // The removal survives a restart, and the ring keeps working.
    ring.sync().unwrap();
    drop(ring);
    let (mut ring, _) = Ring::open(dir.path(), small_config()).unwrap();
    assert_eq!(
        seqs(&all_records(&mut ring)),
        (11..=cs).collect::<Vec<u64>>()
    );
    assert_eq!(model.append(&mut ring, 2, 99, 50), cs + 1);
}

#[test]
fn discard_through_the_newest_record_empties_the_ring_and_a_lower_seq_removes_nothing() {
    let dir = TempDir::new("discard-all");
    let mut ring = open_small(&dir);
    assert_eq!(
        ring.discard_through(5).unwrap(),
        0,
        "an empty ring has nothing to remove"
    );
    let mut model = Model::default();
    for i in 0..5u64 {
        model.append(&mut ring, 1, i, 100);
    }
    assert_eq!(ring.discard_through(0).unwrap(), 0);
    assert_eq!(ring.len(), 5);
    assert_eq!(ring.discard_through(u64::MAX).unwrap(), 5);
    assert!(ring.is_empty());
    assert_eq!(ring.oldest_seq(), None);
    assert_eq!(ring.append(0, 0, b"a").unwrap(), 6, "seq numbers go on");
}
