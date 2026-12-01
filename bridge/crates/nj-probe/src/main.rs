//! `nightjar-mast-probe`: read-only porting probe.
//!
//! ```text
//! nightjar-mast-probe --out <file> [--ota-seconds <0..600>] [--no-modem]
//! ```
//!
//! Writes the probe report (a draft device profile with its evidence) as JSON to `<file>`,
//! through a temporary file and a rename, with mode 0600. Exit codes: 0 written, 1 the file
//! could not be written, 2 bad arguments, 3 stopped by SIGINT, SIGTERM or SIGHUP (the report
//! of the steps that ran is written).
//!
//! Stop the bridge before a probe run. The probe refuses the OTA sample while the bridge
//! process runs or the bridge socket is open. The sample needs a `diag_mdlog` session, which the
//! read-only probe cannot start: the report then says that the sample did not run.

use std::io::Write;
use std::path::{Path, PathBuf};
use std::process::ExitCode;

use nj_probe::collect::MAX_OTA_SECONDS;
use nj_probe::stop::stop_requested;
use nj_probe::{Modem, NoModem, ProbeOptions, RootFs, collect};

/// Most command-line arguments read.
const MAX_ARGS: usize = 16;

const USAGE: &str = "usage: nightjar-mast-probe --out <file> [--ota-seconds <0..600>] [--no-modem]";

#[derive(Debug, PartialEq, Eq)]
struct Args {
    out: PathBuf,
    options: ProbeOptions,
    no_modem: bool,
}

fn parse_args(args: &[String]) -> Result<Args, String> {
    if args.len() > MAX_ARGS {
        return Err("too many arguments".to_owned());
    }
    let mut out = None;
    let mut options = ProbeOptions::default();
    let mut no_modem = false;
    let mut it = args.iter();
    while let Some(arg) = it.next() {
        match arg.as_str() {
            "--out" => {
                let value = it.next().ok_or("--out needs a file")?;
                if value.is_empty() || value.starts_with("--") {
                    return Err("--out needs a file".to_owned());
                }
                out = Some(PathBuf::from(value));
            }
            "--ota-seconds" => {
                let value = it.next().ok_or("--ota-seconds needs a number")?;
                let seconds: u64 = value
                    .parse()
                    .map_err(|_| "--ota-seconds needs a number".to_owned())?;
                if seconds > MAX_OTA_SECONDS {
                    return Err(format!("--ota-seconds is at most {MAX_OTA_SECONDS}"));
                }
                options.ota_seconds = seconds;
            }
            "--no-modem" => no_modem = true,
            other => return Err(format!("unknown argument {other:?}")),
        }
    }
    let out = out.ok_or("--out is required")?;
    Ok(Args {
        out,
        options,
        no_modem,
    })
}

/// Writes `bytes` to `out` through `<out>.tmp`, flushed, then renamed.
fn write_report(out: &Path, bytes: &[u8]) -> std::io::Result<()> {
    let mut tmp_name = out.as_os_str().to_owned();
    tmp_name.push(".tmp");
    let tmp = PathBuf::from(tmp_name);
    let mut options = std::fs::OpenOptions::new();
    options.write(true).create(true).truncate(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.mode(0o600);
    }
    let mut file = options.open(&tmp)?;
    if let Err(e) = file.write_all(bytes).and_then(|()| file.sync_all()) {
        drop(file);
        let _ = std::fs::remove_file(&tmp);
        return Err(e);
    }
    drop(file);
    std::fs::rename(&tmp, out).inspect_err(|_| {
        let _ = std::fs::remove_file(&tmp);
    })
}

#[cfg(any(target_os = "linux", target_os = "android"))]
fn real_modem() -> Box<dyn Modem> {
    Box::new(nj_probe::qualcomm::QualcommModem::new())
}

#[cfg(not(any(target_os = "linux", target_os = "android")))]
fn real_modem() -> Box<dyn Modem> {
    Box::new(NoModem)
}

fn main() -> ExitCode {
    let raw: Vec<String> = std::env::args()
        .skip(1)
        .take(MAX_ARGS.saturating_add(1))
        .collect();
    let args = match parse_args(&raw) {
        Ok(args) => args,
        Err(e) => {
            eprintln!("nightjar-mast-probe: {e}\n{USAGE}");
            return ExitCode::from(2);
        }
    };
    // Install the handlers before the first modem request, so a signal still gives a report of
    // the steps that ran.
    #[cfg(unix)]
    if let Err(e) = nj_probe::stop::install_signal_handlers() {
        eprintln!("nightjar-mast-probe: cannot install the signal handlers: {e}");
        return ExitCode::from(1);
    }
    let mut modem: Box<dyn Modem> = if args.no_modem {
        Box::new(NoModem)
    } else {
        real_modem()
    };
    let report = collect(&RootFs::new("/"), modem.as_mut(), args.options);
    // Drop the modem first: it closes the DIAG channel before the report is written.
    drop(modem);
    let stopped = stop_requested();
    let json = match serde_json::to_vec_pretty(&report) {
        Ok(json) => json,
        Err(e) => {
            eprintln!("nightjar-mast-probe: report encode failed: {e}");
            return ExitCode::from(1);
        }
    };
    match write_report(&args.out, &json) {
        Ok(()) if stopped => ExitCode::from(3),
        Ok(()) => ExitCode::SUCCESS,
        Err(e) => {
            eprintln!(
                "nightjar-mast-probe: cannot write {}: {e}",
                args.out.display()
            );
            ExitCode::from(1)
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn args(list: &[&str]) -> Vec<String> {
        list.iter().map(|s| (*s).to_owned()).collect()
    }

    #[test]
    fn arguments_are_checked() {
        let ok = parse_args(&args(&[
            "--out",
            "/x.json",
            "--ota-seconds",
            "0",
            "--no-modem",
        ]));
        let ok = ok.unwrap();
        assert_eq!(ok.out, PathBuf::from("/x.json"));
        assert_eq!(ok.options.ota_seconds, 0);
        assert!(ok.no_modem);
        assert_eq!(
            parse_args(&args(&["--out", "a"]))
                .unwrap()
                .options
                .ota_seconds,
            60
        );
        for bad in [
            &[][..],
            &["--out"][..],
            &["--out", "--no-modem"][..],
            &["--out", "a", "--ota-seconds", "601"][..],
            &["--out", "a", "--ota-seconds", "-1"][..],
            &["--out", "a", "--write"][..],
        ] {
            assert!(parse_args(&args(bad)).is_err(), "{bad:?}");
        }
        let many = vec!["--no-modem"; MAX_ARGS.saturating_add(1)];
        assert!(parse_args(&args(&many)).is_err());
    }
}
