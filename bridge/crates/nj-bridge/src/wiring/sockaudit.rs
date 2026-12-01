//! Wiring of the modem client socket audit.
//!
//! [`register`] adds three entries:
//!
//! * the `sockaudit` transport: it scans `/proc` at the start and when a notice on the scan hub asks
//!   for it (a package change, a network change, a modem restart, a new profile or subscription
//!   from the app), and gives one frame per process
//!   that holds a modem channel and is not on the known-client list;
//! * the `sockaudit` decoder for that transport: frame to `ModemClientEvent` record;
//! * the `sockaudit` normalizer: record to `ModemClientSeen` event for the app.
//!
//! The known-client list comes from the active device profile at each scan: the `process` of
//! every entry of `transports.known_modem_clients`. A `process` that starts with `/` is a full
//! executable path; with a `uid`, the process must also run with that UID. Any other `process`
//! is an app process name, which matches only an `app_process` executable with a system UID, or
//! a package name: then every app process with the UID of that package in the system package
//! list matches (and that UID must equal the entry `uid` when the entry has one). The `name` of
//! an entry is a label and never matches.
//!
//! Before the bridge has a device profile (origin `NoProfile`), the list is not known, so the
//! scans report nothing: at a fresh start the app sends the profile a moment after the bridge
//! starts, and a scan in that gap would report every daemon of the phone. A configured profile
//! without entries (the generic profile) reports every client. The bridge itself is always
//! allowed. [`nj_sockaudit::AuditStatus::global`] tells the health report which method found
//! the QRTR sockets.

use std::path::Path;
use std::sync::Arc;

use nj_core::{BridgeError, Decoder, Normalize, Transport};
use nj_peerauth::packages::{PACKAGES_LIST_PATH, parse_packages_list, read_packages_list};
use nj_profile::Origin;
use nj_profile::model::ModemClient;
use nj_proto::v1::NormalizedEvent;
use nj_sockaudit::{
    DECODER_NAME, KnownClients, SockAuditConfig, SockAuditDecoder, SockAuditNormalizer,
    SockAuditTransport, TRANSPORT_NAME,
};

use super::wiring_profile::PROFILE;
use super::{DecoderEntry, Registry, TransportEntry};

/// The transports whose frames the `sockaudit` decoder gets.
const SOCKAUDIT_TRANSPORTS: &[&str] = &[TRANSPORT_NAME];

/// Registers the audit transport, its decoder and its normalizer.
pub(crate) fn register(registry: &mut Registry) {
    registry.add_transport(TransportEntry {
        name: TRANSPORT_NAME,
        factory: open_audit,
        codec: None,
        // The records carry no modem timestamp. The value only has to be valid.
        nominal_ns_per_tick: 1.0,
    });
    registry.add_decoder(DecoderEntry {
        name: DECODER_NAME,
        transports: SOCKAUDIT_TRANSPORTS,
        factory: make_decoder,
    });
    registry.add_normalizer(DECODER_NAME, make_normalizer);
}

/// The known-client list of the active profile, or `None` while the bridge has no device
/// profile.
fn known_clients() -> Option<KnownClients> {
    let active = PROFILE.active();
    if active.origin == Origin::NoProfile {
        return None;
    }
    let clients = &active.profile.transports.known_modem_clients;
    Some(known_from(clients, || {
        read_packages_list(Path::new(PACKAGES_LIST_PATH)).ok()
    }))
}

/// The known-client list of `clients`. `packages` reads the system package list; it runs only
/// when an entry is not a path.
fn known_from(clients: &[ModemClient], packages: impl FnOnce() -> Option<String>) -> KnownClients {
    let plain = clients
        .iter()
        .filter(|c| !(c.process.starts_with('/') && c.uid.is_some()))
        .map(|c| c.process.as_str());
    let mut list = KnownClients::new(plain);
    for client in clients {
        if let (true, Some(uid)) = (client.process.starts_with('/'), client.uid) {
            list = list.with_native_uid(&client.process, uid);
        }
    }
    if clients.iter().all(|c| c.process.starts_with('/')) {
        return list;
    }
    let Some(text) = packages() else {
        return list;
    };
    let entries = parse_packages_list(&text);
    for client in clients.iter().filter(|c| !c.process.starts_with('/')) {
        for entry in entries.iter().filter(|e| e.name == client.process) {
            if client.uid.is_none_or(|uid| uid == entry.uid) {
                list = list.with_app_uid(entry.uid);
            }
        }
    }
    list
}

