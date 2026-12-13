//! Joins decoded system information blocks to the cell that sent them, and states what the cell
//! does not send.
//!
//! The neighbour blocks of a cell carry no identity of their own. This module keeps, per SIM,
//! the cell that the last SIB1 (LTE) or type 3 message (GSM) named, and gives every later block
//! the full cell key of that cell. The detectors that read neighbour lists need that key.
//!
//! # LTE
//!
//! The cache holds at most [`MAX_LTE_CELLS`] cells per SIM, found by the EARFCN and the physical
//! cell ID of the log header. A block with no matching SIB1 gives no neighbour event, because
//! the detector needs the full key. A SIB6 or SIB7 without a match still gives the priority
//! event of the legacy priority check, with the partial key.
//!
//! A SIB5 can never be empty by format, so "the tower lists no neighbours" cannot be read from
//! a block. It is read from the SIB1 scheduling list: a block that SIB1 does not schedule is not
//! sent. The module then emits an empty record for SIB4 and SIB5. It does so only when no other
//! neighbour block is scheduled and still unread (SIB6, SIB7, SIB8, SIB24), because a block
//! that lists neighbours of another network type is a neighbour list too. A scheduled block that
//! the decoder cannot read (SIB8) holds the empty records back for good. So does a block that
//! has not arrived yet: the empty records wait until it has.
//!
//! The legacy priority check compares the priority of SIB6 and SIB7 with the highest LTE
//! priority of the cell. That value comes from SIB3 (serving frequency) and SIB5 (carriers).
//! It is set only when SIB3 has been read, and, when SIB1 schedules SIB5, only after SIB5 has
//! been read too. Each time it changes, the SIB6 and SIB7 events are sent again with it.
//!
//! # GSM
//!
//! The header of the log packet has no channel number. The module joins type 2, 2bis, 2ter and
//! 2quater to the last type 3 message of the same SIM. A type 3 message with another cell
//! identity or location area starts a new cell and drops the old blocks. Type 3 repeats every
//! second or so, so a repeat that changes nothing gives no event, except every
//! [`GSM_REPEATS_PER_PICTURE`]th repeat, which sends the whole picture again.
//!
//! The type 2 list is empty only when its list is the complete BA list (extension indication
//! 0, or a type 2bis that completes it) and every other message that type 3 announces (type
//! 2ter, type 2quater) has arrived. Until then the type 2 record says that its chain is
//! incomplete, so it counts as unknown and never as empty. Type 2quater counts as a neighbour
//! list by its presence alone.

use std::collections::{BTreeMap, HashMap};

use nj_proto::v1::{CellKey, SystemInfoObserved};

use crate::gsm_rr::{FrequencyList, Si3, SystemInfo};
use crate::lte_rrc::{Sib1, SystemInformation};
use crate::normalize::{plmn_text, wire};

/// The most LTE cells that the join keeps for one SIM.
pub const MAX_LTE_CELLS: usize = 8;

/// Every this many identical type 3 messages, the GSM picture is sent again.
pub const GSM_REPEATS_PER_PICTURE: u32 = 8;

/// The SIB numbers that carry neighbour lists, of the same or another network type.
const NEIGHBOUR_BLOCKS: [u8; 6] = [4, 5, 6, 7, 8, 24];

/// The neighbour blocks that the decoder reads.
const READABLE_BLOCKS: [u8; 5] = [4, 5, 6, 7, 24];

fn to_i32(value: usize) -> i32 {
    i32::try_from(value).unwrap_or(i32::MAX)
}

/// What the join knows of one block that was read.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
struct Seen {
    /// The number of neighbours that the block lists.
    count: usize,
    /// The highest priority in the block, for SIB5 (LTE), SIB6 and SIB7.
    priority_max: Option<u8>,
}

/// One LTE cell of the cache.
#[derive(Debug, Clone)]
struct LteCell {
    earfcn: u32,
    pci: u16,
    key: CellKey,
    value_tag: u8,
    scheduled: Vec<u8>,
    seen: BTreeMap<u8, Seen>,
    serving_priority: Option<u8>,
    empties_sent: bool,
}

