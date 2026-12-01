//! Builders for synthetic APK files and fixture directories.
//!
//! The synthetic APKs have the real ZIP and APK Signing Block layout. Their certificates are
//! fixed byte strings for two different keys: the reader hashes certificate bytes and does not
//! parse X.509, so these files exercise the same code as a real signed APK.
#![cfg(test)]
#![allow(dead_code)]

use std::path::PathBuf;
use std::time::{SystemTime, UNIX_EPOCH};

use nj_peerauth::CertPin;
use nj_peerauth::apk::{SIGNING_BLOCK_MAGIC, V2_BLOCK_ID, V3_BLOCK_ID, V31_BLOCK_ID};

/// Certificate bytes of test key A (the pinned key).
pub const KEY_A_CERT: &[u8] = b"synthetic DER certificate of test key A, CN=Test Key A";
/// Certificate bytes of test key B (a different key).
pub const KEY_B_CERT: &[u8] = b"synthetic DER certificate of test key B, CN=Test Key B";

/// Test package name and its app UID.
pub const TEST_PACKAGE: &str = "dev.nightjar.mast";
pub const TEST_UID: u32 = 10_234;

pub fn pin_for(cert: &[u8]) -> CertPin {
    CertPin::from_bytes(nj_peerauth::certificate_sha256(cert))
}

fn len_u32(len: usize) -> [u8; 4] {
    u32::try_from(len)
        .expect("length fits in u32")
        .to_le_bytes()
}

fn len_u64(len: usize) -> [u8; 8] {
    u64::try_from(len)
        .expect("length fits in u64")
        .to_le_bytes()
}

/// `bytes` with a u32 little-endian length in front.
pub fn prefixed(bytes: &[u8]) -> Vec<u8> {
    let mut out = len_u32(bytes.len()).to_vec();
    out.extend_from_slice(bytes);
    out
}

fn prefixed_sequence(items: &[Vec<u8>]) -> Vec<u8> {
    let mut body = Vec::new();
    for item in items {
        body.extend(prefixed(item));
    }
    prefixed(&body)
}

fn certificates(certs: &[&[u8]]) -> Vec<u8> {
    let items: Vec<Vec<u8>> = certs.iter().map(|c| c.to_vec()).collect();
    prefixed_sequence(&items)
}

fn digests() -> Vec<u8> {
    // One digest entry: u32 algorithm ID 0x0103 (SHA-256 RSA PKCS#1), prefixed digest bytes.
    let mut entry = 0x0103u32.to_le_bytes().to_vec();
    entry.extend(prefixed(&[0x11; 32]));
    prefixed_sequence(&[entry])
}

/// One v2 signer with the given certificate chain.
pub fn v2_signer(certs: &[&[u8]]) -> Vec<u8> {
    let mut signed_data = digests();
    signed_data.extend(certificates(certs));
    signed_data.extend(prefixed(&[])); // additional attributes
    let mut signer = prefixed(&signed_data);
    signer.extend(prefixed_sequence(&[vec![0x22; 16]])); // signatures
    signer.extend(prefixed(&[0x33; 16])); // public key
    signer
}

/// One v3 or v3.1 signer with the given certificate chain.
pub fn v3_signer(certs: &[&[u8]]) -> Vec<u8> {
    v3_signer_with_attributes(certs, &[])
}

/// Proof-of-rotation attribute ID in v3 additional attributes.
pub const PROOF_OF_ROTATION_ATTR_ID: u32 = 0x3ba0_6f8c;

/// A v3 additional-attributes body that holds one proof-of-rotation lineage, oldest key first.
pub fn rotation_lineage_attributes(lineage: &[&[u8]]) -> Vec<u8> {
    let mut nodes = Vec::new();
    for cert in lineage {
        let mut node_signed_data = prefixed(cert);
        node_signed_data.extend(0x0103u32.to_le_bytes()); // signature algorithm
        let mut node = prefixed(&node_signed_data);
        node.extend(0u32.to_le_bytes()); // flags
        node.extend(0x0103u32.to_le_bytes()); // signature algorithm
        node.extend(prefixed(&[0x44; 16])); // signature
        nodes.push(node);
    }
    let mut attribute = PROOF_OF_ROTATION_ATTR_ID.to_le_bytes().to_vec();
    attribute.extend(1u32.to_le_bytes()); // lineage version
    attribute.extend(prefixed_sequence(&nodes));
    prefixed(&attribute)
}

