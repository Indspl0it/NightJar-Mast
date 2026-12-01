//! Wiring of the sandbox start step.
//!
//! [`register`] adds one start step, `sandbox`. It runs once at daemon start, on the main thread,
//! before the sinks open and before the reader, decode and writer threads start, so those threads
//! inherit the reduced capability sets. A start step registered from a file that sorts before
//! this one runs first, and a thread it starts keeps its own sets.
//!
//! The step:
//!
//! * reads the SELinux context of the bridge and classifies it with the root provider table
//!   (data file in `nj-sandbox`). On the stock domain of Magisk, KernelSU or APatch no SELinux
//!   rule is needed: those domains may use every class, and the providers already let apps
//!   connect to the abstract app socket. On a custom domain the bridge applies no rule (it cannot
//!   know what that domain lacks) and logs a warning;
//! * drops every Linux capability that the bridge never needs (`nj_sandbox::caps::KEEP`);
//! * logs the final domain and the kept capabilities.
//!
//! Nothing here fails the start: a problem is logged and the bridge runs with what it has.

use log::{info, warn};
use nj_core::BridgeError;
use nj_health::global_board;
use nj_sandbox::caps;
use nj_sandbox::context::{self, DomainClass, ProviderTable};

use super::{Registry, SinkContext};

/// The name of the start step.
const STEP_NAME: &str = "sandbox";

/// Registers the sandbox start step.
pub(crate) fn register(registry: &mut Registry) {
    registry.add_start(STEP_NAME, start);
}

fn start(_ctx: &SinkContext) -> Result<(), BridgeError> {
    let table = ProviderTable::builtin();
    for problem in table.problems() {
        warn!("sandbox: provider table: {problem}");
    }
    let report = context::read_report(&table);
    info!("sandbox: {}", report.describe());
    if let Some(own) = &report.context {
        global_board().set_selinux_domain(&own.domain);
    }
    for problem in &report.problems {
        warn!("sandbox: {problem}");
    }
    if report.class == DomainClass::Custom {
        warn!(
            "sandbox: root runs in a custom SELinux domain; NightJar adds no rule for it, so \
             some reads or the app socket can be refused"
        );
    }
    let caps = caps::drop_unneeded();
    info!("sandbox: {}", caps.describe());
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_sandbox_step_is_accepted() {
        let mut registry = Registry::default();
        register(&mut registry);
        assert!(registry.errors().is_empty(), "{:?}", registry.errors());
        assert_eq!(registry.starts().len(), 1);
        assert_eq!(registry.starts().first().map(|s| s.name), Some(STEP_NAME));
    }
}
