//! Joins decoded system information blocks to the cell that sent them, and states what the cell
//! does not send.
//!
//! The neighbour blocks of a cell carry no identity of their own. On LTE this module keeps, per
//! SIM, the cells that the SIB1 messages named, and gives every later block of the same channel
//! and physical cell ID the full cell key of that cell. On GSM the log gives no channel, so the
//! blocks go out without a cell (see below). The detectors that read neighbour lists compare the
//! key with the serving cell that the framework reports.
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
//! The header of the log packet has no channel number, and the same log code carries the
//! messages of the serving cell and of the neighbour cells. A phone in idle mode reads type 2,
//! 2bis, 2ter and 2quater on its serving cell only, when it camps there. It reads type 3 on the
//! serving cell and also on its strongest neighbours, to rank them for reselection. So a type 3
//! message does not tell which cell serves the phone, and the module never joins a type 2 block
//! to a type 3 message.
//!
//! - A record of type 2, 2bis, 2ter or 2quater has no cell. It belongs to the serving cell of
//!   the SIM at the time of the message. The detector takes the identity of that cell from the
//!   framework and joins the blocks to the type 3 message of that cell.
//! - The type 2 and type 2bis records give the number of ARFCNs of their list. Their
//!   `chain_complete` is false when the extension indication says that the list is only a part
//!   of the BA list.
//! - Type 2quater counts as a neighbour list by its presence alone.
//! - A type 3 record has the cell that it names. Its `chain_complete` is true when the message
//!   announces no type 2ter and no type 2quater, so the type 2 lists are all the lists of that
//!   cell. It is false when the message announces one of them.
//!
//! A message equal to the last message of its type gives no record, except every
//! [`GSM_REPEATS_PER_PICTURE`]th repeat. A type 3 message gives a record again after a record of
//! a type 2 block, and a type 2 block gives a record again after a type 3 message that names
//! another cell than the type 3 message before it. A camp on a new cell reads the blocks again,
//! so each camp gives its records, also when the new cell sends the same lists as the old one.

use std::collections::{BTreeMap, HashMap};

use nj_proto::v1::{CellKey, SystemInfoObserved};

use crate::gsm_rr::{FrequencyList, Si3, SystemInfo};
use crate::lte_rrc::{Sib1, SystemInformation};
use crate::normalize::{plmn_text, wire};

/// The most LTE cells that the join keeps for one SIM.
pub const MAX_LTE_CELLS: usize = 8;

/// Every this many identical GSM messages of one type, the record is sent again.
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

/// The last GSM message of one type, and when it was last sent as a record.
#[derive(Debug, Clone, Copy)]
struct Held<T> {
    value: Option<T>,
    /// The type 3 count ([`GsmSim::cells_named`]) when the record was last sent.
    cells_named: u32,
    repeats: u32,
}

impl<T> Default for Held<T> {
    fn default() -> Self {
        Self {
            value: None,
            cells_named: 0,
            repeats: 0,
        }
    }
}

impl<T: Copy + PartialEq> Held<T> {
    /// Takes `value` and returns true when it must go out as a record: it is new, a type 3
    /// message named another cell since the last record, or it is the
    /// [`GSM_REPEATS_PER_PICTURE`]th repeat.
    fn take(&mut self, value: T, cells_named: u32) -> bool {
        if self.value == Some(value) && self.cells_named == cells_named {
            self.repeats = self.repeats.saturating_add(1);
            return self.repeats.checked_rem(GSM_REPEATS_PER_PICTURE) == Some(0);
        }
        *self = Self {
            value: Some(value),
            cells_named,
            repeats: 0,
        };
        true
    }
}

/// The last type 3 message of a SIM: the cell it names and whether it announces more blocks.
#[derive(Debug, Clone, PartialEq, Eq)]
struct LastSi3 {
    key: CellKey,
    announces_more: bool,
}

/// The GSM messages of one SIM. Nothing here names the serving cell: see the module text.
#[derive(Debug, Clone, Default)]
struct GsmSim {
    si3: Option<LastSi3>,
    si3_repeats: u32,
    /// True when a record of a type 2 block went out after the last type 3 record.
    block_since_si3: bool,
    /// Counts the type 3 messages that named another cell than the type 3 message before.
    cells_named: u32,
    si2: Held<FrequencyList>,
    si2bis: Held<FrequencyList>,
    si2ter: Held<FrequencyList>,
    si2quater: Held<()>,
}

