//! Test keys, a valid synthetic profile and temporary directories.

use std::fs;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};

use ed25519_dalek::{Signer, SigningKey};
use nj_profile::{ProfileError, ProfileVerifier};
use nj_proto::v1::{Configure, QdbDigest};
use serde_json::{Value, json};

/// The result type of the tests.
pub type TestResult = Result<(), Box<dyn std::error::Error>>;

/// A synthetic test signing key. Never the production data key.
pub fn test_key() -> SigningKey {
    SigningKey::from_bytes(&[0x42; 32])
}

/// A second test key, for "signed by the wrong key" cases.
pub fn other_key() -> SigningKey {
    SigningKey::from_bytes(&[0x17; 32])
}

/// The verifier for [`test_key`].
pub fn test_verifier() -> Result<ProfileVerifier, ProfileError> {
    ProfileVerifier::from_public_key(&test_key().verifying_key().to_bytes())
}

/// Signs `bytes` with `key`.
pub fn sign(key: &SigningKey, bytes: &[u8]) -> Vec<u8> {
    key.sign(bytes).to_bytes().to_vec()
}

/// The main database digest of [`profile_json`].
pub const MAIN_SHA: [u8; 32] = [0x11; 32];
/// The main database GUID of [`profile_json`].
pub const MAIN_GUID: [u8; 16] = [0x01; 16];
/// The OEM database digest of [`profile_json`].
pub const OEM_SHA: [u8; 32] = [0x22; 32];
/// The OEM database GUID of [`profile_json`].
pub const OEM_GUID: [u8; 16] = [0x02; 16];

/// A valid synthetic device profile, with every field the bridge uses.
pub fn profile_json() -> Value {
    json!({
        "schemaVersion": 1,
        "profile": "test-phone",
        "version": 3,
        "match": { "manufacturer": "TestCo", "model": ["TP-1"], "fingerprint_prefix": [] },
        "chipset": "qualcomm",
        "backend": "qualcomm",
        "transports": {
            "diag": "qrtr",
            "diag_cmd": { "svc": 4097, "version": 1, "node": 0, "port": 35 },
            "dci": { "version": 3, "port": 38 },
            "log_order": ["dci", "diag_router", "mdlog"],
            "known_modem_clients": [{ "name": "test_client", "process": "test.process" }]
        },
        "qrtr_services": { "dms": 2, "nas": 3, "uim": 11 },
        "qdb": {
            "source": "modem_partition",
            "path": "image/test/qdsp6m.qdb",
            "f3_map": "test-modem-1.0",
            "qdbs": [
                {
                    "guid": "01010101010101010101010101010101",
                    "sha256": "1111111111111111111111111111111111111111111111111111111111111111",
                    "build_id": "TEST.MODEM.1.0-00001",
                    "role": "main"
                },
                {
                    "guid": "02020202020202020202020202020202",
                    "sha256": "2222222222222222222222222222222222222222222222222222222222222222",
                    "role": "modem_oem"
                }
            ]
        },
        "ota_logs": "unknown",
        "mask_sets": {
            "minimal": { "ssids": [{ "ssid": 3000 }] },
            "standard": {
                "base": "vendor_diag_cfg",
                "ssids": [{ "ssid": 3000 }, { "ssid": 4000, "level_mask": 255 }],
                "log_codes": [{ "first": 45056, "last": 45311 }]
            },
            "research": {
                "ssid_ranges": [{ "first": 3000, "last": 3013 }],
                "mtrace_clients": [
                    { "client": 13, "level_mask": 3 },
                    { "client": 47, "level_mask": 7 },
                    { "client": 83, "level_mask": 0 }
                ]
            }
        },
        "nv_allowlist": [
            {
                "path": "/nv/item_files/test/feature_flag",
                "encoding": "u8_bool",
                "max_bytes": 1,
                "applies": "on_modem_restart",
                "revert": "restore_prev"
            }
        ],
        "backup_partitions": ["modemst1", "modemst2"],
        "gps_conf": [],
        "oem": {},
        "quirks": []
    })
}

/// A valid synthetic F3 map for [`profile_json`].
pub fn f3_map_json() -> Value {
    json!({
        "schemaVersion": 1,
        "map": "test-modem-1.0",
        "version": 2,
        "qdb_match": {
            "build_prefix": "TEST.MODEM.1.0",
            "qdb_sha256": ["1111111111111111111111111111111111111111111111111111111111111111"]
        },
        "rules": []
    })
}

/// JSON bytes of `value`.
pub fn bytes(value: &Value) -> Result<Vec<u8>, serde_json::Error> {
    serde_json::to_vec(value)
}

/// A `Configure` for `profile`, signed with `key`, from a valid app.
pub fn configure_for(key: &SigningKey, profile: &[u8]) -> Configure {
    Configure {
        profile_bytes: profile.to_vec(),
        profile_sig: sign(key, profile),
        qdb_sha256: MAIN_SHA.to_vec(),
        app_uid: 10_123,
        cert_pin: vec![0xAB; 32],
        qdbs: vec![
            QdbDigest {
                guid: MAIN_GUID.to_vec(),
                sha256: MAIN_SHA.to_vec(),
            },
            QdbDigest {
                guid: OEM_GUID.to_vec(),
                sha256: OEM_SHA.to_vec(),
            },
        ],
    }
}

/// A fresh, empty directory for one test.
pub fn temp_state_dir(tag: &str) -> Result<PathBuf, std::io::Error> {
    static COUNTER: AtomicU64 = AtomicU64::new(0);
    let n = COUNTER.fetch_add(1, Ordering::Relaxed);
    let dir = Path::new(env!("CARGO_TARGET_TMPDIR"))
        .join(format!("nj-profile-{tag}-{}-{n}", std::process::id()));
    if dir.exists() {
        fs::remove_dir_all(&dir)?;
    }
    fs::create_dir_all(&dir)?;
    Ok(dir)
}

/// Removes `pointer` (a JSON pointer such as `/qdb/path`) from `value`. Returns false when the
/// parent or the member does not exist.
pub fn remove(value: &mut Value, pointer: &str) -> bool {
    let Some((parent, member)) = pointer.rsplit_once('/') else {
        return false;
    };
    value
        .pointer_mut(parent)
        .and_then(Value::as_object_mut)
        .and_then(|object| object.remove(member))
        .is_some()
}

/// Sets `pointer` in `value` to `new`. Returns false when the target does not exist.
pub fn set(value: &mut Value, pointer: &str, new: Value) -> bool {
    match value.pointer_mut(pointer) {
        Some(slot) => {
            *slot = new;
            true
        }
        None => false,
    }
}