fn lte_block_name(block: u8) -> String {
    format!("sib{block}")
}

impl LteCell {
    fn event(&self, block: u8) -> SystemInfoObserved {
        SystemInfoObserved {
            sib: lte_block_name(block),
            cell: Some(self.key.clone()),
            value_tag: u32::from(self.value_tag),
            chain_complete: Some(true),
            ..Default::default()
        }
    }

    /// True when every scheduled neighbour block has been read, so that a block that is not
    /// scheduled really is the absence of a list.
    fn ready(&self) -> bool {
        NEIGHBOUR_BLOCKS.iter().all(|block| {
            !self.scheduled.contains(block)
                || (READABLE_BLOCKS.contains(block) && self.seen.contains_key(block))
        })
    }

    /// The highest LTE priority of the cell, when SIB3 and (if scheduled) SIB5 are known.
    fn lte_priority_max(&self) -> Option<u8> {
        let serving = self.serving_priority?;
        match self.seen.get(&5) {
            Some(sib5) => Some(sib5.priority_max.map_or(serving, |p| p.max(serving))),
            None if self.scheduled.contains(&5) => None,
            None => Some(serving),
        }
    }

    fn block_event(&self, block: u8) -> Option<SystemInfoObserved> {
        let seen = self.seen.get(&block)?;
        let mut event = self.event(block);
        event.neighbour_count = to_i32(seen.count);
        if block == 6 || block == 7 {
            event.legacy_priority_max = seen.priority_max.map(i32::from);
            event.serving_lte_priority_max = self.lte_priority_max().map(i32::from);
        }
        Some(event)
    }

    /// The empty records of SIB4 and SIB5 that the schedule proves, when nothing is pending.
    fn empties(&mut self) -> Vec<SystemInfoObserved> {
        if !self.ready() {
            return Vec::new();
        }
        self.empties_sent = true;
        [4u8, 5]
            .into_iter()
            .filter(|block| !self.scheduled.contains(block) && !self.seen.contains_key(block))
            .map(|block| self.event(block))
            .collect()
    }

    /// Every record that the cell has: the blocks that were read and the proven empty ones.
    fn picture(&mut self) -> Vec<SystemInfoObserved> {
        let mut out: Vec<SystemInfoObserved> = READABLE_BLOCKS
            .iter()
            .filter_map(|block| self.block_event(*block))
            .collect();
        out.extend(self.empties());
        out
    }

    /// Takes the blocks of one message and returns the records that changed.
    fn on_content(
        &mut self,
        blocks: &[(u8, Seen)],
        serving_priority: Option<u8>,
    ) -> Vec<SystemInfoObserved> {
        let before = self.lte_priority_max();
        for (block, seen) in blocks {
            self.seen.insert(*block, *seen);
        }
        if serving_priority.is_some() {
            self.serving_priority = serving_priority;
        }
        let after = self.lte_priority_max();
        let mut out: Vec<SystemInfoObserved> = blocks
            .iter()
            .filter_map(|(block, _)| self.block_event(*block))
            .collect();
        if before != after {
            for block in [6u8, 7] {
                if !blocks.iter().any(|(b, _)| *b == block) {
                    out.extend(self.block_event(block));
                }
            }
        }
        if !self.empties_sent {
            out.extend(self.empties());
        }
        out
    }
}

/// One GSM cell: the last type 3 message of a SIM and the blocks that came after it.
#[derive(Debug, Clone)]
struct GsmCell {
    key: CellKey,
    si2ter_expected: bool,
    si2quater_expected: bool,
    si2: Option<FrequencyList>,
    si2bis: Option<FrequencyList>,
    si2ter: Option<FrequencyList>,
    si2quater: bool,
    repeats: u32,
}

impl GsmCell {
    fn event(&self, block: &str) -> SystemInfoObserved {
        SystemInfoObserved {
            sib: block.to_owned(),
            cell: Some(self.key.clone()),
            ..Default::default()
        }
    }

    fn list_event(&self, block: &str, list: &FrequencyList, complete: bool) -> SystemInfoObserved {
        let mut event = self.event(block);
        event.neighbour_count = to_i32(list.arfcns);
        event.chain_complete = Some(complete);
        event
    }

