//! The modem's message databases (qdb): loader, hash index and acquisition.
//!
//! QShrink 4 F3 messages carry a 32-bit hash instead of their text. Each
//! modem image ships the text as a message database: a `.qdb` file with a
//! 64-byte header and a zlib stream of a line-based text table. The modem
//! lists its images in the QSR4 GUID list; the reference device has two (the
//! main image and the OEM protection domain).
//!
//! * [`decode_container`] checks the header and inflates the table, with hard
//!   caps on the file and table size.
//! * [`scan_table`], [`rows`] and [`parse_row`] split the table into its three
//!   sections ([`Section`]): `Content` (6 fields, for `0x99` frames),
//!   `MtraceContent` (7 fields with a tag column, for `0x9D` frames) and
//!   `QtraceStrContent` (the string table for `%s` arguments of `0x9D`
//!   frames). The table must be version `00.10.00`.
//! * [`QdbIndex`] holds one sorted `(hash, offset)` array per section plus the
//!   text. It is stored as `qdb/<sha256 hex>.idx` with a CRC32C and read back
//!   on the next start. This crate forbids unsafe code, so the index file is
//!   read into memory, not mapped.
//! * [`QdbSet`] holds every database of the modem keyed by GUID, and finds
//!   the one a `0x99` frame selects with the two bytes at offset 16.
//! * [`acquire`] finds every database the profile expects: the index cache,
//!   then the modem's upload, then the modem partition paths. It checks the
//!   SHA-256 and the GUID of each `.qdb` file before use.
//!
//! The databases are never part of the repository. Tests build small
//! synthetic databases.

mod acquire;
mod container;
mod error;
mod guid_list;
mod index;
mod row;
mod set;

pub use crate::qdb::acquire::{
    AcquirePlan, Acquired, Attempt, AttemptOutcome, ExpectedQdb, MAX_UPLOAD_FILES, QdbSource,
    Qsr4Upload, UploadedQdb, acquire, expected_from_configure, expected_from_digests,
};
pub use crate::qdb::container::{
    MAX_QDB_FILE_BYTES, MAX_QDB_TEXT_BYTES, QDB_HEADER_LEN, QDB_MAGIC, QdbContainer, QdbGuid,
    decode_container,
};
pub use crate::qdb::error::QdbError;
pub use crate::qdb::guid_list::{
    GuidListEntry, MAX_GUID_LIST_BYTES, MAX_GUID_LIST_ENTRIES, parse_guid_list,
};
pub use crate::qdb::index::{
    INDEX_ENTRY_LEN, INDEX_HEADER_LEN, INDEX_MAGIC, IndexEntry, MAX_INDEX_ROWS, QdbIndex, QdbStats,
    sha256, sha256_hex,
};
pub use crate::qdb::row::{
    QdbRow, SUPPORTED_QDB_VERSION, Section, TableSummary, parse_row, rows, scan_table,
};
pub use crate::qdb::set::{MAX_QDB_SET_MEMBERS, QdbSet};
