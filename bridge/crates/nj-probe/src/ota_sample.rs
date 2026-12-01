//! The OTA sample: one `diag_mdlog` session through `nj-mdlog` that counts encrypted and plain
//! frames.
//!
//! The probe starts no other command. The session uses the fixed logger command of `nj-exec`
//! through [`MdlogTransport`]: it writes the mask file, starts the logger, tails its files and
//! ends with `diag_mdlog -k` when the transport closes. The mask is a small standard set: the
//! plaintext OTA log codes of [`OTA_CODES`]. A phone that encrypts them sends `0x9E` header
//! frames in their place, and the count of those frames against the plain frames is the result.
//!
//! The sample ends after the window. A helper thread notifies the log hub at that time, so a
//! read that waits for the logger wakes and the loop ends. Nothing here polls.

use std::collections::BTreeMap;
use std::sync::Arc;
use std::sync::atomic::{AtomicU8, AtomicU64};
use std::time::{Duration, Instant};

use nj_core::{ChangeHub, Frame, Transport, Wait};
use nj_diag::mask::command::{LogMask, MaskCommand, bytes_for_bits};
use nj_diag::mask::{MaskSet, MaskSetName};
use nj_exec::{MdlogFileSizeMb, Runner, SystemBackend};
use nj_mdlog::{IdleMode, MdlogConfig, MdlogPaths, MdlogTransport, SHELL_DATA_FILE_LABEL};

use crate::parse::{OTA_CODES, OtaCounts, bounded};

/// The size of one QMDL file in the RAM folder, in MB.
const FILE_MB: u32 = 4;

/// The receive time of a frame is not used by the probe.
fn no_clock() -> i64 {
    0
}

/// The mask set of the sample: one log mask command for each equipment id of [`OTA_CODES`], with
/// the OTA items on.
///
/// # Errors
/// A short text when the DIAG mask loader refuses the commands.
pub fn ota_mask() -> Result<MaskSet, String> {
    let mut by_equip: BTreeMap<u16, Vec<u16>> = BTreeMap::new();
    for code in OTA_CODES {
        by_equip
            .entry(code.checked_div(0x1000).unwrap_or(0))
            .or_default()
            .push(code.checked_rem(0x1000).unwrap_or(0));
    }
    let mut stream = Vec::new();
    for (equip, items) in by_equip {
        let Some(highest) = items.iter().copied().max() else {
            continue;
        };
        let num_items = u32::from(highest).saturating_add(1);
        let mut mask = vec![0_u8; bytes_for_bits(num_items)];
        for item in items {
            let byte = usize::from(item.checked_div(8).unwrap_or(0));
            let bit = item.checked_rem(8).unwrap_or(0);
            if let Some(slot) = mask.get_mut(byte) {
                *slot |= 1_u8.checked_shl(u32::from(bit)).unwrap_or(0);
            }
        }
        let log =
            LogMask::new(u32::from(equip), num_items, mask).map_err(|e| bounded(&e.to_string()))?;
        nj_hdlc::encode_into(&MaskCommand::LogSet(log).encode(), &mut stream);
    }
    MaskSet::from_mask_file(MaskSetName::Standard, &stream).map_err(|e| bounded(&e.to_string()))
}

/// Runs one logger session for `window` and counts the frames.
///
/// # Errors
/// A short text when the logger cannot start, ends early or the mask is refused.
pub fn sample(window: Duration) -> Result<OtaCounts, String> {
    let mask = ota_mask()?;
    let hub = Arc::new(ChangeHub::new());
    let config = MdlogConfig {
        idle: IdleMode::Block(Arc::clone(&hub)),
        paths: MdlogPaths::system(),
        file_size_mb: MdlogFileSizeMb::new(FILE_MB).unwrap_or(MdlogFileSizeMb::DEFAULT),
        out_in_memory: true,
        label: Some(SHELL_DATA_FILE_LABEL),
        mask,
        restart: Arc::new(AtomicU64::new(0)),
        restart_cause: Arc::new(AtomicU8::new(0)),
        clock_ns: no_clock,
    };
    let mut transport = MdlogTransport::new(config, Runner::new(SystemBackend));
    transport.open().map_err(|e| bounded(&e.to_string()))?;

    // The end of the window: this thread wakes the blocked read once, or ends when `done` is
    // notified first.
    let done = Arc::new(ChangeHub::new());
    let timer = {
        let (done, hub) = (Arc::clone(&done), Arc::clone(&hub));
        std::thread::spawn(move || {
            let seen = done.epoch();
            if matches!(done.wait_after(seen, Some(window)), Wait::TimedOut) {
                hub.notify();
            }
        })
    };

    let deadline = Instant::now().checked_add(window);
    let mut counts = OtaCounts::default();
    let mut frame = Frame::new();
    let mut failure = None;
    loop {
        if deadline.is_some_and(|at| Instant::now() >= at) {
            break;
        }
        frame.clear();
        match transport.read(&mut frame) {
            Ok(()) => {
                if !frame.is_empty() {
                    counts.add(frame.bytes());
                }
            }
            Err(e) => {
                failure = Some(bounded(&e.to_string()));
                break;
            }
        }
    }
    done.notify();
    let _ = timer.join();
    // The close ends the logger with `diag_mdlog -k` and removes the files.
    let closed = transport.close();
    match (failure, closed) {
        (Some(why), _) => Err(why),
        (None, Err(e)) => Err(bounded(&e.to_string())),
        (None, Ok(())) => Ok(counts),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_sample_mask_turns_on_the_ota_codes() {
        let set = ota_mask().expect("a valid set");
        assert_eq!(set.name(), MaskSetName::Standard);
        assert!(!set.entries().is_empty());
    }
}