    /// True when the type 2 list is the whole list of the cell and nothing announced is
    /// still to come.
    fn si2_chain_complete(&self) -> bool {
        let Some(si2) = &self.si2 else {
            return false;
        };
        let bis_done = !si2.part_of_ba || self.si2bis.is_some_and(|bis| !bis.part_of_ba);
        let ter_done = !self.si2ter_expected || self.si2ter.is_some();
        let quater_done = !self.si2quater_expected || self.si2quater;
        bis_done && ter_done && quater_done
    }

    fn si2_event(&self) -> Option<SystemInfoObserved> {
        let si2 = self.si2.as_ref()?;
        Some(self.list_event("si2", si2, self.si2_chain_complete()))
    }

    fn quater_event(&self) -> Option<SystemInfoObserved> {
        // The presence is the only fact: the rest octets are not read. The count of 1 says
        // that the message is there, not how many neighbours it names.
        self.si2quater.then(|| {
            let mut event = self.event("si2quater");
            event.neighbour_count = 1;
            event
        })
    }

    fn picture(&self) -> Vec<SystemInfoObserved> {
        let mut out = Vec::new();
        out.extend(self.si2_event());
        if let Some(bis) = &self.si2bis {
            out.push(self.list_event("si2bis", bis, true));
        }
        if let Some(ter) = &self.si2ter {
            out.push(self.list_event("si2ter", ter, true));
        }
        out.extend(self.quater_event());
        out
    }
}

/// The join state of one OTA normalizer.
#[derive(Debug, Clone, Default)]
pub struct SysInfoJoin {
    lte: HashMap<u8, Vec<LteCell>>,
    gsm: HashMap<u8, GsmCell>,
}

impl SysInfoJoin {
    /// Makes an empty join.
    pub fn new() -> Self {
        Self::default()
    }

    /// Takes an LTE SIB1. Returns the SIB1 record and the records of the cell that SIB1 proves.
    pub fn lte_sib1(
        &mut self,
        sim: u8,
        sib1: &Sib1,
        pci: Option<u16>,
        earfcn: Option<u32>,
    ) -> Vec<SystemInfoObserved> {
        let (mcc, mnc) = plmn_text(sib1.plmns.first());
        let key = CellKey {
            net_type: wire::net::LTE,
            mcc,
            mnc,
            tac_or_lac: u32::from(sib1.tac),
            cell_id: u64::from(sib1.cell_identity),
            pci: pci.map(i32::from),
            arfcn: earfcn.and_then(|a| i32::try_from(a).ok()),
            ..Default::default()
        };
        let head = SystemInfoObserved {
            sib: "sib1".to_owned(),
            cell: Some(key.clone()),
            value_tag: u32::from(sib1.value_tag),
            barred: sib1.cell_barred,
            ..Default::default()
        };
        let mut out = vec![head];
        let (Some(pci), Some(earfcn)) = (pci, earfcn) else {
            return out;
        };
        let mut scheduled = sib1.scheduled_sibs.clone();
        scheduled.sort_unstable();
        scheduled.dedup();
        let cells = self.lte.entry(sim).or_default();
        let kept = cells
            .iter()
            .position(|c| c.earfcn == earfcn && c.pci == pci)
            .map(|at| cells.remove(at))
            // The same cell with the same value tag keeps what was read. Any change starts again.
            .filter(|c| c.key == key && c.value_tag == sib1.value_tag);
        let mut cell = kept.unwrap_or_else(|| LteCell {
            earfcn,
            pci,
            key,
            value_tag: sib1.value_tag,
            scheduled: Vec::new(),
            seen: BTreeMap::new(),
            serving_priority: None,
            empties_sent: false,
        });
        cell.scheduled = scheduled;
        out.extend(cell.picture());
        if cells.len() >= MAX_LTE_CELLS {
            cells.remove(0);
        }
        cells.push(cell);
        out
    }

