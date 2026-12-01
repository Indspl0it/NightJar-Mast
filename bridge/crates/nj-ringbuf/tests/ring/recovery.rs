//! Kill and restart: a kill at any point of an append loses at most the
//! uncommitted record, and seq numbers resume without going back.
//!
//! A kill leaves the file as the page cache had it: every store before the
//! kill is there, no store after it is. An append stores the record bytes
//! (with a wrap marker first when it wraps), then `commit_seq`, then
//! `write_off`. The tests build each possible file state from the images
//! before and after one append and open a second ring on it:
//!
//! * any subset of the changed data bytes, header unchanged (kill while the
//!   record bytes go in, in any store order);
//! * all data bytes, header unchanged (kill just before the commit);
//! * all data bytes and `commit_seq`, old `write_off` (kill between the two
//!   header stores);
//! * the complete after image (kill after the append).

use std::collections::BTreeSet;

use nj_ringbuf::ring::{HEADER_LEN, OpenOutcome, ReinitReason, Ring, RingRecord};
use proptest::prelude::*;

use crate::support::*;

/// The four kill points described in the module comment.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum KillPoint {
    PartRecord,
    BeforeCommit,
    BetweenHeaderStores,
    AfterAppend,
}

/// Builds the file state for a kill at `point` during the append that turned `before` into `after`.
fn crash_image(before: &[u8], after: &[u8], point: KillPoint, rng: &mut XorShift) -> Vec<u8> {
    let mut image = before.to_vec();
    if point == KillPoint::AfterAppend {
        return after.to_vec();
    }
    for (dst, src) in image[HEADER_LEN..].iter_mut().zip(&after[HEADER_LEN..]) {
        let take = match point {
            KillPoint::PartRecord => rng.next() & 1 == 1,
            _ => true,
        };
        if take {
            *dst = *src;
        }
    }
    if point == KillPoint::BetweenHeaderStores {
        image[H_COMMIT_SEQ..H_COMMIT_SEQ + 8]
            .copy_from_slice(&after[H_COMMIT_SEQ..H_COMMIT_SEQ + 8]);
    }
    image
}

struct CrashResult {
    report: nj_ringbuf::ring::RecoveryReport,
    records: Vec<RingRecord>,
    ring: Ring,
    _dir: TempDir,
}

fn reopen_image(image: &[u8]) -> CrashResult {
    let dir = TempDir::new("crash");
    write_image(dir.path(), image);
    let (mut ring, report) = Ring::open(dir.path(), small_config()).unwrap();
    let records = read_everything(&mut ring);
    CrashResult {
        report,
        records,
        ring,
        _dir: dir,
    }
}

/// Runs one kill case and checks every recovery rule.
fn check_kill(prefix_sizes: &[usize], crash_len: usize, point: KillPoint, subset_seed: u64) {
    let dir = TempDir::new("kill");
    let mut ring = open_small(&dir);
    let mut model = Model::default();
    for (i, &len) in prefix_sizes.iter().enumerate() {
        model.append(&mut ring, (i % 5) as u16, i as u64 * 1000, len);
    }
    let before_records = all_records(&mut ring);
    let before_cs = ring.commit_seq();
    let before = read_image(dir.path());

    let new_seq = model.append(&mut ring, 9, 77, crash_len);
    let after_records = all_records(&mut ring);
    let after = read_image(dir.path());

    let mut rng = XorShift(subset_seed);
    let image = crash_image(&before, &after, point, &mut rng);
    let mut got = reopen_image(&image);

    assert_eq!(got.report.outcome, OpenOutcome::Recovered);
    // Seqs always increase. Records that the interrupted append overwrote
    // in part may survive in part, so holes are allowed only for a kill
    // while the record bytes go in.
    let got_seqs = seqs(&got.records);
    if point != KillPoint::PartRecord {
        assert_contiguous(&got_seqs);
    }
    model.check(&got.records);

    let before_set: BTreeSet<u64> = before_records.iter().map(|r| r.seq).collect();
    let after_set: BTreeSet<u64> = after_records.iter().map(|r| r.seq).collect();
    let got_set: BTreeSet<u64> = got_seqs.iter().copied().collect();
    match point {
        KillPoint::PartRecord | KillPoint::BeforeCommit => {
            assert_eq!(
                got.report.next_seq,
                before_cs + 1,
                "uncommitted record must not count"
            );
            assert!(
                got_set.is_subset(&before_set),
                "only records from before the kill"
            );
            let mut kept = after_set.clone();
            kept.remove(&new_seq);
            assert!(
                kept.is_subset(&got_set),
                "a committed record that survives the append is lost"
            );
            // The kept records that the append does not touch form the newest run.
            let newest: Vec<u64> = got_seqs
                .iter()
                .copied()
                .filter(|s| kept.contains(s))
                .collect();
            assert_contiguous(&newest);
            if point == KillPoint::BeforeCommit {
                assert!(
                    got.report.uncommitted_tail_dropped,
                    "complete uncommitted record must be reported"
                );
            }
        }
        KillPoint::BetweenHeaderStores | KillPoint::AfterAppend => {
            assert_eq!(got.report.next_seq, new_seq + 1);
            assert_eq!(got.records, after_records, "every committed record is kept");
        }
    }
    assert_eq!(got.report.records_kept, got.records.len() as u64);

    // Seq resumes after the last committed seq, and the ring keeps working.
    let resumed = got.report.next_seq;
    let data = payload(resumed, 40);
    assert_eq!(got.ring.append(1, 5, &data).unwrap(), resumed);
    let last = read_everything(&mut got.ring).pop().unwrap();
    assert_eq!((last.seq, last.payload), (resumed, data));
}

