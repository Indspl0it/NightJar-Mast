//! Wiring of the OTA signalling normalizer.
//!
//! [`register`] adds the `ota` normalizer. It reads the plaintext log packet records that the
//! `logpkt` decoder gives for the OTA log codes (LTE RRC, LTE NAS, GSM RR, UMTS NAS, and the
//! NR codes once the log-packet decoder knows their layout), decodes the RRC or NAS message,
//! and gives the signalling events for the app. It ignores every other record. Each decode
//! thread gets its own normalizer, so the per-SIM RRC security state lives on the thread that
//! sees that SIM.

use nj_core::{BridgeError, Normalize};
use nj_ota::OtaNormalizer;
use nj_proto::v1::NormalizedEvent;

use super::Registry;

/// The normalizer name.
const NORMALIZER_NAME: &str = "ota";

/// Registers the `ota` normalizer.
pub(crate) fn register(registry: &mut Registry) {
    registry.add_normalizer(NORMALIZER_NAME, make_normalizer);
}

fn make_normalizer() -> Result<Box<dyn Normalize<NormalizedEvent>>, BridgeError> {
    Ok(Box::new(OtaNormalizer::new()))
}

#[cfg(test)]
mod tests {
    use super::*;
    use nj_core::{ClockFit, LogPacketRecord, NormalizeContext, Record, RecordTime};
    use nj_proto::v1::normalized_event::Body;

    #[test]
    fn the_ota_normalizer_is_accepted() {
        let mut registry = Registry::default();
        register(&mut registry);
        assert!(registry.errors().is_empty(), "{:?}", registry.errors());
        let names: Vec<&str> = registry.normalizers().iter().map(|n| n.name).collect();
        assert_eq!(names, vec![NORMALIZER_NAME]);
    }

    #[test]
    fn a_made_normalizer_turns_a_nas_reject_into_an_event() -> Result<(), BridgeError> {
        let mut normalizer = make_normalizer()?;
        let mut record = LogPacketRecord::new(RecordTime::received(5));
        record.log_code = nj_ota::decode::LTE_NAS_IN;
        record.version = Some(1);
        // EMM attach reject, cause 7.
        record.payload = vec![0x07, 0x44, 0x07];
        let clock = ClockFit::new(1.0)?;
        let ctx = NormalizeContext::new(&clock);
        let mut out = Vec::new();
        assert_eq!(normalizer.normalize(&Record::LogPacket(record), &ctx, &mut out)?, 1);
        let reject = out.first().and_then(|event| match &event.body {
            Some(Body::RejectReceived(body)) => Some(body.cause),
            _ => None,
        });
        assert_eq!(reject, Some(7));
        Ok(())
    }
}
