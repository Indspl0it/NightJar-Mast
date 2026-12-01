//! Command line parsing and the `version` text.
//!
//! The parser is strict: an unknown word, a repeated option or a missing value is an error, so a
//! typing mistake in a root start script never starts the daemon with a surprise setting.

use std::ffi::OsString;
use std::fmt;
use std::path::PathBuf;

/// The root state directory of the bridge.
pub const DEFAULT_STATE_DIR: &str = "/data/adb/nightjar-mast";

// The IPC server crate (nj-ipc) does not export the API level range yet. When it does, these
// two constants move there and this file uses them.

/// The lowest IPC API level that this bridge accepts in `Hello`.
pub const IPC_API_LEVEL_MIN: u32 = 1;

/// The highest IPC API level that this bridge accepts in `Hello`.
pub const IPC_API_LEVEL_MAX: u32 = 1;

/// The longest part of a bad argument that an error message repeats.
const MAX_ECHO_CHARS: usize = 64;

/// What the bridge must do.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Command {
    /// Run the daemon until a shutdown request.
    Daemon {
        /// Stop the daemon when standard input reaches its end, for example when the process
        /// that started the bridge exits.
        stop_on_stdin_eof: bool,
    },
    /// Restore every change from the mutation log.
    RestoreAll,
    /// Print the version text.
    Version,
    /// Print the usage text.
    Help,
}

impl Command {
    /// The command word.
    pub fn word(&self) -> &'static str {
        match self {
            Self::Daemon { .. } => "daemon",
            Self::RestoreAll => "restore-all",
            Self::Version => "version",
            Self::Help => "help",
        }
    }
}

/// The install level that started the daemon.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum Level {
    /// Started by the app through `su` (level 1). The default.
    #[default]
    L1,
    /// Started by the boot module (level 2).
    L2,
}

impl Level {
    /// The command line word of the level.
    pub fn word(self) -> &'static str {
        match self {
            Self::L1 => "l1",
            Self::L2 => "l2",
        }
    }
}

/// The lowest Android app UID. Lower UIDs belong to the system.
pub const FIRST_APP_UID: u32 = 10_000;

/// Daemon options. They are valid only with the `daemon` command.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct DaemonOptions {
    /// The install level that started the daemon.
    pub level: Level,
    /// Started at boot, before the first unlock. Valid only with level 2.
    pub boot: bool,
    /// The UID of the app that may connect, when the starter knows it.
    pub app_uid: Option<u32>,
}

/// A parsed command line.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Invocation {
    /// The command.
    pub command: Command,
    /// The daemon options. They keep their defaults for every other command.
    pub daemon: DaemonOptions,
    /// The bridge state directory. Always an absolute path.
    pub state_dir: PathBuf,
    /// Log debug messages too.
    pub verbose: bool,
}

/// A command line error. The bridge prints it with the usage text and exits with code 2.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum CliError {
    /// No command word was given.
    NoCommand,
    /// The command word is not known.
    UnknownCommand(String),
    /// The option is not known.
    UnknownOption(String),
    /// More than one command word was given.
    TwoCommands {
        /// The first command word.
        first: &'static str,
        /// The second word.
        second: String,
    },
    /// The option was given more than one time.
    RepeatedOption(&'static str),
    /// The option needs a value and has none.
    MissingValue(&'static str),
    /// The option value is empty.
    EmptyValue(&'static str),
    /// The state directory is not an absolute path.
    RelativeStateDir,
    /// An argument that must be text is not valid UTF-8.
    NotUtf8,
    /// The option value is not one of the accepted values.
    BadValue {
        /// The option.
        option: &'static str,
        /// The start of the value.
        value: String,
    },
    /// `--boot` was given without `--level l2`.
    BootNeedsLevel2,
    /// The option is valid only with another command.
    OptionNotForCommand {
        /// The option.
        option: &'static str,
        /// The command that accepts it.
        needs: &'static str,
    },
}

impl fmt::Display for CliError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::NoCommand => write!(f, "no command given"),
            Self::UnknownCommand(word) => write!(f, "unknown command: {word}"),
            Self::UnknownOption(word) => write!(f, "unknown option: {word}"),
            Self::TwoCommands { first, second } => {
                write!(f, "only one command is allowed: {first} and {second}")
            }
            Self::RepeatedOption(option) => write!(f, "option {option} is given more than once"),
            Self::MissingValue(option) => write!(f, "option {option} needs a value"),
            Self::EmptyValue(option) => write!(f, "option {option} has an empty value"),
            Self::RelativeStateDir => write!(f, "option --state-dir needs an absolute path"),
            Self::BadValue { option, value } => {
                write!(f, "option {option} does not accept {value}")
            }
            Self::BootNeedsLevel2 => write!(f, "option --boot needs --level l2"),
            Self::NotUtf8 => write!(f, "an argument is not valid UTF-8"),
            Self::OptionNotForCommand { option, needs } => {
                write!(f, "option {option} is valid only with the {needs} command")
            }
        }
    }
}