fn kill_point() -> impl Strategy<Value = KillPoint> {
    prop_oneof![
        Just(KillPoint::PartRecord),
        Just(KillPoint::BeforeCommit),
        Just(KillPoint::BetweenHeaderStores),
        Just(KillPoint::AfterAppend),
    ]
}

proptest! {
    #![proptest_config(ProptestConfig {
        cases: 10_000,
        failure_persistence: None,
        ..ProptestConfig::default()
    })]

    /// 10,000 random histories, each killed at a random point of its last append.
    #[test]
    fn kill_at_any_point_keeps_committed_records(
        prefix_sizes in prop::collection::vec(0usize..2000, 0..60),
        crash_len in 0usize..2000,
        point in kill_point(),
        subset_seed in any::<u64>(),
    ) {
        check_kill(&prefix_sizes, crash_len, point, subset_seed);
    }
}

/// Sizes that fill the small ring to just before its end, so the next append wraps.
fn sizes_to_near_end() -> Vec<usize> {
    // 11 records of 1000 bytes take 11 * 1032 = 11352 of 12288 bytes.
    vec![1000; 11]
}

#[test]
fn kill_between_header_stores_keeps_the_record() {
    check_kill(&[10, 20, 30], 40, KillPoint::BetweenHeaderStores, 0);
}

#[test]
fn kill_before_commit_drops_only_the_new_record() {
    check_kill(&[10, 20, 30], 40, KillPoint::BeforeCommit, 0);
}

#[test]
fn kill_during_wrap_at_every_point() {
    for point in [
        KillPoint::PartRecord,
        KillPoint::BeforeCommit,
        KillPoint::BetweenHeaderStores,
        KillPoint::AfterAppend,
    ] {
        for seed in 0..20 {
            check_kill(&sizes_to_near_end(), 1500, point, seed);
        }
    }
}

#[test]
fn kill_on_first_append_of_an_empty_ring() {
    for point in [
        KillPoint::PartRecord,
        KillPoint::BeforeCommit,
        KillPoint::BetweenHeaderStores,
        KillPoint::AfterAppend,
    ] {
        check_kill(&[], 100, point, 3);
    }
}

#[test]
fn clean_reopen_keeps_everything_and_resumes_seq() {
    let dir = TempDir::new("clean-reopen");
    let mut model = Model::default();
    let mut ring = open_small(&dir);
    for i in 0..300u64 {
        model.append(&mut ring, 2, i, (i as usize * 13) % 700);
    }
    let before = all_records(&mut ring);
    let cs = ring.commit_seq();
    drop(ring);

    for _ in 0..3 {
        let (mut ring, report) = Ring::open(dir.path(), small_config()).unwrap();
        assert_eq!(report.outcome, OpenOutcome::Recovered);
        assert_eq!(report.next_seq, cs + 1);
        assert!(!report.uncommitted_tail_dropped);
        assert_eq!(report.corrupt_bytes_skipped, 0);
        assert_eq!(report.oldest_seq, before.first().map(|r| r.seq));
        assert_eq!(report.newest_seq, Some(cs));
        assert_eq!(all_records(&mut ring), before);
    }
}

#[test]
fn reopen_after_each_append_never_reuses_a_seq() {
    let dir = TempDir::new("reopen-each");
    let mut model = Model::default();
    let mut last = 0;
    for i in 0..120u64 {
        let mut ring = open_small(&dir);
        assert_eq!(ring.commit_seq(), last);
        last = model.append(&mut ring, 1, i, (i as usize * 97) % 1500);
        let records = all_records(&mut ring);
        assert_contiguous(&seqs(&records));
        model.check(&records);
        assert_eq!(records.last().unwrap().seq, last);
    }
}

#[test]
fn empty_ring_reopens_empty() {
    let dir = TempDir::new("empty-reopen");
    drop(open_small(&dir));
    let (mut ring, report) = Ring::open(dir.path(), small_config()).unwrap();
    assert_eq!(report.outcome, OpenOutcome::Recovered);
    assert_eq!(report.records_kept, 0);
    assert_eq!(report.oldest_seq, None);
    assert_eq!(report.next_seq, 1);
    assert!(all_records(&mut ring).is_empty());
}

