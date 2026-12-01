//! Generates prost types from the contract protobuf files.

use std::env;
use std::io;
use std::path::PathBuf;

fn main() -> io::Result<()> {
    let manifest_dir = PathBuf::from(env::var("CARGO_MANIFEST_DIR").map_err(io::Error::other)?);
    let proto_root = manifest_dir.join("../../src/main/proto");
    let event_proto = proto_root.join("nightjar/contract/v1/event.proto");
    let protoc = protoc_bin_vendored::protoc_bin_path()
        .map_err(|err| io::Error::other(format!("no vendored protoc: {err:?}")))?;

    println!("cargo:rerun-if-changed={}", proto_root.display());

    prost_build::Config::new()
        .protoc_executable(protoc)
        // Map entries keep key order, as Wire does for the decoded order of the golden files.
        .btree_map(["."])
        .disable_comments(["."])
        .compile_protos(&[event_proto], &[proto_root])
}
