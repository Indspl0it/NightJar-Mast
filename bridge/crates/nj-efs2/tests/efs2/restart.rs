//! HELLO runs before the first request and again after a modem restart or a lost link.

use nj_efs2::wire::Op;
use nj_efs2::{Efs2Client, Efs2Error, Efs2Path, PortError};

use crate::fake::{Action, FakeModem, NAS, UE_USAGE};

type TestResult = Result<(), Box<dyn std::error::Error>>;

#[test]
fn first_request_is_hello_and_it_runs_once() -> TestResult {
    let mut client = Efs2Client::new(FakeModem::reference());
    assert!(client.hello_needed());
    client.list_dir(&Efs2Path::parse(NAS)?)?;
    client.read_file(&Efs2Path::parse(UE_USAGE)?, 64)?;
    assert_eq!(client.port().ops().first(), Some(&Some(Op::Hello)));
    assert_eq!(client.port().count(Op::Hello), 1);
    assert_eq!(client.stats().hellos, 1);
    assert!(!client.hello_needed());
    assert_eq!(client.port().without_session, 0);
    Ok(())
}

#[test]
fn client_with_a_session_sends_no_hello_until_a_port_error() -> TestResult {
    let mut client = Efs2Client::with_session(FakeModem::reference());
    assert!(!client.hello_needed());
    client.list_dir(&Efs2Path::parse(NAS)?)?;
    client.read_file(&Efs2Path::parse(UE_USAGE)?, 64)?;
    assert_eq!(client.port().count(Op::Hello), 0);
    assert_eq!(client.stats().hellos, 0);
    client
        .port_mut()
        .script
        .push_back(Action::Fail(PortError::Closed));
    assert!(client.read_file(&Efs2Path::parse(UE_USAGE)?, 64).is_err());
    assert!(client.hello_needed());
    let before = client.port().requests.len();
    client.read_file(&Efs2Path::parse(UE_USAGE)?, 64)?;
    assert_eq!(client.port().ops().get(before), Some(&Some(Op::Hello)));
    Ok(())
}

#[test]
fn modem_restart_makes_the_next_call_run_hello_first() -> TestResult {
    let mut client = Efs2Client::new(FakeModem::reference());
    client.read_file(&Efs2Path::parse(UE_USAGE)?, 64)?;
    client.port_mut().restart();
    client.notify_modem_restart();
    assert!(client.hello_needed());
    let before = client.port().requests.len();
    assert_eq!(
        client.read_file(&Efs2Path::parse(UE_USAGE)?, 64)?,
        vec![0x00]
    );
    assert_eq!(
        client.port().ops().get(before),
        Some(&Some(Op::Hello)),
        "first request after the restart"
    );
    assert_eq!(client.port().count(Op::Hello), 2);
    assert_eq!(client.port().without_session, 0);
    Ok(())
}

#[test]
fn closed_link_makes_the_next_call_run_hello_first() -> TestResult {
    let mut client = Efs2Client::new(FakeModem::reference());
    client.list_dir(&Efs2Path::parse("/nv")?)?;
    // The modem restarts and the port reports the closed link on the next request.
    client.port_mut().restart();
    client
        .port_mut()
        .script
        .push_back(Action::Fail(PortError::Closed));
    assert!(matches!(
        client.list_dir(&Efs2Path::parse("/nv")?),
        Err(Efs2Error::Port {
            source: PortError::Closed,
            ..
        })
    ));
    assert!(client.hello_needed());
    let before = client.port().requests.len();
    client.list_dir(&Efs2Path::parse("/nv")?)?;
    assert_eq!(client.port().ops().get(before), Some(&Some(Op::Hello)));
    // Only the request that found the closed link went out without a session.
    assert_eq!(client.port().without_session, 1);
    Ok(())
}

#[test]
fn failed_hello_is_returned_and_tried_again() -> TestResult {
    let mut client = Efs2Client::new(FakeModem::reference());
    client
        .port_mut()
        .script
        .push_back(Action::Fail(PortError::Timeout));
    assert!(matches!(
        client.read_file(&Efs2Path::parse(UE_USAGE)?, 64),
        Err(Efs2Error::Port {
            op: Op::Hello,
            source: PortError::Timeout
        })
    ));
    // Only the HELLO went out.
    assert_eq!(client.port().requests.len(), 1);
    assert!(client.hello_needed());
    assert_eq!(
        client.read_file(&Efs2Path::parse(UE_USAGE)?, 64)?,
        vec![0x00]
    );
    assert_eq!(client.port().count(Op::Hello), 2);
    Ok(())
}

#[test]
fn hello_reply_without_its_echo_is_bad() -> TestResult {
    let mut client = Efs2Client::new(FakeModem::reference());
    client
        .port_mut()
        .script
        .push_back(Action::Raw(vec![0x13, 0x4B, 0x13]));
    assert!(matches!(
        client.hello(),
        Err(Efs2Error::BadReply { op: Op::Hello, .. })
    ));
    assert!(client.hello_needed());
    client.hello()?;
    assert!(!client.hello_needed());
    Ok(())
}

#[test]
fn explicit_hello_runs_even_when_the_session_is_set_up() -> TestResult {
    let mut client = Efs2Client::new(FakeModem::reference());
    client.hello()?;
    client.hello()?;
    assert_eq!(client.port().count(Op::Hello), 2);
    Ok(())
}

#[test]
fn hello_refused_with_a_diag_error_code_does_not_stop_the_reads() -> TestResult {
    let mut client = Efs2Client::new(FakeModem::reference());
    // The reference device answered the short HELLO with DIAG error 0x15 (bad length).
    client
        .port_mut()
        .script
        .push_back(Action::Fail(PortError::Rejected { code: 0x15 }));
    let listing = client.list_dir(&Efs2Path::parse(NAS)?)?;
    assert_eq!(listing.entries.len(), 2);
    assert!(!client.hello_needed());
    assert_eq!(client.stats().hellos, 0);
    assert_eq!(client.stats().hellos_refused, 1);
    // The client does not send HELLO again for every request.
    client.read_file(&Efs2Path::parse(UE_USAGE)?, 64)?;
    assert_eq!(client.port().count(Op::Hello), 1);
    Ok(())
}

#[test]
fn hello_timeout_still_fails_the_call() -> TestResult {
    let mut client = Efs2Client::new(FakeModem::reference());
    client
        .port_mut()
        .script
        .push_back(Action::Fail(PortError::Timeout));
    assert!(matches!(
        client.list_dir(&Efs2Path::parse("/nv")?),
        Err(Efs2Error::Port {
            op: Op::Hello,
            source: PortError::Timeout,
        })
    ));
    assert!(client.hello_needed());
    Ok(())
}
