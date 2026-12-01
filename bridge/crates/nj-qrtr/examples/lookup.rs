//! Device smoke test for the QRTR name service client. Run it as root on the phone:
//!
//! ```text
//! lookup            # checks the DIAG command service and the modem services
//! lookup <service>  # prints the servers of one service (0 = every service)
//! ```
//!
//! Without an argument it runs two lookups and checks the facts of the reference phone:
//!
//! 1. `lookup(4097)`: DIAG MODEM:CMD (version 1, node 0, port 35) and DIAG MODEM:DCI_CMD
//!    (version 3, node 0, port 38). The version field tells the two apart, not the instance.
//! 2. `lookup(0)`: the modem node lists the services 2 (DMS), 3 (NAS), 11 (UIM), 21 (EFS) and
//!    36 (PDC).
//!
//! Exit codes: 0 every check passed, 1 a check failed, 2 a lookup failed, 3 bad arguments.
//! It only sends name service lookups. It sends nothing to a modem service.

#[cfg(any(target_os = "linux", target_os = "android"))]
mod device {
    use std::process::ExitCode;

    use nj_qrtr::{DEFAULT_LOOKUP_TIMEOUT, LookupResult, Server, lookup_service};

    /// The DIAG service number.
    const DIAG_SERVICE: u32 = 4097;

    /// The modem node.
    const MODEM_NODE: u32 = 0;

    /// The DIAG endpoints of the reference phone: name, version, port.
    const DIAG_ENDPOINTS: [(&str, u32, u32); 2] = [("MODEM:CMD", 1, 35), ("MODEM:DCI_CMD", 3, 38)];

    /// The modem services that every Qualcomm modem lists: name, service number.
    const MODEM_SERVICES: [(&str, u32); 5] = [
        ("DMS", 2),
        ("NAS", 3),
        ("UIM", 11),
        ("EFS", 21),
        ("PDC", 36),
    ];

    fn print_servers(title: &str, result: &LookupResult) {
        println!("{title}: {} servers", result.map.len());
        for s in result.map.servers() {
            println!(
                "  service {:5} version {:3} instance {:5} node {:3} port {}",
                s.service, s.version, s.instance, s.node, s.port
            );
        }
        let drops = result.drops.total();
        if drops > 0 {
            println!("  dropped datagrams and servers: {drops}");
        }
    }

    fn run_lookup(service: u32) -> Result<LookupResult, ExitCode> {
        lookup_service(service, DEFAULT_LOOKUP_TIMEOUT).map_err(|e| {
            eprintln!("lookup({service}) failed: {e}");
            ExitCode::from(2)
        })
    }

    /// Checks the DIAG endpoints. Returns the number of failed checks.
    fn check_diag(servers: &[Server]) -> u32 {
        let mut failed = 0u32;
        for (name, version, port) in DIAG_ENDPOINTS {
            let found = servers.iter().find(|s| {
                s.service == DIAG_SERVICE && s.version == version && s.node == MODEM_NODE
            });
            match found {
                Some(s) if s.port == port => {
                    println!("PASS DIAG {name}: version {version}, node 0, port {port}");
                }
                Some(s) => {
                    let actual = s.port;
                    println!("FAIL DIAG {name}: version {version} is on port {actual}, not {port}");
                    failed = failed.saturating_add(1);
                }
                None => {
                    println!("FAIL DIAG {name}: no server with version {version} on node 0");
                    failed = failed.saturating_add(1);
                }
            }
        }
        failed
    }

    /// Checks the modem services. Returns the number of failed checks.
    fn check_modem_services(servers: &[Server]) -> u32 {
        let mut failed = 0u32;
        for (name, service) in MODEM_SERVICES {
            let present = servers
                .iter()
                .any(|s| s.service == service && s.node == MODEM_NODE);
            if present {
                println!("PASS service {service} ({name}) on node 0");
            } else {
                println!("FAIL service {service} ({name}) is missing on node 0");
                failed = failed.saturating_add(1);
            }
        }
        failed
    }

    pub fn main() -> ExitCode {
        let args: Vec<String> = std::env::args().skip(1).take(2).collect();
        match args.as_slice() {
            [] => {}
            [one] => {
                let Ok(service) = one.parse::<u32>() else {
                    eprintln!("usage: lookup [<service number>]");
                    return ExitCode::from(3);
                };
                return match run_lookup(service) {
                    Ok(result) => {
                        print_servers(&format!("lookup({service})"), &result);
                        ExitCode::SUCCESS
                    }
                    Err(code) => code,
                };
            }
            _ => {
                eprintln!("usage: lookup [<service number>]");
                return ExitCode::from(3);
            }
        }

        let diag = match run_lookup(DIAG_SERVICE) {
            Ok(result) => result,
            Err(code) => return code,
        };
        print_servers("lookup(4097)", &diag);
        let all = match run_lookup(0) {
            Ok(result) => result,
            Err(code) => return code,
        };
        print_servers("lookup(0)", &all);

        let failed =
            check_diag(diag.map.servers()).saturating_add(check_modem_services(all.map.servers()));
        if failed == 0 {
            println!("all checks passed");
            ExitCode::SUCCESS
        } else {
            println!("{failed} checks failed");
            ExitCode::from(1)
        }
    }
}

#[cfg(any(target_os = "linux", target_os = "android"))]
fn main() -> std::process::ExitCode {
    device::main()
}

#[cfg(not(any(target_os = "linux", target_os = "android")))]
fn main() -> std::process::ExitCode {
    eprintln!("lookup needs AF_QIPCRTR: run it on a Linux or Android device");
    std::process::ExitCode::from(2)
}
