//! Why the bridge refuses a profile or cannot store it.

use std::io;

/// Why a `Configure` message was refused, or why the profile cache could not be read or written.
///
/// Every refusal leaves the previous profile active. No variant carries profile content, so a
/// message is safe to log.
#[derive(Debug, thiserror::Error)]
pub enum ProfileError {
    /// The message carried no profile bytes.
    #[error("the profile is empty")]
    EmptyProfile,

    /// The profile is larger than the bridge accepts.
    #[error("the profile is {len} bytes, the limit is {limit} bytes")]
    ProfileTooLarge {
        /// The size of the profile.
        len: usize,
        /// The largest size the bridge accepts.
        limit: usize,
    },

    /// The message carried no signature.
    #[error("the profile is not signed")]
    Unsigned,

    /// The signature does not have the Ed25519 size.
    #[error("the signature is {len} bytes, an Ed25519 signature is 64 bytes")]
    SignatureLength {
        /// The size of the signature.
        len: usize,
    },

    /// The signature is not a valid signature of the profile with the data signing key.
    #[error("the profile signature is not valid")]
    BadSignature,

    /// The public key is not a valid Ed25519 point.
    #[error("the data signing public key is not valid")]
    BadPublicKey,

    /// The app UID is not in the Android app UID range.
    #[error("app UID {uid} is not an app UID")]
    BadAppUid {
        /// The UID from the message.
        uid: u32,
    },

    /// The certificate pin is not a SHA-256 digest.
    #[error("the certificate pin is {len} bytes, a SHA-256 digest is 32 bytes")]
    CertPinLength {
        /// The size of the pin.
        len: usize,
    },

    /// The certificate pin is all zero bytes, which is the "unset" value of the field.
    #[error("the certificate pin is not set")]
    CertPinUnset,

    /// A message database digest in the message has a bad shape.
    #[error("bad message database digest: {detail}")]
    BadQdbDigest {
        /// What is wrong, without the digest bytes.
        detail: &'static str,
    },

    /// A message database digest in the message is not one that the signed profile lists. The
    /// unsigned fields of the message cannot choose a database that the profile does not name.
    #[error("message database digest {index} is not in the signed profile")]
    QdbNotInProfile {
        /// The position of the digest: 0 is `qdb_sha256`, 1 and up are the `qdbs` entries.
        index: usize,
    },

    /// A file or directory operation failed.
    #[error("{op}: {source}")]
    Io {
        /// What the bridge tried to do.
        op: &'static str,
        /// The cause.
        #[source]
        source: io::Error,
    },

    /// The stored profile cache is damaged or does not belong together.
    #[error("the stored profile is not usable: {detail}")]
    BadStore {
        /// What is wrong, without file content.
        detail: &'static str,
    },
}

impl ProfileError {
    /// Wraps an I/O error with the operation that failed.
    pub fn io(op: &'static str, source: io::Error) -> Self {
        Self::Io { op, source }
    }

    /// True when the refusal comes from the message itself, not from the bridge storage.
    pub fn is_message_error(&self) -> bool {
        !matches!(
            self,
            Self::Io { .. } | Self::BadStore { .. } | Self::BadPublicKey
        )
    }
}