/// A record of a type 2 block. It has no cell: the block belongs to the serving cell.
fn gsm_block_event(block: &str, count: usize, complete: bool) -> SystemInfoObserved {
    SystemInfoObserved {
        sib: block.to_owned(),
        cell: None,
        neighbour_count: to_i32(count),
        chain_complete: Some(complete),
        ..Default::default()
    }
}

/// The join state of one OTA normalizer.
#[derive(Debug, Clone, Default)]
pub struct SysInfoJoin {
    lte: HashMap<u8, Vec<LteCell>>,
    gsm: HashMap<u8, GsmSim>,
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
        let state = self.gsm.entry(sim).or_default();
        match info {
            SystemInfo::Si3(si3) => gsm_si3(state, si3),
            other => gsm_block(state, other),
        }
    }
}

/// Takes a type 3 message: the cell that it names, of the serving cell or of a neighbour.
fn gsm_si3(state: &mut GsmSim, si3: &Si3) -> Vec<SystemInfoObserved> {
    let (mcc, mnc) = plmn_text(Some(&si3.plmn));
    let now = LastSi3 {
        key: CellKey {
            net_type: wire::net::GSM,
            mcc,
            mnc,
            tac_or_lac: u32::from(si3.lac),
            cell_id: u64::from(si3.cell_id),
            ..Default::default()
        },
        announces_more: si3.si2ter_indicator || si3.si2quater_indicator,
    };
    if state.si3.as_ref() == Some(&now) {
        state.si3_repeats = state.si3_repeats.saturating_add(1);
        let due = state.block_since_si3
            || state.si3_repeats.checked_rem(GSM_REPEATS_PER_PICTURE) == Some(0);
        if !due {
            return Vec::new();
        }
    } else {
        if state.si3.as_ref().is_none_or(|last| last.key != now.key) {
            state.cells_named = state.cells_named.wrapping_add(1);
        }
        state.si3_repeats = 0;
        state.si3 = Some(now.clone());
    }
    state.block_since_si3 = false;
    vec![SystemInfoObserved {
        sib: "si3".to_owned(),
        cell: Some(now.key),
        chain_complete: Some(!now.announces_more),
        ..Default::default()
    }]
}