impl std::error::Error for CliError {}

/// Parses the arguments after the program name.
pub fn parse<I>(args: I) -> Result<Invocation, CliError>
where
    I: IntoIterator<Item = OsString>,
{
    let mut args = args.into_iter();
    let mut command: Option<Command> = None;
    let mut state_dir: Option<PathBuf> = None;
    let mut verbose = false;
    let mut stop_on_stdin_eof = false;
    let mut level: Option<Level> = None;
    let mut boot = false;
    let mut app_uid: Option<u32> = None;
    // The first daemon option seen, for the error when the command is not daemon.
    let mut daemon_option: Option<&'static str> = None;

    while let Some(raw) = args.next() {
        // The state directory value may be any path, so it is read before the UTF-8 check.
        if raw == "--state-dir" {
            let value = args.next().ok_or(CliError::MissingValue("--state-dir"))?;
            set_state_dir(&mut state_dir, value)?;
            continue;
        }
        if let Some(value) = strip_os_prefix(&raw, "--state-dir=") {
            set_state_dir(&mut state_dir, value)?;
            continue;
        }

        let word = raw.to_str().ok_or(CliError::NotUtf8)?;
        match word {
            "-h" | "--help" | "help" => {
                return Ok(Invocation {
                    command: Command::Help,
                    daemon: DaemonOptions::default(),
                    state_dir: state_dir.unwrap_or_else(|| PathBuf::from(DEFAULT_STATE_DIR)),
                    verbose,
                });
            }
            "-V" | "--version" | "version" => set_command(&mut command, Command::Version, word)?,
            "daemon" => set_command(
                &mut command,
                Command::Daemon {
                    stop_on_stdin_eof: false,
                },
                word,
            )?,
            "restore-all" => set_command(&mut command, Command::RestoreAll, word)?,
            "-v" | "--verbose" => {
                if verbose {
                    return Err(CliError::RepeatedOption("--verbose"));
                }
                verbose = true;
            }
            "--stop-on-stdin-eof" => {
                if stop_on_stdin_eof {
                    return Err(CliError::RepeatedOption("--stop-on-stdin-eof"));
                }
                stop_on_stdin_eof = true;
                daemon_option.get_or_insert("--stop-on-stdin-eof");
            }
            "--boot" => {
                if boot {
                    return Err(CliError::RepeatedOption("--boot"));
                }
                boot = true;
                daemon_option.get_or_insert("--boot");
            }
            "--level" => {
                let value = next_utf8(&mut args, "--level")?;
                set_level(&mut level, &value)?;
                daemon_option.get_or_insert("--level");
            }
            "--app-uid" => {
                let value = next_utf8(&mut args, "--app-uid")?;
                set_app_uid(&mut app_uid, &value)?;
                daemon_option.get_or_insert("--app-uid");
            }
            other if other.starts_with("--level=") => {
                set_level(&mut level, other.get("--level=".len()..).unwrap_or(""))?;
                daemon_option.get_or_insert("--level");
            }
            other if other.starts_with("--app-uid=") => {
                set_app_uid(&mut app_uid, other.get("--app-uid=".len()..).unwrap_or(""))?;
                daemon_option.get_or_insert("--app-uid");
            }
            other if other.starts_with('-') => {
                return Err(CliError::UnknownOption(echo(other)));
            }
            other => return Err(CliError::UnknownCommand(echo(other))),
        }
    }

    let command = match command {
        None => return Err(CliError::NoCommand),
        Some(Command::Daemon { .. }) => Command::Daemon { stop_on_stdin_eof },
        Some(other) => {
            if let Some(option) = daemon_option {
                return Err(CliError::OptionNotForCommand {
                    option,
                    needs: "daemon",
                });
            }
            other
        }
    };
    let level = level.unwrap_or_default();
    if boot && level != Level::L2 {
        return Err(CliError::BootNeedsLevel2);
    }
    Ok(Invocation {
        command,
        daemon: DaemonOptions {
            level,
            boot,
            app_uid,
        },
        state_dir: state_dir.unwrap_or_else(|| PathBuf::from(DEFAULT_STATE_DIR)),
        verbose,
    })
}

