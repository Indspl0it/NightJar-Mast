//! Wiring of the plaintext log-packet decoder.
//!
//! [`register`] adds the `logpkt` decoder for the DIAG log transports. Each
//! decode thread gets its own decoder, with its own counts.

use nj_core::{BridgeError, Decoder};
use nj_logpkt::LogPacketDecoder;

use super::{DecoderEntry, Registry};

/// The transports whose frames carry plaintext log packets: the live DIAG
/// stream and the `diag_mdlog` fallback.
const LOGPKT_TRANSPORTS: &[&str] = &["diag", "mdlog"];

/// Registers the `logpkt` decoder.
pub(crate) fn register(registry: &mut Registry) {
    registry.add_decoder(DecoderEntry {
        name: "logpkt",
        transports: LOGPKT_TRANSPORTS,
        factory: make_decoder,
    });
}

/// Makes one decoder.
fn make_decoder() -> Result<Box<dyn Decoder>, BridgeError> {
    Ok(Box::new(LogPacketDecoder::new()))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn registers_the_logpkt_decoder_for_the_diag_transports() {
        let mut registry = Registry::default();
        register(&mut registry);
        assert!(registry.errors().is_empty(), "{:?}", registry.errors());
        let names: Vec<(&str, &[&str])> = registry
            .decoders()
            .iter()
            .map(|entry| (entry.name, entry.transports))
            .collect();
        assert_eq!(names, vec![("logpkt", LOGPKT_TRANSPORTS)]);
    }

    #[test]
    fn made_decoders_decode_a_plain_log_packet() -> Result<(), BridgeError> {
        let mut decoder = make_decoder()?;
        assert_eq!(decoder.name(), "logpkt");
        // 0x10 frame, log code 0x7001, timestamp 3, payload 0xAB.
        let bytes = [
            0x10, 0x00, 0x0D, 0x00, 0x0D, 0x00, 0x01, 0x70, 3, 0, 0, 0, 0, 0, 0, 0, 0xAB,
        ];
        let frame = nj_core::Frame::from_bytes(&bytes, 5)?;
        let mut out = Vec::new();
        assert_eq!(decoder.decode(&frame, &mut out)?, 1);
        let codes: Vec<(u16, Vec<u8>)> = out
            .iter()
            .filter_map(|record| match record {
                nj_core::Record::LogPacket(record) => {
                    Some((record.log_code, record.payload.clone()))
                }
                _ => None,
            })
            .collect();
        assert_eq!(codes, vec![(0x7001, vec![0xAB])]);
        Ok(())
    }
}
