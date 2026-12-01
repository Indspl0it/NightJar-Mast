//! Health snapshot to contract messages.
//!
//! The frozen `Health` message has fields for a part of the snapshot: uptime, transport, mask
//! set, ring fill, drops and modem state. The flags and the per-part states travel as
//! `PipelineHealth` bodies, one per pipeline part, so that the health screen and the blind-spot
//! detector see `diag_silent`.

use nj_proto::v1::pipeline_health::{Component, State};
use nj_proto::v1::{DiagFloodCounters, Health, PipelineHealth, diag_flood_counters};

use crate::aggregate::HealthSnapshot;
use crate::sample::{DiagFlood, MAX_FLOOD_SOURCES, ModemState, QdbMatch};

/// The `Health` message for `snapshot`. The IPC server adds the fields it owns (for example the
/// authentication rejects).
pub fn to_proto_health(snapshot: &HealthSnapshot) -> Health {
    let sample = &snapshot.sample;
    Health {
        uptime_ms: snapshot.uptime_ms,
        transports: sample.transport.iter().cloned().collect(),
        masks_applied: sample.masks_applied.clone().unwrap_or_default(),
        ring_fill_pct: sample.ring_fill_pct.map_or(0, u32::from),
        dropped_total: sample.ring_drops,
        remoteproc_state: sample.modem.as_str().to_owned(),
        diag_flood: sample.diag_flood.as_ref().map(flood_counters),
        unsupported_requests: sample.unsupported_requests.clone(),
        ..Health::default()
    }
}

/// The flood counters message for `flood`. At most [`MAX_FLOOD_SOURCES`] sources go in.
fn flood_counters(flood: &DiagFlood) -> DiagFloodCounters {
    DiagFloodCounters {
        frames_total: flood.frames_total,
        bytes_total: flood.bytes_total,
        peak_frames_per_s: flood.peak_frames_per_s,
        peak_bytes_per_s: flood.peak_bytes_per_s,
        open_burst_frames: flood.open_burst_frames,
        streams_opened: flood.streams_opened,
        top_sources: flood
            .top_sources
            .iter()
            .take(MAX_FLOOD_SOURCES)
            .map(|s| diag_flood_counters::Source {
                source_id: s.source_id,
                frames: s.frames,
                bytes: s.bytes,
            })
            .collect(),
    }
}

fn part(component: Component, state: State, detail: &str, elapsed_ns: i64) -> PipelineHealth {
    PipelineHealth {
        component: component.into(),
        component_id: String::new(),
        state: state.into(),
        detail_code: detail.to_owned(),
        since_elapsed_ns: elapsed_ns,
    }
}

