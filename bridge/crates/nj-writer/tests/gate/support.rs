//! Synthetic profiles and requests for the gate tests.

use std::fs;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};

use nj_profile::ActiveProfile;
use nj_profile::parse::parse_verified;
use nj_proto::v1::WriteRequest;
use nj_proto::v1::write_request::{ExpectPrev, Target};
use nj_writer::gate::GateContext;
use serde_json::{Value, json};

/// The result type of the tests.
pub type TestResult = Result<(), Box<dyn std::error::Error>>;

/// The writable test path on the allow-list of [`profile`].
pub const FLAG_PATH: &str = "/nv/item_files/test/feature_flag";

fn nv(path: &str, encoding: &str, max: u32, writable: bool) -> Value {
    json!({
        "path": path,
        "encoding": encoding,
        "max_bytes": max,
        "writable": writable,
        "applies": "on_modem_restart",
        "revert": "restore_prev"
    })
}

/// A valid synthetic profile JSON with one allow-list entry.
pub fn profile_json() -> Value {
    json!({
        "schemaVersion": 1,
        "profile": "test-phone",
        "version": 1,
        "transports": { "diag": "qrtr" },
        "qrtr_services": {},
        "qdb": {
            "source": "modem_partition",
            "path": "image/test/qdsp6m.qdb",
            "f3_map": "test-modem-1.0",
            "qdbs": [{
                "guid": "01010101010101010101010101010101",
                "sha256": "1111111111111111111111111111111111111111111111111111111111111111"
            }]
        },
        "mask_sets": {
            "minimal": { "ssids": [{ "ssid": 3000 }] },
            "standard": { "ssids": [{ "ssid": 3000 }] },
            "research": { "ssids": [{ "ssid": 3000 }] }
        },
        "nv_allowlist": [nv(FLAG_PATH, "u8_bool", 1, true)],
        "backup_partitions": ["modemst1"]
    })
}

/// The parsed signed profile. Writes are enabled.
pub fn profile() -> Result<ActiveProfile, serde_json::Error> {
    Ok(parse_verified(&serde_json::to_vec(&profile_json())?))
}

/// A context with research mode off.
pub fn ctx(profile: &ActiveProfile) -> GateContext<'_> {
    GateContext {
        profile,
        research_on: false,
    }
}

/// A context with research mode on.
pub fn research_ctx(profile: &ActiveProfile) -> GateContext<'_> {
    GateContext {
        profile,
        research_on: true,
    }
}

/// A valid EFS write request for `path`.
pub fn efs_write(path: &str, value: &[u8]) -> WriteRequest {
    WriteRequest {
        txn_id: 7,
        action_id: String::from("test_action"),
        target: Some(Target::EfsPath(path.to_owned())),
        bytes: value.to_vec(),
        unlink: false,
        expect_prev: Some(ExpectPrev::PrevBytes(vec![0])),
        request_id: 0,
    }
}

/// A fresh, empty directory for one test.
pub fn temp_state_dir(tag: &str) -> Result<PathBuf, std::io::Error> {
    static COUNTER: AtomicU64 = AtomicU64::new(0);
    let n = COUNTER.fetch_add(1, Ordering::Relaxed);
    let dir = Path::new(env!("CARGO_TARGET_TMPDIR"))
        .join(format!("nj-writer-{tag}-{}-{n}", std::process::id()));
    if dir.exists() {
        fs::remove_dir_all(&dir)?;
    }
    fs::create_dir_all(&dir)?;
    Ok(dir)
}
