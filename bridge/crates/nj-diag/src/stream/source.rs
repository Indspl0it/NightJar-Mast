//! Where one log frame comes from, for the flood counters.
//!
//! The input is one HDLC-unescaped DIAG frame without its CRC. Only fixed header bytes are
//! read, with checked access, so any input is safe:
//!
//! | Command | Offset | Source |
//! |---|---|---|
//! | `0x79` extended message | 14, u16 LE | message SSID |
//! | `0x9D` variant `0xE5` F3 text | 2, u16 LE, shifted right by 6 | Mtrace client id |
//! | `0x10` log packet | 6, u16 LE | log code |
//! | `0x98` multi-SIM wrapper of a log packet | 14, u16 LE (tool form: 10) | log code |
//! | `0x9E` encrypted log | 22, u16 LE | log code of the encrypted packet |
//! | `0x99` compact F3 | 12, u32 LE hash and 16, 2 selector bytes | SSID from the message database |
//!
//! The client id of an Mtrace frame is the `u16` at bytes 2 and 3, shifted right by 6 bits.
//! Byte 3 alone is the client id divided by 4, so it names clients 80 to 83 as one value. The
//! client id is the same number as the client in the Mtrace client table (`4B 44 01 90`).
//!
//! A compact `0x99` F3 frame carries its SSID only in the message database. The caller can give
//! a [`CompactResolver`] that looks it up. Without one, or when the hash is not in the
//! database, the frame has the source [`SourceKind::CompactF3`] with id `0`.
//!
//! A `0x98` wrapper of something other than a log packet, and every frame type not listed, have
//! no source.

/// DIAG command code of a log packet.
pub const CMD_LOG: u8 = 0x10;
/// DIAG command code of an extended message.
pub const CMD_EXT_MSG: u8 = 0x79;
/// DIAG command code of a multi-SIM wrapper.
pub const CMD_MULTI_SIM: u8 = 0x98;
/// DIAG command code of a compact F3 message.
pub const CMD_COMPACT: u8 = 0x99;
/// DIAG command code of an Mtrace frame.
pub const CMD_MTRACE: u8 = 0x9D;
/// DIAG command code of an encrypted log frame.
pub const CMD_ENCRYPTED: u8 = 0x9E;
/// `0x9D` variant byte of an F3 text message.
pub const MTRACE_TEXT: u8 = 0xE5;

/// The shift that turns the `u16` at bytes 2 and 3 of a `0x9D` frame into the client id.
const MTRACE_CLIENT_SHIFT: u32 = 6;

/// The kind of a frame source.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, PartialOrd, Ord)]
pub enum SourceKind {
    /// A message SSID.
    Ssid,
    /// The client id of an Mtrace F3 frame.
    MtraceClient,
    /// A log code of a plaintext log packet.
    LogCode,
    /// The log code of an encrypted log frame (`0x9E`).
    EncryptedLogCode,
    /// A compact F3 frame whose SSID is not known.
    CompactF3,
}

impl SourceKind {
    /// A short name for the bridge log.
    pub const fn name(self) -> &'static str {
        match self {
            Self::Ssid => "ssid",
            Self::MtraceClient => "mtrace_client",
            Self::LogCode => "log_code",
            Self::EncryptedLogCode => "encrypted_log_code",
            Self::CompactF3 => "compact_f3",
        }
    }

    /// The kind number in bits 16 and up of [`Source::wire_id`].
    const fn wire_kind(self) -> u32 {
        match self {
            Self::Ssid => 0,
            Self::LogCode => 1,
            Self::MtraceClient => 2,
            Self::EncryptedLogCode => 3,
            Self::CompactF3 => 4,
        }
    }
}

/// The source of one log frame.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, PartialOrd, Ord)]
pub struct Source {
    /// The kind of the value.
    pub kind: SourceKind,
    /// The SSID, client id or log code.
    pub id: u16,
}

impl Source {
    /// The number that Health reports for this source: the id in the low 16 bits and the kind
    /// above it. An SSID has kind 0, so its wire id is the SSID itself. A log code is
    /// `0x1_0000 | code`, an Mtrace client `0x2_0000 | client`, an encrypted log code
    /// `0x3_0000 | code`, and an unresolved compact F3 frame is `0x4_0000`.
    pub fn wire_id(self) -> u32 {
        self.kind.wire_kind().wrapping_shl(16) | u32::from(self.id)
    }

