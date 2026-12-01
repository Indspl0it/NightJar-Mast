//! The writer key: one claim per process, and mutating messages only with the key.
//!
//! This file has one test, because the key is claimed once per test process.

mod common;

use common::{FakeTransport, TestResult, request_msg_id, writes};
use nj_qmi::{MutatingMsg, QmiClient, QmiError, QmiService, WriterKey};

#[test]
#[allow(
    clippy::disallowed_methods,
    reason = "this test checks the claim rule itself; only the guarded writer claims the key elsewhere"
)]
fn key_is_claimed_once_and_gates_mutating_messages() -> TestResult {
    let key = WriterKey::claim().ok_or("the first claim must succeed")?;
    assert!(WriterKey::claim().is_none());
    assert!(WriterKey::claim().is_none());

    let (transport, shared) = FakeTransport::new();
    let mut client = QmiClient::new(QmiService::Nas, transport)?;
    let msg = MutatingMsg::new(&key, QmiService::Nas, 0x0033);
    assert_eq!(msg.service(), QmiService::Nas);
    assert_eq!(msg.msg_id(), 0x0033);
    let txn = client.send_mutating(&key, msg, &[])?;
    assert_eq!(txn, 1);
    let sent = writes(&shared);
    let first = sent.first().ok_or("nothing sent")?;
    assert_eq!(request_msg_id(first), Some(0x0033));
    assert_eq!(client.outstanding(), 1);

    let other = MutatingMsg::new(&key, QmiService::Dms, 0x002E);
    assert!(matches!(
        client.send_mutating(&key, other, &[]),
        Err(QmiError::Refused { .. })
    ));
    assert_eq!(writes(&shared).len(), 1);
    Ok(())
}