    /// Takes the blocks of an LTE `SystemInformation` message.
    pub fn lte_system_information(
        &mut self,
        sim: u8,
        si: &SystemInformation,
        pci: Option<u16>,
        earfcn: Option<u32>,
    ) -> Vec<SystemInfoObserved> {
        let mut blocks: Vec<(u8, Seen)> = Vec::new();
        if let Some(sib4) = &si.sib4 {
            blocks.push((
                4,
                Seen {
                    count: sib4.neighbour_cells,
                    priority_max: None,
                },
            ));
        }
        if let Some(sib5) = &si.sib5 {
            blocks.push((
                5,
                Seen {
                    count: sib5.carriers.len(),
                    priority_max: sib5.carriers.iter().filter_map(|c| c.priority).max(),
                },
            ));
        }
        if let Some(sib6) = &si.sib6 {
            let list = sib6.fdd.iter().chain(sib6.tdd.iter());
            blocks.push((
                6,
                Seen {
                    count: sib6.fdd.len().saturating_add(sib6.tdd.len()),
                    priority_max: list.filter_map(|f| f.priority).max(),
                },
            ));
        }
        if let Some(sib7) = &si.sib7 {
            blocks.push((
                7,
                Seen {
                    count: sib7.geran.len(),
                    priority_max: sib7.geran.iter().filter_map(|g| g.priority).max(),
                },
            ));
        }
        if let Some(sib24) = &si.sib24 {
            blocks.push((
                24,
                Seen {
                    count: sib24.carriers,
                    priority_max: None,
                },
            ));
        }
        let serving_priority = si.sib3.map(|s| s.serving_priority);
        let found = match (pci, earfcn) {
            (Some(pci), Some(earfcn)) => self.lte.get_mut(&sim).and_then(|cells| {
                cells
                    .iter_mut()
                    .find(|c| c.earfcn == earfcn && c.pci == pci)
            }),
            _ => None,
        };
        match found {
            Some(cell) => cell.on_content(&blocks, serving_priority),
            None => unjoined_priorities(&blocks, pci, earfcn),
        }
    }

    /// Takes a GSM system information message.
    pub fn gsm(&mut self, sim: u8, info: &SystemInfo) -> Vec<SystemInfoObserved> {
        match info {
            SystemInfo::Si3(si3) => self.gsm_si3(sim, si3),
            other => {
                let Some(cell) = self.gsm.get_mut(&sim) else {
                    return Vec::new();
                };
                gsm_block(cell, other)
            }
        }
    }

    fn gsm_si3(&mut self, sim: u8, si3: &Si3) -> Vec<SystemInfoObserved> {
        let (mcc, mnc) = plmn_text(Some(&si3.plmn));
        let key = CellKey {
            net_type: wire::net::GSM,
            mcc,
            mnc,
            tac_or_lac: u32::from(si3.lac),
            cell_id: u64::from(si3.cell_id),
            ..Default::default()
        };
        let head = SystemInfoObserved {
            sib: "si3".to_owned(),
            cell: Some(key.clone()),
            ..Default::default()
        };
        if let Some(cell) = self.gsm.get_mut(&sim)
            && cell.key == key
        {
            let same = cell.si2ter_expected == si3.si2ter_indicator
                && cell.si2quater_expected == si3.si2quater_indicator;
            cell.si2ter_expected = si3.si2ter_indicator;
            cell.si2quater_expected = si3.si2quater_indicator;
            cell.repeats = cell.repeats.saturating_add(1);
            if same && cell.repeats.checked_rem(GSM_REPEATS_PER_PICTURE) != Some(0) {
                return Vec::new();
            }
            let mut out = vec![head];
            out.extend(cell.picture());
            return out;
        }
        let cell = GsmCell {
            key,
            si2ter_expected: si3.si2ter_indicator,
            si2quater_expected: si3.si2quater_indicator,
            si2: None,
            si2bis: None,
            si2ter: None,
            si2quater: false,
            repeats: 0,
        };
        self.gsm.insert(sim, cell);
        vec![head]
    }
}