    /// The source with the given [`Source::wire_id`], or `None` for a number that no source has.
    pub fn from_wire_id(wire_id: u32) -> Option<Self> {
        let kind = match wire_id.wrapping_shr(16) {
            0 => SourceKind::Ssid,
            1 => SourceKind::LogCode,
            2 => SourceKind::MtraceClient,
            3 => SourceKind::EncryptedLogCode,
            4 => SourceKind::CompactF3,
            _ => return None,
        };
        let id = u16::try_from(wire_id & 0xFFFF).ok()?;
        Some(Self { kind, id })
    }
}

/// Finds the SSID of a compact `0x99` F3 frame in a message database.
pub trait CompactResolver {
    /// The SSID of the message with `hash` in the database that `selector` (the two selector
    /// bytes of the frame) picks, or `None` when it is not known.
    fn ssid_of(&self, hash: u32, selector: [u8; 2]) -> Option<u16>;
}

fn u16_at(frame: &[u8], offset: usize) -> Option<u16> {
    let end = offset.checked_add(2)?;
    let bytes = frame.get(offset..end)?;
    let pair: [u8; 2] = bytes.try_into().ok()?;
    Some(u16::from_le_bytes(pair))
}

fn u32_at(frame: &[u8], offset: usize) -> Option<u32> {
    let end = offset.checked_add(4)?;
    let bytes = frame.get(offset..end)?;
    let quad: [u8; 4] = bytes.try_into().ok()?;
    Some(u32::from_le_bytes(quad))
}

/// The source of `frame`, or `None` when the frame type has none or the frame is too short.
/// A compact `0x99` frame gets [`SourceKind::CompactF3`]; use [`source_of_with`] to resolve it.
pub fn source_of(frame: &[u8]) -> Option<Source> {
    source_of_with(frame, None)
}

/// Like [`source_of`], and a compact `0x99` frame gets its SSID from `resolver`.
pub fn source_of_with(frame: &[u8], resolver: Option<&dyn CompactResolver>) -> Option<Source> {
    match *frame.first()? {
        CMD_EXT_MSG => u16_at(frame, 14).map(|id| Source {
            kind: SourceKind::Ssid,
            id,
        }),
        CMD_MTRACE if frame.get(1) == Some(&MTRACE_TEXT) => u16_at(frame, 2).map(|word| Source {
            kind: SourceKind::MtraceClient,
            id: word.wrapping_shr(MTRACE_CLIENT_SHIFT),
        }),
        CMD_LOG => u16_at(frame, 6).map(|id| Source {
            kind: SourceKind::LogCode,
            id,
        }),
        CMD_MULTI_SIM => wrapped_log_code(frame).map(|id| Source {
            kind: SourceKind::LogCode,
            id,
        }),
        CMD_ENCRYPTED => u16_at(frame, 22).map(|id| Source {
            kind: SourceKind::EncryptedLogCode,
            id,
        }),
        CMD_COMPACT => compact_source(frame, resolver),
        _ => None,
    }
}

/// The log code of a `0x98` wrapper. The wrapper has two forms (see the log packet decoder):
/// the real form has the subscription ID at bytes 4 to 7 and the inner packet at byte 8, the
/// form that the reference tools read has the inner packet at byte 4 with a nonzero length at
/// bytes 6 and 7.
fn wrapped_log_code(frame: &[u8]) -> Option<u16> {
    let tool_form =
        frame.get(4) == Some(&CMD_LOG) && u16_at(frame, 6).is_some_and(|length| length != 0);
    if tool_form {
        // The log code is at byte 6 of the inner packet.
        return u16_at(frame, 10);
    }
    if frame.get(8) == Some(&CMD_LOG) {
        return u16_at(frame, 14);
    }
    None
}