#[test]
fn kill_during_first_create_sets_the_ring_up_again() {
    // The file has its size but the header was not written yet.
    let dir = TempDir::new("kill-create");
    write_image(dir.path(), &vec![0u8; SMALL_CAPACITY as usize]);
    let (mut ring, report) = Ring::open(dir.path(), small_config()).unwrap();
    assert_eq!(
        report.outcome,
        OpenOutcome::Reinitialized(ReinitReason::HeaderInvalid)
    );
    assert_eq!(report.next_seq, 1);
    assert_eq!(ring.append(0, 0, b"x").unwrap(), 1);
}

#[test]
fn kill_during_wipe_clears_again_and_keeps_seq() {
    let dir = TempDir::new("kill-wipe");
    let mut ring = open_small(&dir);
    let mut model = Model::default();
    for i in 0..10u64 {
        model.append(&mut ring, 0, i, 50);
    }
    drop(ring);
    // A wipe first sets write_off to an invalid value, then clears the data.
    let mut image = read_image(dir.path());
    set_u64(&mut image, H_WRITE_OFF, u64::MAX);
    write_image(dir.path(), &image);

    let (mut ring, report) = Ring::open(dir.path(), small_config()).unwrap();
    assert_eq!(
        report.outcome,
        OpenOutcome::Reinitialized(ReinitReason::MutableFieldsInvalid)
    );
    assert_eq!(report.next_seq, 11);
    assert!(all_records(&mut ring).is_empty());
    assert!(read_image(dir.path())[HEADER_LEN..].iter().all(|&b| b == 0));
    assert_eq!(ring.stats().reinitialized, 1);
}

/// Builds the file that power loss can leave: the header page from an older
/// moment, the data pages from a newer one.
fn old_header_new_data(old: &[u8], new: &[u8]) -> Vec<u8> {
    let mut image = new.to_vec();
    image[..HEADER_LEN].copy_from_slice(&old[..HEADER_LEN]);
    image
}

#[test]
fn power_loss_with_an_old_header_never_repeats_a_seq() {
    for seed in 0..60u64 {
        let mut rng = XorShift(seed + 1);
        let dir = TempDir::new("power-loss");
        let mut ring = open_small(&dir);
        let mut model = Model::default();
        let prefix = (rng.next() % 40) as usize;
        for i in 0..prefix {
            model.append(&mut ring, 1, i as u64, (rng.next() % 1500) as usize);
        }
        let old_cs = ring.commit_seq();
        let old = read_image(dir.path());
        let newer = [1usize, 2, 5, 12, 40][(seed % 5) as usize];
        for i in 0..newer {
            model.append(&mut ring, 2, 1000 + i as u64, (rng.next() % 1500) as usize);
        }
        let new = read_image(dir.path());
        drop(ring);

        let image = old_header_new_data(&old, &new);
        let crash = TempDir::new("power-loss-open");
        write_image(crash.path(), &image);
        let (mut ring, report) = Ring::open(crash.path(), small_config()).unwrap();
        assert_eq!(report.outcome, OpenOutcome::Recovered);
        assert_eq!(report.next_seq, old_cs + 1);
        assert!(
            report.uncommitted_tail_dropped,
            "newer entries must be found and cleared"
        );
        let got = read_everything(&mut ring);
        let got_seqs = seqs(&got);
        assert!(
            got_seqs.iter().all(|&s| s <= old_cs),
            "no entry above the header commit_seq"
        );
        model.check(&got);

        // The next appends take the cleared seqs again. Replay must show the
        // new payloads only, with each seq once.
        for i in 0..newer + 3 {
            model.append(&mut ring, 3, 5000 + i as u64, (rng.next() % 900) as usize);
        }
        let got = read_everything(&mut ring);
        seqs(&got);
        model.check(&got);
        assert_eq!(got.last().unwrap().seq, ring.commit_seq());
        drop(ring);

        let (mut ring, report) = Ring::open(crash.path(), small_config()).unwrap();
        assert!(!report.uncommitted_tail_dropped);
        let again = read_everything(&mut ring);
        seqs(&again);
        model.check(&again);
        assert_eq!(again, got);
    }
}

#[test]
fn kill_between_salt_and_header_checksum_keeps_seq() {
    let dir = TempDir::new("kill-salt-crc");
    let mut ring = open_small(&dir);
    for i in 0..10u64 {
        ring.append(0, i, b"data").unwrap();
    }
    drop(ring);
    // A header rewrite stores write_off (invalid while pending) and
    // commit_seq, then the new salt, then the header checksum. Stop it after
    // the salt: the checksum no longer matches.
    let mut image = read_image(dir.path());
    set_u64(&mut image, H_WRITE_OFF, u64::MAX);
    let salt = get_u64(&image, H_SALT);
    set_u64(&mut image, H_SALT, salt ^ 0x9E37_79B9_7F4A_7C15);
    write_image(dir.path(), &image);

    let (mut ring, report) = Ring::open(dir.path(), small_config()).unwrap();
    assert_eq!(
        report.outcome,
        OpenOutcome::Reinitialized(ReinitReason::HeaderInvalid)
    );
    assert_eq!(report.next_seq, 11, "seq must not go back to 1");
    assert!(all_records(&mut ring).is_empty());
    assert_eq!(ring.append(0, 0, b"next").unwrap(), 11);
}