/// One v3 or v3.1 signer with the given certificate chain and additional attributes body.
pub fn v3_signer_with_attributes(certs: &[&[u8]], attributes: &[u8]) -> Vec<u8> {
    let mut signed_data = digests();
    signed_data.extend(certificates(certs));
    signed_data.extend(28u32.to_le_bytes()); // min SDK
    signed_data.extend(0x7fff_ffffu32.to_le_bytes()); // max SDK
    signed_data.extend(prefixed(attributes)); // additional attributes
    let mut signer = prefixed(&signed_data);
    signer.extend(28u32.to_le_bytes());
    signer.extend(0x7fff_ffffu32.to_le_bytes());
    signer.extend(prefixed_sequence(&[vec![0x22; 16]]));
    signer.extend(prefixed(&[0x33; 16]));
    signer
}

/// A scheme block value that holds the given signers.
pub fn scheme_value(signers: &[Vec<u8>]) -> Vec<u8> {
    prefixed_sequence(signers)
}

pub fn v2_block(cert: &[u8]) -> (u32, Vec<u8>) {
    (V2_BLOCK_ID, scheme_value(&[v2_signer(&[cert])]))
}

pub fn v3_block(cert: &[u8]) -> (u32, Vec<u8>) {
    (V3_BLOCK_ID, scheme_value(&[v3_signer(&[cert])]))
}

pub fn v31_block(cert: &[u8]) -> (u32, Vec<u8>) {
    (V31_BLOCK_ID, scheme_value(&[v3_signer(&[cert])]))
}

/// The ID-value pair area of a signing block.
pub fn pair_area(pairs: &[(u32, Vec<u8>)]) -> Vec<u8> {
    let mut area = Vec::new();
    for (id, value) in pairs {
        let len = value.len().checked_add(4).expect("pair length");
        area.extend(len_u64(len));
        area.extend(id.to_le_bytes());
        area.extend_from_slice(value);
    }
    area
}

/// A full APK Signing Block from a pair area.
pub fn signing_block_from_area(area: &[u8]) -> Vec<u8> {
    let size = area.len().checked_add(24).expect("block size");
    let mut block = len_u64(size).to_vec();
    block.extend_from_slice(area);
    block.extend(len_u64(size));
    block.extend_from_slice(&SIGNING_BLOCK_MAGIC);
    block
}

const ENTRY_NAME: &[u8] = b"AndroidManifest.xml";
const ENTRY_DATA: &[u8] = b"synthetic manifest";

fn local_file_entry() -> Vec<u8> {
    let mut out = vec![0x50, 0x4b, 0x03, 0x04];
    out.extend(20u16.to_le_bytes()); // version needed
    out.extend([0u8; 2]); // flags
    out.extend([0u8; 2]); // method: stored
    out.extend([0u8; 4]); // time and date
    out.extend([0u8; 4]); // crc-32 (not checked by the reader)
    out.extend(len_u32(ENTRY_DATA.len()));
    out.extend(len_u32(ENTRY_DATA.len()));
    out.extend(u16::try_from(ENTRY_NAME.len()).expect("name").to_le_bytes());
    out.extend([0u8; 2]); // extra length
    out.extend_from_slice(ENTRY_NAME);
    out.extend_from_slice(ENTRY_DATA);
    out
}

fn central_directory() -> Vec<u8> {
    let mut out = vec![0x50, 0x4b, 0x01, 0x02];
    out.extend(20u16.to_le_bytes()); // version made by
    out.extend(20u16.to_le_bytes()); // version needed
    out.extend([0u8; 2]); // flags
    out.extend([0u8; 2]); // method
    out.extend([0u8; 4]); // time and date
    out.extend([0u8; 4]); // crc-32
    out.extend(len_u32(ENTRY_DATA.len()));
    out.extend(len_u32(ENTRY_DATA.len()));
    out.extend(u16::try_from(ENTRY_NAME.len()).expect("name").to_le_bytes());
    out.extend([0u8; 2]); // extra length
    out.extend([0u8; 2]); // comment length
    out.extend([0u8; 2]); // disk number
    out.extend([0u8; 2]); // internal attributes
    out.extend([0u8; 4]); // external attributes
    out.extend([0u8; 4]); // local header offset 0
    out.extend_from_slice(ENTRY_NAME);
    out
}