fn compact_source(frame: &[u8], resolver: Option<&dyn CompactResolver>) -> Option<Source> {
    // The header is 18 bytes with the selector; a shorter frame has no hash to look up.
    let hash = u32_at(frame, 12)?;
    let selector = [*frame.get(16)?, *frame.get(17)?];
    Some(match resolver.and_then(|r| r.ssid_of(hash, selector)) {
        Some(id) => Source {
            kind: SourceKind::Ssid,
            id,
        },
        None => Source {
            kind: SourceKind::CompactF3,
            id: 0,
        },
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn extended_message_gives_its_ssid() {
        let mut frame = vec![0u8; 20];
        frame[0] = CMD_EXT_MSG;
        frame[14] = 0xBF; // SSID 3007 = 0x0BBF
        frame[15] = 0x0B;
        assert_eq!(
            source_of(&frame),
            Some(Source {
                kind: SourceKind::Ssid,
                id: 3007
            })
        );
        assert_eq!(source_of(&frame[..15]), None);
    }

    /// A `0x9D` text frame header whose bytes 2 and 3 hold `client << 6`, as the lab phone sends.
    fn mtrace(client: u16) -> [u8; 16] {
        let word = client.wrapping_shl(6).to_le_bytes();
        let mut frame = [0u8; 16];
        frame[0] = CMD_MTRACE;
        frame[1] = MTRACE_TEXT;
        frame[2] = word[0];
        frame[3] = word[1];
        frame[4] = 0x13;
        frame
    }

    #[test]
    fn mtrace_text_gives_the_client_id_from_both_bytes() {
        // Client 83 (NR5G ML1) is 0x14C0: byte 3 is 0x14 (20), not 83.
        let frame = mtrace(83);
        assert_eq!(frame[3], 20);
        assert_eq!(
            source_of(&frame),
            Some(Source {
                kind: SourceKind::MtraceClient,
                id: 83
            })
        );
        // Clients 80 to 83 share byte 3 and stay apart.
        let ids: Vec<Option<u16>> = (80..=83)
            .map(|c| source_of(&mtrace(c)).map(|s| s.id))
            .collect();
        assert_eq!(ids, [Some(80), Some(81), Some(82), Some(83)]);
        // The four clients that the rules read.
        for client in [13_u16, 47, 76, 87] {
            assert_eq!(source_of(&mtrace(client)).map(|s| s.id), Some(client));
        }
    }

    #[test]
    fn other_mtrace_variants_and_short_frames_give_none() {
        assert_eq!(source_of(&[CMD_MTRACE, 0x0D, 0, 0x2A]), None);
        assert_eq!(source_of(&[CMD_MTRACE, 0xE9, 0, 0x2A]), None);
        assert_eq!(source_of(&[CMD_MTRACE, MTRACE_TEXT, 0]), None);
        assert_eq!(source_of(&[CMD_MTRACE]), None);
    }

    #[test]
    fn log_packet_gives_its_log_code() {
        // 0x10, more, outer length, inner length, code 0xB0C0.
        let frame = [
            CMD_LOG, 0x00, 0x10, 0x00, 0x10, 0x00, 0xC0, 0xB0, 0, 0, 0, 0,
        ];
        assert_eq!(
            source_of(&frame),
            Some(Source {
                kind: SourceKind::LogCode,
                id: 0xB0C0
            })
        );
        assert_eq!(source_of(&frame[..7]), None);
    }

    #[test]
    fn multi_sim_wrapper_gives_the_log_code_of_its_inner_packet() {
        // Real form: 98 01 00 00, subscription ID 1, then a log packet with code 0xB821.
        let frame = [
            CMD_MULTI_SIM,
            0x01,
            0,
            0,
            1,
            0,
            0,
            0,
            CMD_LOG,
            0x00,
            0x10,
            0x00,
            0x10,
            0x00,
            0x21,
            0xB8,
            0,
            0,
        ];
        assert_eq!(
            source_of(&frame),
            Some(Source {
                kind: SourceKind::LogCode,
                id: 0xB821
            })
        );
        // Subscription ID 16 has 0x10 at byte 4 but zeros at bytes 6 and 7: still the real form.
        let mut sub16 = frame;
        sub16[4] = 0x10;
        assert_eq!(source_of(&sub16).map(|s| s.id), Some(0xB821));
        // The tools' form: the inner packet starts at byte 4.
        let tool = [
            CMD_MULTI_SIM,
            0x01,
            0,
            0,
            CMD_LOG,
            0x00,
            0x10,
            0x00,
            0x10,
            0x00,
            0xEC,
            0xB0,
        ];
        assert_eq!(source_of(&tool).map(|s| s.id), Some(0xB0EC));
    }

    #[test]
    fn multi_sim_wrapper_of_something_else_or_cut_short_gives_none() {
        let other = [
            CMD_MULTI_SIM,
            0x01,
            0,
            0,
            1,
            0,
            0,
            0,
            0x79,
            0,
            0,
            0,
            0,
            0,
            0,
            0,
        ];
        assert_eq!(source_of(&other), None);
        assert_eq!(
            source_of(&[CMD_MULTI_SIM, 0x01, 0, 0, 1, 0, 0, 0, CMD_LOG, 0, 0]),
            None
        );
        assert_eq!(source_of(&[CMD_MULTI_SIM]), None);
    }

    #[test]
    fn encrypted_log_gives_the_log_code_of_the_header() {
        let mut frame = vec![0u8; 32];
        frame[..4].copy_from_slice(&[0x9E, 0x01, 0xC7, 0x00]);
        frame[22] = 0xC1;
        frame[23] = 0xB8; // 0xB8C1: an NR5G ML1 encrypted log
        assert_eq!(
            source_of(&frame),
            Some(Source {
                kind: SourceKind::EncryptedLogCode,
                id: 0xB8C1
            })
        );
        assert_eq!(source_of(&frame[..23]), None);
    }

    struct Table;

    impl CompactResolver for Table {
        fn ssid_of(&self, hash: u32, selector: [u8; 2]) -> Option<u16> {
            (hash == 0xAABB_CCDD && selector == [0x01, 0x02]).then_some(4001)
        }
    }

    fn compact(hash: u32, selector: [u8; 2]) -> Vec<u8> {
        let mut frame = vec![0u8; 18];
        frame[0] = CMD_COMPACT;
        frame[2] = 0x10;
        frame[12..16].copy_from_slice(&hash.to_le_bytes());
        frame[16..18].copy_from_slice(&selector);
        frame
    }

    #[test]
    fn compact_f3_gets_its_ssid_from_the_resolver() {
        let frame = compact(0xAABB_CCDD, [0x01, 0x02]);
        assert_eq!(
            source_of_with(&frame, Some(&Table)),
            Some(Source {
                kind: SourceKind::Ssid,
                id: 4001
            })
        );
    }

    #[test]
    fn compact_f3_without_a_known_ssid_has_the_unresolved_source() {
        let frame = compact(0x1111_2222, [0x01, 0x02]);
        let unresolved = Some(Source {
            kind: SourceKind::CompactF3,
            id: 0,
        });
        assert_eq!(source_of_with(&frame, Some(&Table)), unresolved);
        assert_eq!(source_of(&frame), unresolved);
        // A frame that is too short for the hash and selector has no source.
        assert_eq!(source_of(&frame[..17]), None);
    }

    #[test]
    fn other_frames_and_empty_input_have_no_source() {
        assert_eq!(source_of(&[]), None);
        assert_eq!(source_of(&[0x00]), None);
        assert_eq!(source_of(&[0x92, 0, 0, 0, 0, 0, 0, 0]), None);
        assert_eq!(source_of(&[0x80, 0x12, 0x16, 0x08]), None);
    }

    #[test]
    fn names_are_stable() {
        assert_eq!(SourceKind::Ssid.name(), "ssid");
        assert_eq!(SourceKind::MtraceClient.name(), "mtrace_client");
        assert_eq!(SourceKind::LogCode.name(), "log_code");
        assert_eq!(SourceKind::EncryptedLogCode.name(), "encrypted_log_code");
        assert_eq!(SourceKind::CompactF3.name(), "compact_f3");
    }

    #[test]
    fn wire_ids_keep_the_kinds_apart() {
        let id = |kind, id| Source { kind, id }.wire_id();
        assert_eq!(id(SourceKind::Ssid, 21), 21);
        assert_eq!(id(SourceKind::LogCode, 0x1D15), 0x1_1D15);
        assert_eq!(id(SourceKind::MtraceClient, 83), 0x2_0053);
        assert_eq!(id(SourceKind::EncryptedLogCode, 0xB8C1), 0x3_B8C1);
        assert_eq!(id(SourceKind::CompactF3, 0), 0x4_0000);
        assert_ne!(id(SourceKind::Ssid, 13), id(SourceKind::MtraceClient, 13));
    }
}