/// Stores one GSM block in `cell` and returns the records that changed.
fn gsm_block(cell: &mut GsmCell, info: &SystemInfo) -> Vec<SystemInfoObserved> {
    let mut out = Vec::new();
    match info {
        SystemInfo::Si2(list) => {
            if cell.si2.as_ref() != Some(list) {
                cell.si2 = Some(*list);
                out.extend(cell.si2_event());
            }
        }
        SystemInfo::Si2bis(list) => {
            if cell.si2bis.as_ref() != Some(list) {
                cell.si2bis = Some(*list);
                out.push(cell.list_event("si2bis", list, true));
                // The type 2 record depends on whether this message completes the list.
                out.extend(cell.si2_event());
            }
        }
        SystemInfo::Si2ter(list) => {
            if cell.si2ter.as_ref() != Some(list) {
                cell.si2ter = Some(*list);
                out.push(cell.list_event("si2ter", list, true));
                out.extend(cell.si2_event());
            }
        }
        SystemInfo::Si2quater => {
            if !cell.si2quater {
                cell.si2quater = true;
                out.extend(cell.quater_event());
                out.extend(cell.si2_event());
            }
        }
        SystemInfo::Si3(_) => {}
    }
    out
}

/// The priority records of SIB6 and SIB7 for a cell with no SIB1 yet: the partial key of the
/// log header, as before the join existed. No other block gives a record without a key.
fn unjoined_priorities(
    blocks: &[(u8, Seen)],
    pci: Option<u16>,
    earfcn: Option<u32>,
) -> Vec<SystemInfoObserved> {
    let cell = CellKey {
        net_type: wire::net::LTE,
        pci: pci.map(i32::from),
        arfcn: earfcn.and_then(|a| i32::try_from(a).ok()),
        ..Default::default()
    };
    blocks
        .iter()
        .filter(|(block, _)| *block == 6 || *block == 7)
        .map(|(block, seen)| SystemInfoObserved {
            sib: lte_block_name(*block),
            cell: Some(cell.clone()),
            legacy_priority_max: seen.priority_max.map(i32::from),
            ..Default::default()
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::lte_rrc::{
        GeranBand, GeranCarriers, GeranPriority, InterFreqCarrier, Plmn, Sib3, Sib4, Sib5, Sib6,
        Sib7, UtraPriority,
    };

    fn sib1(cell: u32, tag: u8, scheduled: &[u8]) -> Sib1 {
        Sib1 {
            plmns: vec![Plmn {
                mcc: Some([0, 0, 1]),
                mnc: vec![0, 1],
            }],
            tac: 7,
            cell_identity: cell,
            cell_barred: false,
            scheduled_sibs: scheduled.to_vec(),
            value_tag: tag,
        }
    }

    fn names(events: &[SystemInfoObserved]) -> Vec<&str> {
        events.iter().map(|e| e.sib.as_str()).collect()
    }

    fn event<'a>(events: &'a [SystemInfoObserved], sib: &str) -> Option<&'a SystemInfoObserved> {
        events.iter().find(|e| e.sib == sib)
    }

    const AT: (Option<u16>, Option<u32>) = (Some(5), Some(1625));

    #[test]
    fn a_schedule_without_neighbour_blocks_proves_empty_sib4_and_sib5() {
        let mut join = SysInfoJoin::new();
        let out = join.lte_sib1(1, &sib1(10, 3, &[3]), AT.0, AT.1);
        assert_eq!(names(&out), ["sib1", "sib4", "sib5"]);
        for sib in ["sib4", "sib5"] {
            let e = event(&out, sib).map(|e| (e.neighbour_count, e.chain_complete));
            assert_eq!(e, Some((0, Some(true))));
        }
        // The empty records carry the full key of SIB1.
        let key = event(&out, "sib1").and_then(|e| e.cell.clone());
        assert_eq!(event(&out, "sib4").and_then(|e| e.cell.clone()), key);
        let key = key.unwrap_or_default();
        assert_eq!((key.mcc.as_str(), key.mnc.as_str()), ("001", "01"));
        assert_eq!((key.tac_or_lac, key.cell_id), (7, 10));
        assert_eq!((key.pci, key.arfcn), (Some(5), Some(1625)));
    }

    #[test]
    fn a_scheduled_block_holds_the_empty_records_back_until_it_is_read() {
        let mut join = SysInfoJoin::new();
        // SIB5 and SIB7 scheduled: nothing is proven yet.
        let out = join.lte_sib1(1, &sib1(10, 3, &[3, 5, 7]), AT.0, AT.1);
        assert_eq!(names(&out), ["sib1"]);
        let si = SystemInformation {
            sib5: Some(Sib5 {
                carriers: vec![InterFreqCarrier {
                    carrier_freq: 100,
                    priority: Some(3),
                    neighbour_cells: 0,
                }],
            }),
            complete: true,
            ..Default::default()
        };
        let out = join.lte_system_information(1, &si, AT.0, AT.1);
        // The SIB5 list is a neighbour list. SIB7 is still unread, so no empty record yet.
        assert_eq!(names(&out), ["sib5"]);
        assert_eq!(out.first().map(|e| e.neighbour_count), Some(1));
        let si = SystemInformation {
            sib7: Some(Sib7 {
                geran: vec![GeranPriority {
                    carriers: GeranCarriers {
                        starting_arfcn: 10,
                        band: GeranBand::Dcs1800,
                        following: Vec::new(),
                    },
                    priority: Some(1),
                }],
            }),
            complete: true,
            ..Default::default()
        };
        let out = join.lte_system_information(1, &si, AT.0, AT.1);
        // Now every scheduled block is read: SIB4 is proven empty, SIB5 is not.
        assert_eq!(names(&out), ["sib7", "sib4"]);
    }

    #[test]
    fn an_unreadable_scheduled_block_never_proves_empty() {
        let mut join = SysInfoJoin::new();
        // SIB8 (CDMA2000 reselection) is scheduled and has no decoder.
        let out = join.lte_sib1(1, &sib1(10, 3, &[3, 8]), AT.0, AT.1);
        assert_eq!(names(&out), ["sib1"]);
        let si = SystemInformation {
            sib4: Some(Sib4::default()),
            complete: true,
            ..Default::default()
        };
        let out = join.lte_system_information(1, &si, AT.0, AT.1);
        assert_eq!(names(&out), ["sib4"]);
        assert_eq!(out.first().map(|e| e.neighbour_count), Some(0));
    }

    #[test]
    fn a_block_without_a_sib1_gives_no_neighbour_record() {
        let mut join = SysInfoJoin::new();
        let si = SystemInformation {
            sib4: Some(Sib4 {
                neighbour_cells: 2,
                excluded_cells: 0,
            }),
            sib5: Some(Sib5 {
                carriers: vec![InterFreqCarrier {
                    carrier_freq: 1,
                    priority: None,
                    neighbour_cells: 0,
                }],
            }),
            complete: true,
            ..Default::default()
        };
        assert!(join.lte_system_information(1, &si, AT.0, AT.1).is_empty());
        // A SIB1 of another cell does not match.
        join.lte_sib1(1, &sib1(10, 3, &[3, 5]), Some(9), Some(1625));
        assert!(join.lte_system_information(1, &si, AT.0, AT.1).is_empty());
        // Another SIM has its own cache.
        assert!(
            join.lte_system_information(2, &si, Some(9), Some(1625))
                .is_empty()
        );
    }

    #[test]
    fn sib6_and_sib7_without_a_sib1_keep_the_priority_record() {
        let mut join = SysInfoJoin::new();
        let si = SystemInformation {
            sib6: Some(Sib6 {
                fdd: vec![UtraPriority {
                    carrier_freq: 10_700,
                    priority: Some(2),
                }],
                tdd: Vec::new(),
            }),
            complete: true,
            ..Default::default()
        };
        let out = join.lte_system_information(1, &si, AT.0, AT.1);
        assert_eq!(names(&out), ["sib6"]);
        let first = out.first();
        assert_eq!(first.and_then(|e| e.legacy_priority_max), Some(2));
        assert_eq!(first.and_then(|e| e.serving_lte_priority_max), None);
        let key = first.and_then(|e| e.cell.clone()).unwrap_or_default();
        assert_eq!((key.pci, key.arfcn), (Some(5), Some(1625)));
    }

    #[test]
    fn the_lte_priority_waits_for_sib3_and_a_scheduled_sib5() {
        let mut join = SysInfoJoin::new();
        join.lte_sib1(1, &sib1(10, 3, &[3, 5, 6]), AT.0, AT.1);
        let sib6 = SystemInformation {
            sib6: Some(Sib6 {
                fdd: vec![UtraPriority {
                    carrier_freq: 10_700,
                    priority: Some(4),
                }],
                tdd: Vec::new(),
            }),
            complete: true,
            ..Default::default()
        };
        let out = join.lte_system_information(1, &sib6, AT.0, AT.1);
        let e = event(&out, "sib6");
        assert_eq!(e.and_then(|e| e.legacy_priority_max), Some(4));
        assert_eq!(e.and_then(|e| e.serving_lte_priority_max), None);
        // SIB3 alone is not enough: SIB5 is scheduled and unread.
        let sib3 = SystemInformation {
            sib3: Some(Sib3 {
                serving_priority: 5,
            }),
            complete: true,
            ..Default::default()
        };
        let out = join.lte_system_information(1, &sib3, AT.0, AT.1);
        assert!(event(&out, "sib6").is_none());
        // SIB5 completes it: the SIB6 record is sent again with the highest LTE priority.
        let sib5 = SystemInformation {
            sib5: Some(Sib5 {
                carriers: vec![
                    InterFreqCarrier {
                        carrier_freq: 100,
                        priority: Some(6),
                        neighbour_cells: 0,
                    },
                    InterFreqCarrier {
                        carrier_freq: 200,
                        priority: None,
                        neighbour_cells: 0,
                    },
                ],
            }),
            complete: true,
            ..Default::default()
        };
        let out = join.lte_system_information(1, &sib5, AT.0, AT.1);
        assert_eq!(names(&out), ["sib5", "sib6", "sib4"]);
        let e = event(&out, "sib6");
        assert_eq!(e.and_then(|e| e.legacy_priority_max), Some(4));
        assert_eq!(e.and_then(|e| e.serving_lte_priority_max), Some(6));
    }

    #[test]
    fn the_cache_follows_the_value_tag_the_cell_and_the_bound() {
        let mut join = SysInfoJoin::new();
        join.lte_sib1(1, &sib1(10, 3, &[3, 4]), AT.0, AT.1);
        let sib4 = SystemInformation {
            sib4: Some(Sib4::default()),
            complete: true,
            ..Default::default()
        };
        let out = join.lte_system_information(1, &sib4, AT.0, AT.1);
        assert_eq!(names(&out), ["sib4", "sib5"]);
        // The same SIB1 again: what was read stays, and the picture is sent again.
        let out = join.lte_sib1(1, &sib1(10, 3, &[3, 4]), AT.0, AT.1);
        assert_eq!(names(&out), ["sib1", "sib4", "sib5"]);
        // A new value tag drops it: SIB4 is scheduled and unread again.
        let out = join.lte_sib1(1, &sib1(10, 4, &[3, 4]), AT.0, AT.1);
        assert_eq!(names(&out), ["sib1"]);
        // Many cells stay inside the bound.
        for n in 0..40u16 {
            join.lte_sib1(1, &sib1(u32::from(n), 1, &[3]), Some(n), Some(1625));
        }
        assert!(join.lte.get(&1).is_some_and(|c| c.len() <= MAX_LTE_CELLS));
        // The newest cell is still there. The first one is gone, and its block finds no cell.
        let newest = join.lte_system_information(1, &sib4, Some(39), Some(1625));
        assert_eq!(names(&newest), ["sib4"]);
        assert!(
            join.lte_system_information(1, &sib4, Some(0), Some(1625))
                .is_empty()
        );
    }

    fn si3(cell: u16, lac: u16, ter: bool, quater: bool) -> Si3 {
        Si3 {
            cell_id: cell,
            plmn: Plmn {
                mcc: Some([0, 0, 1]),
                mnc: vec![0, 1],
            },
            lac,
            si2ter_indicator: ter,
            si2quater_indicator: quater,
        }
    }

    fn list(arfcns: usize, part_of_ba: bool) -> FrequencyList {
        FrequencyList {
            arfcns,
            part_of_ba,
            ba_indication: false,
        }
    }

    #[test]
    fn gsm_si2_is_empty_only_when_nothing_announced_is_missing() {
        let mut join = SysInfoJoin::new();
        // Blocks before the first type 3 message have no cell.
        assert!(join.gsm(1, &SystemInfo::Si2(list(0, false))).is_empty());
        let out = join.gsm(1, &SystemInfo::Si3(si3(1, 2, true, true)));
        assert_eq!(names(&out), ["si3"]);
        let out = join.gsm(1, &SystemInfo::Si2(list(0, false)));
        let e = event(&out, "si2");
        assert_eq!(
            e.map(|e| (e.neighbour_count, e.chain_complete)),
            Some((0, Some(false)))
        );
        // Type 2ter arrives: type 2quater is still announced.
        let out = join.gsm(1, &SystemInfo::Si2ter(list(0, false)));
        assert_eq!(
            event(&out, "si2").and_then(|e| e.chain_complete),
            Some(false)
        );
        // Type 2quater arrives: the list is complete and empty, and the quater block lists.
        let out = join.gsm(1, &SystemInfo::Si2quater);
        assert_eq!(names(&out), ["si2quater", "si2"]);
        assert_eq!(
            event(&out, "si2").and_then(|e| e.chain_complete),
            Some(true)
        );
        // A repeat of a block gives nothing.
        assert!(join.gsm(1, &SystemInfo::Si2quater).is_empty());
        // The key has the location area and no channel number.
        let key = event(&out, "si2")
            .and_then(|e| e.cell.clone())
            .unwrap_or_default();
        assert_eq!(
            (key.net_type, key.tac_or_lac, key.cell_id),
            (wire::net::GSM, 2, 1)
        );
        assert_eq!((key.pci, key.arfcn), (None, None));
    }

    #[test]
    fn gsm_part_of_ba_waits_for_type_2bis() {
        let mut join = SysInfoJoin::new();
        join.gsm(1, &SystemInfo::Si3(si3(1, 2, false, false)));
        let out = join.gsm(1, &SystemInfo::Si2(list(0, true)));
        assert_eq!(
            event(&out, "si2").and_then(|e| e.chain_complete),
            Some(false)
        );
        // A type 2bis that is itself a part leaves it open.
        let out = join.gsm(1, &SystemInfo::Si2bis(list(0, true)));
        assert_eq!(
            event(&out, "si2").and_then(|e| e.chain_complete),
            Some(false)
        );
        let out = join.gsm(1, &SystemInfo::Si2bis(list(0, false)));
        assert_eq!(
            event(&out, "si2").and_then(|e| e.chain_complete),
            Some(true)
        );
        // A list with ARFCNs is a list whatever the chain says.
        let out = join.gsm(1, &SystemInfo::Si2(list(3, true)));
        assert_eq!(event(&out, "si2").map(|e| e.neighbour_count), Some(3));
    }

    #[test]
    fn a_new_gsm_cell_drops_the_old_blocks_and_repeats_are_quiet() {
        let mut join = SysInfoJoin::new();
        join.gsm(1, &SystemInfo::Si3(si3(1, 2, false, false)));
        join.gsm(1, &SystemInfo::Si2(list(4, false)));
        // Repeats of the same type 3 message give nothing, except every eighth.
        let mut sent = 0u32;
        for _ in 0..GSM_REPEATS_PER_PICTURE.saturating_mul(2) {
            let out = join.gsm(1, &SystemInfo::Si3(si3(1, 2, false, false)));
            if !out.is_empty() {
                sent = sent.saturating_add(1);
                assert_eq!(names(&out), ["si3", "si2"]);
            }
        }
        assert_eq!(sent, 2);
        // Another cell identity starts again: its type 2 is unknown until it arrives.
        let out = join.gsm(1, &SystemInfo::Si3(si3(9, 2, false, false)));
        assert_eq!(names(&out), ["si3"]);
        // Another SIM has its own cell.
        assert!(join.gsm(2, &SystemInfo::Si2(list(1, false))).is_empty());
    }
}