/// A ZIP file: one entry, then `block` (may be empty), then the central directory and the End
/// of Central Directory record with `comment`.
pub fn zip_with_block(block: &[u8], comment: &[u8]) -> Vec<u8> {
    let mut apk = local_file_entry();
    apk.extend_from_slice(block);
    let cd_offset = apk.len();
    let cd = central_directory();
    apk.extend_from_slice(&cd);
    apk.extend([0x50, 0x4b, 0x05, 0x06]);
    apk.extend([0u8; 2]); // this disk
    apk.extend([0u8; 2]); // central directory disk
    apk.extend(1u16.to_le_bytes());
    apk.extend(1u16.to_le_bytes());
    apk.extend(len_u32(cd.len()));
    apk.extend(len_u32(cd_offset));
    apk.extend(u16::try_from(comment.len()).expect("comment").to_le_bytes());
    apk.extend_from_slice(comment);
    apk
}

/// A file of `body` bytes followed by an End of Central Directory record that declares the
/// given central directory size and offset, with no ZIP comment.
pub fn raw_eocd_file(body: &[u8], cd_size: u32, cd_offset: u32) -> Vec<u8> {
    let mut file = body.to_vec();
    file.extend([0x50, 0x4b, 0x05, 0x06]);
    file.extend([0u8; 4]); // disk numbers
    file.extend(0u16.to_le_bytes());
    file.extend(0u16.to_le_bytes());
    file.extend(cd_size.to_le_bytes());
    file.extend(cd_offset.to_le_bytes());
    file.extend(0u16.to_le_bytes());
    file
}

/// A synthetic APK signed with the given scheme blocks.
pub fn apk_with_blocks(pairs: &[(u32, Vec<u8>)]) -> Vec<u8> {
    zip_with_block(&signing_block_from_area(&pair_area(pairs)), b"")
}

/// A synthetic APK signed by one key with schemes v2 and v3, as `apksigner` does by default.
pub fn apk_signed_by(cert: &[u8]) -> Vec<u8> {
    apk_with_blocks(&[v2_block(cert), v3_block(cert)])
}

/// A new, empty directory under the Cargo test temp dir.
pub fn fresh_dir(name: &str) -> PathBuf {
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or(0);
    let dir = PathBuf::from(env!("CARGO_TARGET_TMPDIR"))
        .join("nj-peerauth")
        .join(format!("{name}-{}-{nanos}", std::process::id()));
    std::fs::create_dir_all(&dir).expect("create test dir");
    dir
}

/// A fixture system: `packages.list` and a `data/app` tree with one APK per entry of `apks`.
pub struct Fixture {
    pub root: PathBuf,
    pub packages_list: PathBuf,
    pub data_app: PathBuf,
}

impl Fixture {
    pub fn new(name: &str, packages_list: &str) -> Self {
        let root = fresh_dir(name);
        let packages_list_path = root.join("packages.list");
        std::fs::write(&packages_list_path, packages_list).expect("write packages.list");
        let data_app = root.join("data").join("app");
        std::fs::create_dir_all(&data_app).expect("create data/app");
        Self {
            root,
            packages_list: packages_list_path,
            data_app,
        }
    }

    /// Installs `apk` as `data/app/~~<tag>/<package>-<tag>/base.apk`.
    pub fn install(&self, package: &str, tag: &str, apk: &[u8]) -> PathBuf {
        let dir = self
            .data_app
            .join(format!("~~{tag}=="))
            .join(format!("{package}-{tag}=="));
        std::fs::create_dir_all(&dir).expect("create install dir");
        let path = dir.join("base.apk");
        std::fs::write(&path, apk).expect("write base.apk");
        path
    }

    #[cfg(any(target_os = "linux", target_os = "android"))]
    pub fn config(&self, app_uid: u32, pin: CertPin) -> nj_peerauth::AuthConfig {
        nj_peerauth::AuthConfig {
            app_uid,
            live_uid: nj_peerauth::SharedUid::new(app_uid),
            app_package: TEST_PACKAGE.to_owned(),
            pin,
            packages_list: self.packages_list.clone(),
            data_app_dir: self.data_app.clone(),
        }
    }
}

/// One `packages.list` line in the Android format.
pub fn packages_line(package: &str, uid: u32) -> String {
    format!("{package} {uid} 0 /data/user/0/{package} default:targetSdkVersion=34 3003 0 1\n")
}
