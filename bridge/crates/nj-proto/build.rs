//! Generates prost types from the contract protobuf files.
//!
//! The protobuf files live in the `contract` module and are the only source of truth. This script
//! reads them in place and never copies them. It runs a pinned, vendored `protoc`, so the build
//! does not depend on a `protoc` install. The prost settings match the cross-language golden
//! check in `contract/golden/rust-check`, so both crates write the same bytes.

use std::env;
use std::io;
use std::path::{Path, PathBuf};

/// Directory of the protobuf files, relative to this crate (`bridge/crates/nj-proto`).
const PROTO_ROOT: &str = "../../../contract/src/main/proto";

/// Files to compile. `ipc.proto` imports `event.proto`, which imports `common.proto`. Prost
/// emits one Rust module for the shared package `nightjar.contract.v1`.
const PROTO_FILES: [&str; 2] = [
    "nightjar/contract/v1/event.proto",
    "nightjar/contract/v1/ipc.proto",
];

fn main() -> io::Result<()> {
    let manifest_dir = PathBuf::from(env::var("CARGO_MANIFEST_DIR").map_err(io::Error::other)?);
    let proto_root = manifest_dir.join(PROTO_ROOT);

    let mut protos: Vec<PathBuf> = Vec::new();
    for name in PROTO_FILES {
        let path = proto_root.join(name);
        if !Path::new(&path).is_file() {
            return Err(io::Error::new(
                io::ErrorKind::NotFound,
                format!("protobuf file not found: {}", path.display()),
            ));
        }
        protos.push(path);
    }

    let protoc = protoc_bin_vendored::protoc_bin_path()
        .map_err(|err| io::Error::other(format!("no vendored protoc: {err:?}")))?;

    // Rebuild when any file under the proto root changes (this includes common.proto).
    println!("cargo:rerun-if-changed={}", proto_root.display());
    println!("cargo:rerun-if-changed=build.rs");

    prost_build::Config::new()
        .protoc_executable(protoc)
        // Map entries keep key order, so encoding is deterministic and matches Wire.
        .btree_map(["."])
        // The generated comments are not needed in the bridge.
        .disable_comments(["."])
        .compile_protos(&protos, &[proto_root])
}