fn set_command(slot: &mut Option<Command>, command: Command, word: &str) -> Result<(), CliError> {
    match slot {
        Some(first) => Err(CliError::TwoCommands {
            first: first.word(),
            second: echo(word),
        }),
        None => {
            *slot = Some(command);
            Ok(())
        }
    }
}

/// The next argument as text, for an option that needs a value.
fn next_utf8<I>(args: &mut I, option: &'static str) -> Result<String, CliError>
where
    I: Iterator<Item = OsString>,
{
    let raw = args.next().ok_or(CliError::MissingValue(option))?;
    raw.into_string().map_err(|_| CliError::NotUtf8)
}

fn set_level(slot: &mut Option<Level>, value: &str) -> Result<(), CliError> {
    if slot.is_some() {
        return Err(CliError::RepeatedOption("--level"));
    }
    let level = match value {
        "" => return Err(CliError::EmptyValue("--level")),
        "l1" => Level::L1,
        "l2" => Level::L2,
        other => {
            return Err(CliError::BadValue {
                option: "--level",
                value: echo(other),
            });
        }
    };
    *slot = Some(level);
    Ok(())
}

fn set_app_uid(slot: &mut Option<u32>, value: &str) -> Result<(), CliError> {
    if slot.is_some() {
        return Err(CliError::RepeatedOption("--app-uid"));
    }
    if value.is_empty() {
        return Err(CliError::EmptyValue("--app-uid"));
    }
    let bad = || CliError::BadValue {
        option: "--app-uid",
        value: echo(value),
    };
    if !value.bytes().all(|b| b.is_ascii_digit()) {
        return Err(bad());
    }
    let uid: u32 = value.parse().map_err(|_| bad())?;
    if uid < FIRST_APP_UID {
        return Err(bad());
    }
    *slot = Some(uid);
    Ok(())
}

fn set_state_dir(slot: &mut Option<PathBuf>, value: OsString) -> Result<(), CliError> {
    if slot.is_some() {
        return Err(CliError::RepeatedOption("--state-dir"));
    }
    if value.is_empty() {
        return Err(CliError::EmptyValue("--state-dir"));
    }
    let path = PathBuf::from(value);
    if !path.is_absolute() {
        return Err(CliError::RelativeStateDir);
    }
    *slot = Some(path);
    Ok(())
}

/// Returns the rest of `raw` after `prefix`, also when the rest is not UTF-8.
fn strip_os_prefix(raw: &OsString, prefix: &str) -> Option<OsString> {
    use std::os::unix::ffi::{OsStrExt, OsStringExt};
    raw.as_bytes()
        .strip_prefix(prefix.as_bytes())
        .map(|rest| OsString::from_vec(rest.to_vec()))
}

/// Keeps the start of a bad argument for an error message.
fn echo(word: &str) -> String {
    word.chars().take(MAX_ECHO_CHARS).collect()
}

/// The text that `version` and `--version` print: crate version, git hash, the accepted IPC
/// API level range and the build profile, one item per line.
pub fn version_text() -> String {
    format!(
        "nightjar-mast-bridge {}\ngit {}\nipc-api-level {}-{}\nprofile {}\n",
        env!("CARGO_PKG_VERSION"),
        env!("NJ_GIT_HASH"),
        IPC_API_LEVEL_MIN,
        IPC_API_LEVEL_MAX,
        env!("NJ_BUILD_PROFILE"),
    )
}

/// The text that `help` prints.
pub fn usage_text() -> String {
    format!(
        "Usage: nightjar-mast-bridge [options] <command>\n\
         \n\
         Commands:\n\
         \x20 daemon        Run the bridge daemon.\n\
         \x20 restore-all   Restore all changes from the mutation log.\n\
         \x20 version       Show the version.\n\
         \n\
         Options:\n\
         \x20 --state-dir <path>    Use this absolute state directory.\n\
         \x20                       The default is {DEFAULT_STATE_DIR}.\n\
         \x20 --stop-on-stdin-eof   Stop the daemon when standard input closes. Only for daemon.\n\
         \x20 --level <l1|l2>       The install level that started the daemon. Default: l1.\n\
         \x20 --boot                Started at boot, before the first unlock. Needs --level l2.\n\
         \x20 --app-uid <uid>       The UID of the app that may connect (10000 or more).\n\
         \x20 -v, --verbose         Log debug messages.\n\
         \x20 -h, --help            Show this help.\n"
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    fn args(words: &[&str]) -> Vec<OsString> {
        words.iter().map(OsString::from).collect()
    }

    fn parse_words(words: &[&str]) -> Result<Invocation, CliError> {
        parse(args(words))
    }

    #[test]
    fn each_subcommand_parses() {
        assert_eq!(
            parse_words(&["daemon"]).unwrap().command,
            Command::Daemon {
                stop_on_stdin_eof: false
            }
        );
        assert_eq!(
            parse_words(&["restore-all"]).unwrap().command,
            Command::RestoreAll
        );
        assert_eq!(parse_words(&["version"]).unwrap().command, Command::Version);
    }

    #[test]
    fn version_flags_select_the_version_command() {
        assert_eq!(
            parse_words(&["--version"]).unwrap().command,
            Command::Version
        );
        assert_eq!(parse_words(&["-V"]).unwrap().command, Command::Version);
    }

    #[test]
    fn defaults_apply_when_no_option_is_given() {
        let inv = parse_words(&["daemon"]).unwrap();
        assert_eq!(inv.state_dir, PathBuf::from(DEFAULT_STATE_DIR));
        assert!(!inv.verbose);
    }

    #[test]
    fn options_may_come_before_or_after_the_command() {
        let before = parse_words(&["--state-dir", "/data/x", "-v", "daemon"]).unwrap();
        let after = parse_words(&["daemon", "--verbose", "--state-dir=/data/x"]).unwrap();
        assert_eq!(before, after);
        assert_eq!(before.state_dir, PathBuf::from("/data/x"));
        assert!(before.verbose);
    }

    #[test]
    fn stop_on_stdin_eof_is_only_for_the_daemon() {
        assert_eq!(
            parse_words(&["--stop-on-stdin-eof", "daemon"])
                .unwrap()
                .command,
            Command::Daemon {
                stop_on_stdin_eof: true
            }
        );
        assert_eq!(
            parse_words(&["restore-all", "--stop-on-stdin-eof"]),
            Err(CliError::OptionNotForCommand {
                option: "--stop-on-stdin-eof",
                needs: "daemon"
            })
        );
    }

    #[test]
    fn daemon_options_parse_in_both_forms() {
        let inv = parse_words(&["daemon", "--app-uid", "10123", "--level", "l1"]).unwrap();
        assert_eq!(
            inv.daemon,
            DaemonOptions {
                level: Level::L1,
                boot: false,
                app_uid: Some(10_123)
            }
        );
        let boot = parse_words(&["--level=l2", "--boot", "daemon", "--app-uid=10123"]).unwrap();
        assert_eq!(boot.daemon.level, Level::L2);
        assert!(boot.daemon.boot);
        assert_eq!(boot.daemon.app_uid, Some(10_123));
        assert_eq!(
            parse_words(&["daemon"]).unwrap().daemon,
            DaemonOptions::default()
        );
        assert_eq!(Level::default().word(), "l1");
    }

    #[test]
    fn daemon_option_values_are_checked() {
        assert_eq!(
            parse_words(&["daemon", "--level", "l3"]),
            Err(CliError::BadValue {
                option: "--level",
                value: "l3".to_owned()
            })
        );
        assert_eq!(
            parse_words(&["daemon", "--level="]),
            Err(CliError::EmptyValue("--level"))
        );
        assert_eq!(
            parse_words(&["daemon", "--level"]),
            Err(CliError::MissingValue("--level"))
        );
        for bad in ["9999", "-1", "+10123", "10a23", "99999999999"] {
            assert!(
                matches!(
                    parse_words(&["daemon", "--app-uid", bad]),
                    Err(CliError::BadValue {
                        option: "--app-uid",
                        ..
                    })
                ),
                "{bad} accepted"
            );
        }
        assert_eq!(
            parse_words(&["daemon", "--app-uid="]),
            Err(CliError::EmptyValue("--app-uid"))
        );
        assert_eq!(
            parse_words(&["daemon", "--app-uid", "10123", "--app-uid", "10124"]),
            Err(CliError::RepeatedOption("--app-uid"))
        );
        assert_eq!(
            parse_words(&["daemon", "--level", "l1", "--level=l2"]),
            Err(CliError::RepeatedOption("--level"))
        );
        assert_eq!(
            parse_words(&["daemon", "--boot", "--boot", "--level", "l2"]),
            Err(CliError::RepeatedOption("--boot"))
        );
    }

    #[test]
    fn boot_needs_level_2() {
        assert_eq!(
            parse_words(&["daemon", "--boot"]),
            Err(CliError::BootNeedsLevel2)
        );
        assert_eq!(
            parse_words(&["daemon", "--boot", "--level", "l1"]),
            Err(CliError::BootNeedsLevel2)
        );
    }

    #[test]
    fn daemon_options_are_only_for_the_daemon() {
        for words in [
            &["restore-all", "--level", "l2"][..],
            &["restore-all", "--boot"][..],
            &["version", "--app-uid", "10123"][..],
        ] {
            assert!(
                matches!(
                    parse_words(words),
                    Err(CliError::OptionNotForCommand {
                        needs: "daemon",
                        ..
                    })
                ),
                "{words:?} accepted"
            );
        }
    }

    #[test]
    fn empty_command_line_is_an_error() {
        assert_eq!(parse_words(&[]), Err(CliError::NoCommand));
        assert_eq!(parse_words(&["-v"]), Err(CliError::NoCommand));
    }

    #[test]
    fn unknown_words_are_errors() {
        assert_eq!(
            parse_words(&["start"]),
            Err(CliError::UnknownCommand("start".to_owned()))
        );
        assert_eq!(
            parse_words(&["daemon", "--fast"]),
            Err(CliError::UnknownOption("--fast".to_owned()))
        );
        assert_eq!(
            parse_words(&["daemon", "--"]),
            Err(CliError::UnknownOption("--".to_owned()))
        );
    }

    #[test]
    fn two_commands_are_an_error() {
        assert_eq!(
            parse_words(&["daemon", "restore-all"]),
            Err(CliError::TwoCommands {
                first: "daemon",
                second: "restore-all".to_owned()
            })
        );
        assert!(matches!(
            parse_words(&["version", "--version"]),
            Err(CliError::TwoCommands { .. })
        ));
    }

    #[test]
    fn repeated_options_are_errors() {
        assert_eq!(
            parse_words(&["-v", "-v", "daemon"]),
            Err(CliError::RepeatedOption("--verbose"))
        );
        assert_eq!(
            parse_words(&["--state-dir", "/a", "--state-dir=/b", "daemon"]),
            Err(CliError::RepeatedOption("--state-dir"))
        );
        assert_eq!(
            parse_words(&["daemon", "--stop-on-stdin-eof", "--stop-on-stdin-eof"]),
            Err(CliError::RepeatedOption("--stop-on-stdin-eof"))
        );
    }

    #[test]
    fn state_dir_value_rules() {
        assert_eq!(
            parse_words(&["daemon", "--state-dir"]),
            Err(CliError::MissingValue("--state-dir"))
        );
        assert_eq!(
            parse_words(&["daemon", "--state-dir="]),
            Err(CliError::EmptyValue("--state-dir"))
        );
        assert_eq!(
            parse_words(&["daemon", "--state-dir", "data/x"]),
            Err(CliError::RelativeStateDir)
        );
    }

    #[test]
    fn state_dir_accepts_a_path_that_is_not_utf8() {
        use std::os::unix::ffi::OsStringExt;
        let raw = OsString::from_vec(b"/data/\xff".to_vec());
        let inv = parse(vec![
            OsString::from("daemon"),
            OsString::from("--state-dir"),
            raw.clone(),
        ])
        .unwrap();
        assert_eq!(inv.state_dir, PathBuf::from(raw));
    }

    #[test]
    fn other_arguments_must_be_utf8() {
        use std::os::unix::ffi::OsStringExt;
        let raw = OsString::from_vec(b"dae\xffmon".to_vec());
        assert_eq!(parse(vec![raw]), Err(CliError::NotUtf8));
    }

    #[test]
    fn help_wins_and_stops_parsing() {
        assert_eq!(parse_words(&["--help"]).unwrap().command, Command::Help);
        assert_eq!(
            parse_words(&["daemon", "-h", "--bogus"]).unwrap().command,
            Command::Help
        );
    }

    #[test]
    fn long_bad_arguments_are_shortened_in_errors() {
        let long = "x".repeat(500);
        match parse_words(&[long.as_str()]) {
            Err(CliError::UnknownCommand(echoed)) => assert_eq!(echoed.len(), MAX_ECHO_CHARS),
            other => panic!("unexpected {other:?}"),
        }
    }

    #[test]
    fn version_text_names_version_hash_api_range_and_profile() {
        let text = version_text();
        let lines: Vec<&str> = text.lines().collect();
        assert_eq!(lines.len(), 4);
        assert_eq!(
            lines[0],
            format!("nightjar-mast-bridge {}", env!("CARGO_PKG_VERSION"))
        );
        let hash = lines[1].strip_prefix("git ").unwrap();
        assert!(
            hash == "unknown" || (hash.len() == 12 && hash.chars().all(|c| c.is_ascii_hexdigit())),
            "bad hash {hash}"
        );
        assert_eq!(
            lines[2],
            format!("ipc-api-level {IPC_API_LEVEL_MIN}-{IPC_API_LEVEL_MAX}")
        );
        let profile = lines[3].strip_prefix("profile ").unwrap();
        assert!(!profile.is_empty());
        const { assert!(IPC_API_LEVEL_MIN <= IPC_API_LEVEL_MAX) };
    }

    #[test]
    fn usage_names_every_command() {
        let text = usage_text();
        for word in ["daemon", "restore-all", "version"] {
            assert!(text.contains(word), "{word} missing");
        }
    }
}