/// Takes a type 2, 2bis, 2ter or 2quater message of the serving cell.
fn gsm_block(state: &mut GsmSim, info: &SystemInfo) -> Vec<SystemInfoObserved> {
    let named = state.cells_named;
    let event = match info {
        SystemInfo::Si2(list) => state
            .si2
            .take(*list, named)
            .then(|| gsm_block_event("si2", list.arfcns, !list.part_of_ba)),
        SystemInfo::Si2bis(list) => state
            .si2bis
            .take(*list, named)
            .then(|| gsm_block_event("si2bis", list.arfcns, !list.part_of_ba)),
        SystemInfo::Si2ter(list) => state
            .si2ter
            .take(*list, named)
            .then(|| gsm_block_event("si2ter", list.arfcns, true)),
        // The presence is the only fact: the rest octets are not read. The count of 1 says that
        // the message is there, not how many neighbours it names.
        SystemInfo::Si2quater => state
            .si2quater
            .take((), named)
            .then(|| gsm_block_event("si2quater", 1, true)),
        SystemInfo::Si3(_) => None,
    };
    if event.is_some() {
        state.block_since_si3 = true;
    }
    event.into_iter().collect()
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

    /// The block name, the neighbour count, the chain flag and whether the record has a cell.
    fn gsm_records(out: &[SystemInfoObserved]) -> Vec<(&str, i32, Option<bool>, bool)> {
        out.iter()
            .map(|e| {
                (
                    e.sib.as_str(),
                    e.neighbour_count,
                    e.chain_complete,
                    e.cell.is_some(),
                )
            })
            .collect()
    }

    fn count_sent(join: &mut SysInfoJoin, info: &SystemInfo, times: u32) -> u32 {
        let mut sent = 0u32;
        for _ in 0..times {
            if !join.gsm(1, info).is_empty() {
                sent = sent.saturating_add(1);
            }
        }
        sent
    }

    #[test]
    fn gsm_blocks_have_no_cell_and_need_no_type_3_message() {
        let mut join = SysInfoJoin::new();
        // A type 2 block before any type 3 message gives its record: it is of the serving cell.
        let out = join.gsm(1, &SystemInfo::Si2(list(0, false)));
        assert_eq!(gsm_records(&out), [("si2", 0, Some(true), false)]);
        // The extension indication says that the list is only a part of the BA list.
        let out = join.gsm(1, &SystemInfo::Si2bis(list(0, true)));
        assert_eq!(gsm_records(&out), [("si2bis", 0, Some(false), false)]);
        let out = join.gsm(1, &SystemInfo::Si2ter(list(2, false)));
        assert_eq!(gsm_records(&out), [("si2ter", 2, Some(true), false)]);
        let out = join.gsm(1, &SystemInfo::Si2quater);
        assert_eq!(gsm_records(&out), [("si2quater", 1, Some(true), false)]);
        // A list with ARFCNs gives its count, whatever its extension indication says.
        let out = join.gsm(1, &SystemInfo::Si2(list(3, true)));
        assert_eq!(gsm_records(&out), [("si2", 3, Some(false), false)]);
        // Another SIM has its own messages.
        let out = join.gsm(2, &SystemInfo::Si2(list(3, true)));
        assert_eq!(gsm_records(&out), [("si2", 3, Some(false), false)]);
    }

    #[test]
    fn a_type_3_record_names_its_cell_and_says_whether_it_announces_more() {
        let mut join = SysInfoJoin::new();
        let out = join.gsm(1, &SystemInfo::Si3(si3(1, 2, false, false)));
        assert_eq!(gsm_records(&out), [("si3", 0, Some(true), true)]);
        let key = out.first().and_then(|e| e.cell.clone()).unwrap_or_default();
        assert_eq!(
            (key.net_type, key.mcc.as_str(), key.mnc.as_str()),
            (wire::net::GSM, "001", "01")
        );
        assert_eq!((key.tac_or_lac, key.cell_id), (2, 1));
        // The log gives no channel number.
        assert_eq!((key.pci, key.arfcn), (None, None));
        // A type 2ter or a type 2quater announced: the type 2 lists are not all the lists.
        let out = join.gsm(1, &SystemInfo::Si3(si3(1, 2, true, false)));
        assert_eq!(gsm_records(&out), [("si3", 0, Some(false), true)]);
        let mut other = SysInfoJoin::new();
        let out = other.gsm(1, &SystemInfo::Si3(si3(1, 2, false, true)));
        assert_eq!(gsm_records(&out), [("si3", 0, Some(false), true)]);
    }

    #[test]
    fn a_neighbour_type_3_message_never_touches_the_serving_blocks() {
        let mut join = SysInfoJoin::new();
        join.gsm(1, &SystemInfo::Si3(si3(1, 2, false, false)));
        join.gsm(1, &SystemInfo::Si2(list(0, false)));
        // The phone reads the type 3 messages of two neighbours. Each gives its own record
        // only: no type 2 record goes out again and none is dropped.
        for cell in [9u16, 10] {
            let out = join.gsm(1, &SystemInfo::Si3(si3(cell, 3, true, true)));
            assert_eq!(gsm_records(&out), [("si3", 0, Some(false), true)]);
        }
        // The next camp reads the type 2 block again: it gives a record, also with the same list.
        let out = join.gsm(1, &SystemInfo::Si2(list(0, false)));
        assert_eq!(gsm_records(&out), [("si2", 0, Some(true), false)]);
    }

    #[test]
    fn repeats_are_quiet_and_each_camp_gives_its_records() {
        let mut join = SysInfoJoin::new();
        let serving = SystemInfo::Si3(si3(1, 2, false, false));
        let si2 = SystemInfo::Si2(list(4, false));
        join.gsm(1, &serving);
        join.gsm(1, &si2);
        // The first type 3 message after a type 2 record goes out: the camp read of the cell.
        assert_eq!(names(&join.gsm(1, &serving)), ["si3"]);
        // Then repeats give nothing, except every eighth.
        let times = GSM_REPEATS_PER_PICTURE.saturating_mul(2);
        assert_eq!(count_sent(&mut join, &serving, times), 2);
        // The same for a type 2 block while no type 3 message names another cell.
        assert_eq!(count_sent(&mut join, &si2, times), 2);
        // A camp on another cell that sends the same list: both messages go out.
        let next = SystemInfo::Si3(si3(9, 2, false, false));
        assert_eq!(names(&join.gsm(1, &next)), ["si3"]);
        assert_eq!(names(&join.gsm(1, &si2)), ["si2"]);
        assert_eq!(names(&join.gsm(1, &next)), ["si3"]);
    }
}