fn open_audit() -> Result<Box<dyn Transport>, BridgeError> {
    let config = SockAuditConfig::device(
        Arc::new(nj_remoteproc::boottime_ns),
        Arc::new(known_clients),
    );
    Ok(Box::new(SockAuditTransport::new(config)))
}

fn make_decoder() -> Result<Box<dyn Decoder>, BridgeError> {
    Ok(Box::new(SockAuditDecoder::new()))
}

fn make_normalizer() -> Result<Box<dyn Normalize<NormalizedEvent>>, BridgeError> {
    Ok(Box::new(SockAuditNormalizer::new()))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_audit_entries_are_accepted() {
        let mut registry = Registry::default();
        register(&mut registry);
        assert!(registry.errors().is_empty(), "{:?}", registry.errors());
        assert_eq!(registry.transports().len(), 1);
        assert_eq!(registry.decoders().len(), 1);
        assert_eq!(registry.normalizers().len(), 1);
    }

    #[test]
    fn the_known_client_list_reads_the_profile_and_is_bounded() {
        // Whatever profile is active, the list stays within its limit and never fails.
        let len = known_clients().map_or(0, |list| list.len());
        assert!(len <= nj_sockaudit::scan::MAX_KNOWN_CLIENTS);
    }

    fn client(process: &str, uid: Option<u32>) -> ModemClient {
        ModemClient {
            name: "client".to_owned(),
            process: process.to_owned(),
            uid,
            verified_on: Vec::new(),
        }
    }

    fn identity(exe: &str, argv0: &str) -> nj_sockaudit::ProcessIdentity {
        nj_sockaudit::ProcessIdentity {
            exe: exe.to_owned(),
            argv0: argv0.to_owned(),
            comm: argv0.to_owned(),
        }
    }

    #[test]
    fn a_pinned_path_needs_its_uid_and_a_package_gets_its_package_uid() {
        let clients = [
            client("/vendor/bin/cnd", Some(1000)),
            client("/vendor/bin/qrtr-ns", None),
            client("com.example.cacert", Some(2918)),
            client("com.example.other", Some(1234)),
        ];
        let list = known_from(&clients, || {
            Some(
                "com.example.cacert 2918 0 /data/user/0/com.example.cacert platform:privapp 3003 0 1 @system
                 com.example.other 2919 0 /data/user/0/com.example.other platform:privapp 3003 0 1 @system
"
                    .to_owned(),
            )
        });
        assert!(list.matches(&identity("/vendor/bin/cnd", "cnd"), 1000));
        assert!(!list.matches(&identity("/vendor/bin/cnd", "cnd"), 1001));
        assert!(list.matches(&identity("/vendor/bin/qrtr-ns", "qrtr-ns"), 0));
        let app = identity("/system/bin/app_process64", ".cacertservice");
        assert!(list.matches(&app, 2918));
        // The package list gives the other package UID 2919, not the pinned 1234: no entry.
        assert!(!list.matches(&app, 2919));
        assert!(!list.matches(&app, 1234));
    }

    #[test]
    fn paths_only_never_read_the_package_list() {
        let clients = [client("/vendor/bin/cnd", Some(1000))];
        let list = known_from(&clients, || panic!("the package list was read"));
        assert_eq!(list.len(), 1);
    }

    #[test]
    fn the_factories_make_the_audit() -> Result<(), BridgeError> {
        assert_eq!(open_audit()?.name(), TRANSPORT_NAME);
        assert_eq!(make_decoder()?.name(), DECODER_NAME);
        make_normalizer()?;
        Ok(())
    }
}
