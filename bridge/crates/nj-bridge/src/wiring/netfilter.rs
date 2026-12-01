//! Wiring of the NFLOG reader.
//!
//! [`register`] adds three entries:
//!
//! * the `nflog` transport: a `NETLINK_NETFILTER` socket bound to the two NightJar log groups,
//!   with a copy range that keeps only the packet headers. One frame is one netlink datagram;
//! * the `nflog` decoder for that transport: one `EgressEvent` record per logged packet of the
//!   NightJar log groups. Payload bytes are never kept;
//! * the `nflog` normalizer: record to `EgressObserved` event for the app.
//!
//! The socket is a local kernel channel (`AF_NETLINK`), opened in the socket crate. It is not
//! a network socket. Without the boot module no NightJar rule logs to the groups, so the
//! transport gets no packets. The firewall commands that change the NightJar chains run only
//! through the guarded writer and are not wired here.

use std::time::Duration;

use nj_core::{BridgeError, Decoder, Normalize, Transport};
use nj_netfilter::nflog::source::{NetlinkSource, Received};
use nj_netfilter::nflog::{
    DECODER_NAME, NflogDecoder, NflogGroups, NflogNormalizer, TRANSPORT_NAME,
};
use nj_proto::v1::NormalizedEvent;

use super::wiring_profile::PROFILE;
use super::{DecoderEntry, Registry, TransportEntry};

/// The transports whose frames the `nflog` decoder gets.
const NFLOG_TRANSPORTS: &[&str] = &[TRANSPORT_NAME];

/// The NFLOG groups of the active device profile, or the generic groups when it names none.
fn profile_groups() -> NflogGroups {
    groups_of(&PROFILE.active().profile)
}

fn groups_of(profile: &nj_profile::Profile) -> NflogGroups {
    let groups = profile.nflog_groups_or_generic();
    NflogGroups {
        observe: groups.observe,
        reject: groups.reject,
    }
}

/// Registers the NFLOG transport, its decoder and its normalizer.
pub(crate) fn register(registry: &mut Registry) {
    registry.add_transport(TransportEntry {
        name: TRANSPORT_NAME,
        factory: open_nflog,
        codec: None,
        // The records carry no modem timestamp. The value only has to be valid.
        nominal_ns_per_tick: 1.0,
    });
    registry.add_decoder(DecoderEntry {
        name: DECODER_NAME,
        transports: NFLOG_TRANSPORTS,
        factory: make_decoder,
    });
    registry.add_normalizer(DECODER_NAME, make_normalizer);
}

/// The kernel socket as the byte source of the NFLOG transport.
#[cfg(any(target_os = "linux", target_os = "android"))]
struct KernelSource(nj_qrtr::netlink::NetfilterSocket);

/// The wake of the socket that the NFLOG transport reads. The shutdown calls it.
#[cfg(any(target_os = "linux", target_os = "android"))]
static NFLOG_WAKE: crate::uevents::WakeSlot = crate::uevents::WakeSlot::new();

#[cfg(any(target_os = "linux", target_os = "android"))]
impl NetlinkSource for KernelSource {
    fn send(&mut self, bytes: &[u8]) -> Result<(), BridgeError> {
        self.0.send(bytes)
    }

    fn recv(&mut self, buf: &mut [u8], timeout: Duration) -> Result<Received, BridgeError> {
        let got = self.0.recv(buf, timeout)?;
        Ok(Received {
            len: got.len,
            truncated: got.truncated,
            overrun: got.overrun,
            received_ns: got.received_ns,
        })
    }

    fn recv_until(
        &mut self,
        buf: &mut [u8],
        timeout: Option<Duration>,
    ) -> Result<Received, BridgeError> {
        let got = self.0.recv_until(buf, timeout)?;
        Ok(Received {
            len: got.len,
            truncated: got.truncated,
            overrun: got.overrun,
            received_ns: got.received_ns,
        })
    }

    fn waker(&self) -> Option<nj_core::WakeFn> {
        self.0.waker()
    }
}

#[cfg(any(target_os = "linux", target_os = "android"))]
fn open_nflog() -> Result<Box<dyn Transport>, BridgeError> {
    NFLOG_WAKE.arm();
    let factory = Box::new(|| -> Result<KernelSource, BridgeError> {
        let source = nj_qrtr::netlink::NetfilterSocket::open().map(KernelSource)?;
        // A new socket replaces the old one, so the shutdown wakes the one that is open now.
        NFLOG_WAKE.set(source.waker());
        Ok(source)
    });
    Ok(Box::new(nj_netfilter::nflog::NflogTransport::with_groups(
        factory,
        profile_groups(),
    )))
}

/// A byte source on a host without netlink: it never opens.
#[cfg(not(any(target_os = "linux", target_os = "android")))]
struct NoSource;

#[cfg(not(any(target_os = "linux", target_os = "android")))]
impl NetlinkSource for NoSource {
    fn send(&mut self, _bytes: &[u8]) -> Result<(), BridgeError> {
        Err(BridgeError::Unsupported {
            what: "netlink on this host",
        })
    }

    fn recv(&mut self, _buf: &mut [u8], _timeout: Duration) -> Result<Received, BridgeError> {
        Err(BridgeError::Unsupported {
            what: "netlink on this host",
        })
    }
}

#[cfg(not(any(target_os = "linux", target_os = "android")))]
fn open_nflog() -> Result<Box<dyn Transport>, BridgeError> {
    let factory = Box::new(|| -> Result<NoSource, BridgeError> {
        Err(BridgeError::Unsupported {
            what: "netlink on this host",
        })
    });
    Ok(Box::new(nj_netfilter::nflog::NflogTransport::with_groups(
        factory,
        profile_groups(),
    )))
}

fn make_decoder() -> Result<Box<dyn Decoder>, BridgeError> {
    Ok(Box::new(NflogDecoder::with_groups(profile_groups())))
}

fn make_normalizer() -> Result<Box<dyn Normalize<NormalizedEvent>>, BridgeError> {
    Ok(Box::new(NflogNormalizer::new()))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_nflog_entries_are_accepted() {
        let mut registry = Registry::default();
        register(&mut registry);
        assert!(registry.errors().is_empty(), "{:?}", registry.errors());
        assert_eq!(registry.transports().len(), 1);
        assert_eq!(registry.decoders().len(), 1);
        assert_eq!(registry.normalizers().len(), 1);
        assert!(
            registry
                .decoders()
                .iter()
                .all(|d| d.transports == NFLOG_TRANSPORTS)
        );
    }

    #[test]
    fn the_groups_come_from_the_profile_and_fall_back_to_the_generic_ones() {
        let mut profile = nj_profile::Profile::generic();
        assert_eq!(groups_of(&profile), NflogGroups::GENERIC);
        profile.nflog_groups = Some(nj_profile::NflogGroups {
            observe: 51,
            reject: 52,
        });
        assert_eq!(
            groups_of(&profile),
            NflogGroups {
                observe: 51,
                reject: 52
            }
        );
    }

    #[test]
    fn the_factories_make_the_transport_decoder_and_normalizer() -> Result<(), BridgeError> {
        // Making the transport opens nothing: the socket opens in `open`.
        assert_eq!(open_nflog()?.name(), TRANSPORT_NAME);
        assert_eq!(make_decoder()?.name(), DECODER_NAME);
        make_normalizer()?;
        Ok(())
    }
}