/// One `PipelineHealth` per pipeline part that the bridge watches: the DIAG stream, the log
/// mask, the qdb and the ring buffer. `elapsed_ns` is the `CLOCK_BOOTTIME` time of the report.
///
/// An unknown value maps to `STATE_UNSPECIFIED` with the detail code `unknown`, never to OK.
pub fn pipeline_health(snapshot: &HealthSnapshot, elapsed_ns: i64) -> Vec<PipelineHealth> {
    let sample = &snapshot.sample;

    let diag = if sample.log_source_busy {
        (State::Disabled, "log_in_use_by_other_tool")
    } else if snapshot.diag_silent {
        (State::Silent, "diag_silent")
    } else {
        match sample.modem {
            ModemState::Running if sample.last_frame_at_ms.is_some() => (State::Ok, "frames"),
            ModemState::Running => (State::Unspecified, "no_frame_yet"),
            ModemState::Offline => (State::Down, "modem_offline"),
            ModemState::Crashed => (State::Down, "modem_crashed"),
            ModemState::Restarting => (State::Down, "modem_restarting"),
            ModemState::Unknown => (State::Unspecified, "unknown"),
        }
    };

    // The mask is the `diag_mdlog` cfg file, and the DIAG router keeps it. The bridge cannot read
    // it back, so the part says only whether a mask set was handed to the logger. Whether
    // frames come is the DIAG stream part.
    let mask = if sample.masks_applied.is_none() {
        (State::Disabled, "no_mask")
    } else {
        (State::Ok, "applied")
    };

    let qdb = match sample.qdb {
        QdbMatch::Matched => (State::Ok, "matched"),
        QdbMatch::Mismatched => (State::Degraded, "mismatched"),
        QdbMatch::Missing => (State::Down, "missing"),
        QdbMatch::Unknown => (State::Unspecified, "unknown"),
    };

    let ring = match sample.ring_fill_pct {
        None => (State::Unspecified, "unknown"),
        Some(_) if sample.ring_drops > 0 => (State::Degraded, "drops"),
        Some(_) => (State::Ok, "no_drops"),
    };

    vec![
        part(Component::DiagStream, diag.0, diag.1, elapsed_ns),
        part(Component::LogMask, mask.0, mask.1, elapsed_ns),
        part(Component::Qdb, qdb.0, qdb.1, elapsed_ns),
        part(Component::RingBuffer, ring.0, ring.1, elapsed_ns),
    ]
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::sample::HealthSample;

    fn snapshot(sample: HealthSample, diag_silent: bool) -> HealthSnapshot {
        HealthSnapshot {
            at_ms: 10_000,
            uptime_ms: 9_000,
            sample,
            frames_per_s: None,
            last_frame_age_ms: None,
            diag_silent,
        }
    }

    fn state_of(parts: &[PipelineHealth], component: Component) -> Option<(State, String)> {
        parts
            .iter()
            .find(|p| p.component == i32::from(component))
            .map(|p| (p.state(), p.detail_code.clone()))
    }

    #[test]
    fn another_tool_holding_the_logs_disables_the_diag_part() {
        let sample = HealthSample {
            modem: ModemState::Running,
            log_source_busy: true,
            ..HealthSample::default()
        };
        let parts = pipeline_health(&snapshot(sample, true), 1);
        assert_eq!(
            state_of(&parts, Component::DiagStream),
            Some((State::Disabled, "log_in_use_by_other_tool".to_owned()))
        );
    }

    #[test]
    fn health_message_carries_the_values_it_has_fields_for() {
        let sample = HealthSample {
            transport: Some("mdlog".to_owned()),
            masks_applied: Some("nightjar_default".to_owned()),
            ring_fill_pct: Some(30),
            ring_drops: 4,
            modem: ModemState::Running,
            ..HealthSample::default()
        };
        let health = to_proto_health(&snapshot(sample, false));
        assert_eq!(health.uptime_ms, 9_000);
        assert_eq!(health.transports, vec!["mdlog"]);
        assert_eq!(health.masks_applied, "nightjar_default");
        assert_eq!(health.ring_fill_pct, 30);
        assert_eq!(health.dropped_total, 4);
        assert_eq!(health.remoteproc_state, "running");
    }

    #[test]
    fn the_unsupported_requests_travel_in_the_health_message() {
        let none = to_proto_health(&snapshot(HealthSample::default(), false));
        assert!(none.unsupported_requests.is_empty());
        let sample = HealthSample {
            unsupported_requests: vec!["nas_subscription_bind".to_owned()],
            ..HealthSample::default()
        };
        let health = to_proto_health(&snapshot(sample, false));
        assert_eq!(health.unsupported_requests, vec!["nas_subscription_bind"]);
    }

    #[test]
    fn the_flood_counters_travel_in_the_health_message() {
        use crate::sample::FloodSource;

        let none = to_proto_health(&snapshot(HealthSample::default(), false));
        assert_eq!(none.diag_flood, None);

        let sample = HealthSample {
            diag_flood: Some(DiagFlood {
                frames_total: 90_000,
                bytes_total: 4_000_000,
                peak_frames_per_s: 410,
                peak_bytes_per_s: 21_000,
                open_burst_frames: 40_000,
                streams_opened: 2,
                top_sources: vec![
                    FloodSource {
                        source_id: 0x2_0053,
                        frames: 30_000,
                        bytes: 1_500_000,
                    },
                    FloodSource {
                        source_id: 21,
                        frames: 900,
                        bytes: 40_000,
                    },
                ],
            }),
            ..HealthSample::default()
        };
        let health = to_proto_health(&snapshot(sample, false));
        let Some(flood) = health.diag_flood else {
            panic!("no flood counters in the Health message");
        };
        assert_eq!(flood.frames_total, 90_000);
        assert_eq!(flood.bytes_total, 4_000_000);
        assert_eq!(flood.peak_frames_per_s, 410);
        assert_eq!(flood.peak_bytes_per_s, 21_000);
        assert_eq!(flood.open_burst_frames, 40_000);
        assert_eq!(flood.streams_opened, 2);
        let ids: Vec<(u32, u64, u64)> = flood
            .top_sources
            .iter()
            .map(|s| (s.source_id, s.frames, s.bytes))
            .collect();
        assert_eq!(ids, [(0x2_0053, 30_000, 1_500_000), (21, 900, 40_000)]);
    }

    #[test]
    fn at_most_sixteen_flood_sources_travel() {
        use crate::sample::FloodSource;

        let sample = HealthSample {
            diag_flood: Some(DiagFlood {
                top_sources: (0..40)
                    .map(|i| FloodSource {
                        source_id: i,
                        frames: 1,
                        bytes: 1,
                    })
                    .collect(),
                ..DiagFlood::default()
            }),
            ..HealthSample::default()
        };
        let health = to_proto_health(&snapshot(sample, false));
        assert_eq!(
            health.diag_flood.map(|f| f.top_sources.len()),
            Some(MAX_FLOOD_SOURCES)
        );
    }

    #[test]
    fn unknown_values_are_never_ok() {
        let parts = pipeline_health(&snapshot(HealthSample::default(), false), 5);
        assert_eq!(parts.len(), 4);
        for p in &parts {
            assert_ne!(p.state(), State::Ok, "{p:?}");
            assert_eq!(p.since_elapsed_ns, 5);
        }
        assert_eq!(
            state_of(&parts, Component::DiagStream),
            Some((State::Unspecified, "unknown".to_owned()))
        );
    }

    #[test]
    fn the_silent_flag_maps_to_the_silent_state_and_a_handed_mask_is_applied() {
        let sample = HealthSample {
            modem: ModemState::Running,
            masks_applied: Some("m".to_owned()),
            ..HealthSample::default()
        };
        let parts = pipeline_health(&snapshot(sample, true), 0);
        assert_eq!(
            state_of(&parts, Component::DiagStream),
            Some((State::Silent, "diag_silent".to_owned()))
        );
        assert_eq!(
            state_of(&parts, Component::LogMask),
            Some((State::Ok, "applied".to_owned()))
        );
        let none = pipeline_health(&snapshot(HealthSample::default(), false), 0);
        assert_eq!(
            state_of(&none, Component::LogMask),
            Some((State::Disabled, "no_mask".to_owned()))
        );
    }

    #[test]
    fn healthy_values_map_to_ok() {
        let sample = HealthSample {
            modem: ModemState::Running,
            last_frame_at_ms: Some(9_900),
            masks_applied: Some("m".to_owned()),
            qdb: QdbMatch::Matched,
            ring_fill_pct: Some(1),
            ..HealthSample::default()
        };
        let parts = pipeline_health(&snapshot(sample, false), 0);
        assert!(parts.iter().all(|p| p.state() == State::Ok), "{parts:?}");
    }
}
