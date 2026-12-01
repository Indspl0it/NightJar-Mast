//! File and record format: size, mode, header fields and record layout.

use std::fs;
use std::os::unix::fs::PermissionsExt;

use nj_ringbuf::ring::{
    DEFAULT_CAPACITY_BYTES, ENTRY_HEADER_LEN, HEADER_LEN, MAGIC, OpenOutcome, RING_DIR, Ring,
    RingConfig, VERSION,
};

use crate::support::*;

#[test]
fn first_start_makes_a_64_mib_file_with_mode_0600_and_header() {
    let dir = TempDir::new("default-size");
    let (ring, report) = Ring::open(dir.path(), RingConfig::default()).unwrap();
    assert_eq!(report.outcome, OpenOutcome::Created);
    assert_eq!(report.next_seq, 1);
    assert_eq!(report.records_kept, 0);
    assert_eq!(ring.capacity_bytes(), DEFAULT_CAPACITY_BYTES);

    let file = ring_file(dir.path());
    let meta = fs::metadata(&file).unwrap();
    assert_eq!(meta.len(), 64 * 1024 * 1024);
    assert_eq!(meta.permissions().mode() & 0o777, 0o600);
    let dir_meta = fs::metadata(dir.path().join(RING_DIR)).unwrap();
    assert_eq!(dir_meta.permissions().mode() & 0o777, 0o700);
    assert_eq!(ring.path(), file.as_path());

    let image = read_image(dir.path());
    assert_eq!(&image[H_MAGIC..H_MAGIC + 4], b"NJRB");
    assert_eq!(&image[H_MAGIC..H_MAGIC + 4], &MAGIC);
    assert_eq!(get_u32(&image, H_VERSION), VERSION);
    assert_eq!(get_u64(&image, H_WRITE_OFF), 0);
    assert_eq!(get_u64(&image, H_COMMIT_SEQ), 0);
    assert_eq!(
        get_u64(&image, H_DATA_LEN),
        DEFAULT_CAPACITY_BYTES - HEADER_LEN as u64
    );
}

#[test]
fn profile_override_sets_the_file_size() {
    let dir = TempDir::new("profile-size");
    let config = RingConfig::from_profile_mib(Some(16)).unwrap();
    // The ring stays open while the file size is checked.
    let (_ring, _) = Ring::open(dir.path(), config).unwrap();
    assert_eq!(
        fs::metadata(ring_file(dir.path())).unwrap().len(),
        16 * 1024 * 1024
    );
    assert!(RingConfig::from_profile_mib(Some(15)).is_err());
    assert!(RingConfig::from_profile_mib(Some(257)).is_err());
    assert_eq!(
        RingConfig::from_profile_mib(Some(256))
            .unwrap()
            .capacity_bytes(),
        256 * 1024 * 1024
    );
}

#[test]
fn existing_file_with_loose_mode_is_set_back_to_0600() {
    let dir = TempDir::new("mode-repair");
    drop(open_small(&dir));
    let file = ring_file(dir.path());
    fs::set_permissions(&file, fs::Permissions::from_mode(0o644)).unwrap();
    fs::set_permissions(dir.path().join(RING_DIR), fs::Permissions::from_mode(0o755)).unwrap();
    let (_ring, report) = Ring::open(dir.path(), small_config()).unwrap();
    assert_eq!(report.outcome, OpenOutcome::Recovered);
    assert_eq!(
        fs::metadata(&file).unwrap().permissions().mode() & 0o777,
        0o600
    );
    assert_eq!(
        fs::metadata(dir.path().join(RING_DIR))
            .unwrap()
            .permissions()
            .mode()
            & 0o777,
        0o700
    );
}

#[test]
fn record_layout_is_len_crc_seq_ts_kind_payload() {
    let dir = TempDir::new("record-layout");
    let mut ring = open_small(&dir);
    let seq = ring.append(7, 123_456_789, b"hello").unwrap();
    assert_eq!(seq, 1);

    let image = read_image(dir.path());
    let salt = get_u64(&image, H_SALT);
    let rec = &image[HEADER_LEN..HEADER_LEN + 32];
    assert_eq!(get_u32(rec, 0), 5, "len");
    assert_eq!(get_u64(rec, 8), 1, "seq");
    assert_eq!(get_u64(rec, 16), 123_456_789, "ts_elapsed_ns");
    assert_eq!(u16::from_le_bytes([rec[24], rec[25]]), 7, "kind");
    assert_eq!(&rec[ENTRY_HEADER_LEN..ENTRY_HEADER_LEN + 5], b"hello");
    assert!(
        rec[ENTRY_HEADER_LEN + 5..].iter().all(|&b| b == 0),
        "padding"
    );

    // CRC-32C over salt, len, seq, ts, kind and payload.
    let crc = crc32c::crc32c(&salt.to_le_bytes());
    let crc = crc32c::crc32c_append(crc, &rec[0..4]);
    let crc = crc32c::crc32c_append(crc, &rec[8..ENTRY_HEADER_LEN + 5]);
    assert_eq!(get_u32(rec, 4), crc, "crc32c");

    assert_eq!(get_u64(&image, H_COMMIT_SEQ), 1);
    assert_eq!(get_u64(&image, H_WRITE_OFF), 32);
}

#[test]
fn commit_seq_in_the_header_follows_each_append() {
    let dir = TempDir::new("commit-follows");
    let mut ring = open_small(&dir);
    let mut model = Model::default();
    for i in 0..200u64 {
        let seq = model.append(&mut ring, (i % 4) as u16, i, (i as usize * 37) % 900);
        let image = read_image(dir.path());
        assert_eq!(get_u64(&image, H_COMMIT_SEQ), seq);
        assert_eq!(ring.commit_seq(), seq);
        let w = get_u64(&image, H_WRITE_OFF) as usize;
        assert!(
            w.is_multiple_of(8) && w + 32 <= SMALL_DATA_LEN,
            "write_off {w} out of range"
        );
    }
    model.check(&all_records(&mut ring));
}

#[test]
fn each_ring_gets_its_own_salt() {
    let a = TempDir::new("salt-a");
    let b = TempDir::new("salt-b");
    drop(open_small(&a));
    drop(open_small(&b));
    assert_ne!(
        get_u64(&read_image(a.path()), H_SALT),
        get_u64(&read_image(b.path()), H_SALT)
    );
}
