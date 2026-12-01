//! The research console catalogue (an app asset) and the bridge tables must agree: a message that
//! the console marks as changing the modem goes to the research writer, so it must be a known
//! mutating message and be on the research table. A message that the console marks as read-only
//! goes to the read path, so it must not be a mutating message.

use nj_qmi::{KNOWN_MUTATING, QmiService, READ_MESSAGES};
use nj_writer::gate::qmi::research_message;
use serde_json::Value;

use crate::support::TestResult;

/// The catalogue file of the console, as the app ships it.
const CATALOGUE: &str =
    include_str!("../../../../../ui/feature-research/src/main/assets/qmi/catalogue.json");

/// Read-only messages of the console that the bridge read list does not hold yet. The read path
/// refuses them with `message_not_allowed`. They are listed here so that this test shows the gap
/// and a new gap fails the test. When the read list gains one of them, delete it from this list.
const NOT_ON_THE_READ_LIST: [(u32, u32); 0] = [];

struct Message {
    service: u32,
    id: u32,
    name: String,
    read_only: bool,
}

fn messages() -> Result<Vec<Message>, Box<dyn std::error::Error>> {
    let root: Value = serde_json::from_str(CATALOGUE)?;
    let mut out = Vec::new();
    let services = root
        .get("services")
        .and_then(Value::as_array)
        .ok_or("the catalogue has no services")?;
    for service in services {
        let number = service
            .get("id")
            .and_then(Value::as_u64)
            .and_then(|id| u32::try_from(id).ok())
            .ok_or("a service has no number")?;
        let list = service
            .get("messages")
            .and_then(Value::as_array)
            .ok_or("a service has no messages")?;
        for message in list {
            out.push(Message {
                service: number,
                id: message
                    .get("id")
                    .and_then(Value::as_u64)
                    .and_then(|id| u32::try_from(id).ok())
                    .ok_or("a message has no ID")?,
                name: message
                    .get("name")
                    .and_then(Value::as_str)
                    .ok_or("a message has no name")?
                    .to_owned(),
                read_only: message
                    .get("readOnly")
                    .and_then(Value::as_bool)
                    .ok_or("a message has no readOnly flag")?,
            });
        }
    }
    Ok(out)
}

fn is_known_mutating(service: u32, id: u32) -> bool {
    KNOWN_MUTATING
        .iter()
        .any(|(s, m, _)| s.id() == service && u32::from(*m) == id)
}

fn on_read_list(service: u32, id: u32) -> bool {
    READ_MESSAGES
        .iter()
        .any(|m| m.service().id() == service && u32::from(m.msg_id()) == id)
}

#[test]
fn every_service_of_the_catalogue_is_a_qmi_service_of_the_bridge() -> TestResult {
    for message in messages()? {
        assert!(
            QmiService::from_id(message.service).is_some(),
            "{} has service {}",
            message.name,
            message.service
        );
    }
    Ok(())
}

#[test]
fn a_console_message_that_changes_the_modem_is_a_known_mutating_message() -> TestResult {
    let mut changing = 0_usize;
    for message in messages()?.iter().filter(|m| !m.read_only) {
        changing = changing.saturating_add(1);
        assert!(
            is_known_mutating(message.service, message.id),
            "{} is marked as changing the modem but is not a known mutating message",
            message.name
        );
        assert!(
            research_message(message.service, message.id).is_some(),
            "{} is not on the research table",
            message.name
        );
    }
    assert!(
        changing > 0,
        "the catalogue has no message that changes the modem"
    );
    Ok(())
}

#[test]
fn a_read_only_console_message_is_never_a_mutating_message() -> TestResult {
    for message in messages()?.iter().filter(|m| m.read_only) {
        assert!(
            !is_known_mutating(message.service, message.id),
            "{} is a mutating message that the console marks as read-only",
            message.name
        );
    }
    Ok(())
}

#[test]
fn a_read_only_console_message_is_on_the_read_list_or_a_known_gap() -> TestResult {
    for message in messages()?.iter().filter(|m| m.read_only) {
        let known_gap = NOT_ON_THE_READ_LIST.contains(&(message.service, message.id));
        assert!(
            on_read_list(message.service, message.id) != known_gap,
            "{} (service {}, message {}): on the read list or a listed gap, not both",
            message.name,
            message.service,
            message.id
        );
    }
    Ok(())
}
