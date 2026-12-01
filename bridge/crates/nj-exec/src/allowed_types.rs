//! Reads the output of `cmd phone get-allowed-network-types-for-users`.
//!
//! The output format is not yet confirmed on the reference device. The parser
//! accepts two forms and nothing else:
//!
//! - binary digits, the same form the set command takes (`11011111101111111111`)
//! - Android network type names joined by `|` (`GSM|GPRS|EDGE`)
//!
//! An optional `label:` prefix on the line is skipped. Any other text, an
//! unknown name or an empty mask gives `None`, which callers must treat as an
//! unknown prior state, never as a known value. Output of a run that did not
//! exit with code 0, timed out, lost bytes past the cap or was not read to the
//! end also gives `None`.

use crate::capture::STDOUT_CAP_BYTES;
use crate::command::FixedCommandKind;
use crate::fields::NetworkTypeBitmask;
use crate::runner::CommandOutput;

/// Most `|`-separated names the parser reads on one line.
pub const MAX_NETWORK_TYPE_NAMES: usize = 32;

/// Android network type names and their bit in the allowed network types
/// bitmask (bit n is network type n + 1).
const NETWORK_TYPE_NAMES: [(&str, u32); 20] = [
    ("GPRS", 0),
    ("EDGE", 1),
    ("UMTS", 2),
    ("CDMA", 3),
    ("CDMA - EvDo rev. 0", 4),
    ("CDMA - EvDo rev. A", 5),
    ("CDMA - 1xRTT", 6),
    ("HSDPA", 7),
    ("HSUPA", 8),
    ("HSPA", 9),
    ("iDEN", 10),
    ("CDMA - EvDo rev. B", 11),
    ("LTE", 12),
    ("CDMA - eHRPD", 13),
    ("HSPA+", 14),
    ("GSM", 15),
    ("TD_SCDMA", 16),
    ("IWLAN", 17),
    ("LTE_CA", 18),
    ("NR", 19),
];

/// Parses the allowed network types from the result of the read command.
/// Returns `None` unless the run is a read of the allowed network types that
/// succeeded, with complete output that the cap did not cut, in one of the
/// accepted forms.
pub fn parse_allowed_network_types(result: &CommandOutput) -> Option<NetworkTypeBitmask> {
    let output = &result.output;
    if result.kind != FixedCommandKind::GetAllowedNetworkTypes
        || !result.succeeded()
        || !output.complete
        || output.truncated()
    {
        return None;
    }
    parse_stdout(&output.stdout)
}

fn parse_stdout(stdout: &[u8]) -> Option<NetworkTypeBitmask> {
    if stdout.len() > STDOUT_CAP_BYTES {
        return None;
    }
    let text = std::str::from_utf8(stdout).ok()?;
    let line = text
        .lines()
        .map(str::trim)
        .rev()
        .find(|line| !line.is_empty())?;
    let value = line.rsplit(':').next()?.trim();
    if value.is_empty() {
        return None;
    }
    if value.bytes().all(|byte| byte == b'0' || byte == b'1') {
        return NetworkTypeBitmask::from_binary_str(value).ok();
    }
    let mut bits: u64 = 0;
    for (index, name) in value.split('|').enumerate() {
        if index >= MAX_NETWORK_TYPE_NAMES {
            return None;
        }
        let bit = bit_for_name(name.trim())?;
        bits |= 1u64.checked_shl(bit)?;
    }
    NetworkTypeBitmask::new(bits).ok()
}

fn bit_for_name(name: &str) -> Option<u32> {
    NETWORK_TYPE_NAMES
        .iter()
        .find(|(known, _)| *known == name)
        .map(|(_, bit)| *bit)
}

#[cfg(test)]
mod tests {
    use std::time::Duration;

    use super::*;
    use crate::capture::CapturedOutput;
    use crate::runner::ExitState;

    fn bits(stdout: &str) -> Option<u32> {
        parse_stdout(stdout.as_bytes()).map(NetworkTypeBitmask::bits)
    }

    fn result(stdout: &[u8]) -> CommandOutput {
        CommandOutput {
            kind: FixedCommandKind::GetAllowedNetworkTypes,
            exit: ExitState::Code(0),
            timed_out: false,
            output: CapturedOutput {
                stdout: stdout.to_vec(),
                stderr: Vec::new(),
                stdout_dropped: 0,
                stderr_dropped: 0,
                complete: true,
            },
            elapsed: Duration::from_millis(40),
        }
    }

    #[test]
    fn reads_a_clean_successful_run() {
        let parsed = parse_allowed_network_types(&result(b"1000000000000011\n"));
        assert_eq!(parsed.map(NetworkTypeBitmask::bits), Some(0x8003));
    }

    #[test]
    fn a_run_that_is_not_clean_is_unknown() {
        let good = result(b"1000000000000011\n");

        let mut failed = good.clone();
        failed.exit = ExitState::Code(1);
        let mut signalled = good.clone();
        signalled.exit = ExitState::Signal(9);
        let mut unknown_exit = good.clone();
        unknown_exit.exit = ExitState::Unknown;
        let mut timed_out = good.clone();
        timed_out.timed_out = true;
        let mut incomplete = good.clone();
        incomplete.output.complete = false;
        let mut cut_stdout = good.clone();
        cut_stdout.output.stdout_dropped = 1;
        let mut cut_stderr = good.clone();
        cut_stderr.output.stderr_dropped = 1;
        let mut other_command = good;
        other_command.kind = FixedCommandKind::Iptables;

        for run in [
            failed,
            signalled,
            unknown_exit,
            timed_out,
            incomplete,
            cut_stdout,
            cut_stderr,
            other_command,
        ] {
            assert_eq!(parse_allowed_network_types(&run), None, "{run:?}");
        }
    }

    #[test]
    fn reads_the_binary_form() {
        assert_eq!(
            bits("11011111101111111111\n"),
            Some(0b1101_1111_1011_1111_1111)
        );
        assert_eq!(bits("1000000000000011"), Some(0b1000_0000_0000_0011));
    }

    #[test]
    fn reads_a_labelled_last_line() {
        assert_eq!(
            bits("Allowed network types: 1000000000000011\n"),
            Some(0x8003)
        );
        assert_eq!(bits("header\n\n  1000000000000011  \n\n"), Some(0x8003));
    }

    #[test]
    fn reads_network_type_names() {
        assert_eq!(bits("GSM|GPRS|EDGE\n"), Some(0x8003));
        assert_eq!(bits("NR | LTE"), Some(0x8_1000));
        assert_eq!(bits("CDMA - EvDo rev. 0|HSPA+"), Some(0x4010));
        assert_eq!(bits("GSM|GSM"), Some(0x8000));
    }

    #[test]
    fn unknown_or_empty_output_is_unknown() {
        for stdout in [
            "",
            "\n\n",
            "0",
            "000",
            "906119",
            "GSM|5G",
            "GSM||EDGE",
            "Error: no SIM",
            "label:",
            "111111111111111111111",
            "gsm",
        ] {
            assert_eq!(bits(stdout), None, "parsed {stdout:?}");
        }
        assert_eq!(parse_stdout(&[0xff, 0xfe]), None);
    }

    #[test]
    fn oversized_or_name_flood_output_is_unknown() {
        let flood = vec!["GSM"; 33].join("|");
        assert_eq!(bits(&flood), None);
        let huge = vec![b'1'; 65_537];
        assert_eq!(parse_stdout(&huge), None);
    }
}
