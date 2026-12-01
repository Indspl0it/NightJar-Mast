//! The real modem: QRTR name service, DIAG command port, EFS2 reads and the OTA sample.
//!
//! Every DIAG request goes through [`DiagChannel::request`], so it passes the outbound
//! allow-list and has a time limit. EFS2 use is read-only: the client has no write call.
//!
//! The probe sends no mask command over QRTR and saves no mask. The modem answers a mask command
//! over raw QRTR with status 0x13: the DIAG router owns the log masks, and the only way to set
//! them is the cfg file of a `diag_mdlog` session. [`Modem::ota_sample`] runs that session
//! through [`crate::ota_sample`] (the fixed logger command only) and ends it with `diag_mdlog -k`.

use std::sync::Arc;
use std::time::Duration;

use nj_core::{BridgeError, Transport};
use nj_diag::cmd::info::{ExtBuildId, Verno};
use nj_diag::cmd::{DiagChannel, DiagError, is_diag_cmd_server};
use nj_efs2::{DirListing, Efs2Client, Efs2Path, Efs2Port, PortError};
use nj_qrtr::{
    DEFAULT_LOOKUP_TIMEOUT, DatagramSocket, QrtrSocket, QrtrTransport, Server, SocketFactory,
    lookup_service,
};

use crate::modem::Modem;
use crate::parse::{OtaCounts, bounded};

/// The modem through QRTR and the DIAG command port.
pub struct QualcommModem {
    channel: Option<DiagChannel<QrtrTransport>>,
    servers: Vec<Server>,
    /// True while the EFS2 session on the DIAG channel is set up: one HELLO serves every
    /// directory listing of the probe run. A port error clears it.
    efs_session: bool,
}

impl std::fmt::Debug for QualcommModem {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("QualcommModem")
            .field("servers", &self.servers.len())
            .field("diag", &self.channel.is_some())
            .finish()
    }
}

fn socket_factory() -> SocketFactory {
    Arc::new(|| {
        let sock = QrtrSocket::open()?;
        Ok(Box::new(sock) as Box<dyn DatagramSocket>)
    })
}

fn text(err: impl std::fmt::Display) -> String {
    bounded(&err.to_string())
}

impl QualcommModem {
    /// A modem with no lookup done yet.
    pub fn new() -> Self {
        Self {
            channel: None,
            servers: Vec::new(),
            efs_session: false,
        }
    }

    /// The DIAG command channel, made on first use.
    fn channel(&mut self) -> Result<&mut DiagChannel<QrtrTransport>, String> {
        if self.channel.is_none() {
            let server = self
                .servers
                .iter()
                .find(|s| is_diag_cmd_server(s))
                .copied()
                .ok_or_else(|| "no DIAG command service".to_owned())?;
            let channel = DiagChannel::over_qrtr(&server, socket_factory()).map_err(text)?;
            self.channel = Some(channel);
        }
        self.channel
            .as_mut()
            .ok_or_else(|| "DIAG channel missing".to_owned())
    }
}

impl Default for QualcommModem {
    fn default() -> Self {
        Self::new()
    }
}

impl Drop for QualcommModem {
    fn drop(&mut self) {
        if let Some(channel) = self.channel.as_mut()
            && let Err(e) = channel.close()
        {
            log::debug!("probe: DIAG close: {e}");
        }
    }
}

/// [`Efs2Port`] over the DIAG command channel.
struct DiagPort<'a, T: Transport>(&'a mut DiagChannel<T>);

impl<T: Transport> Efs2Port for DiagPort<'_, T> {
    fn request(&mut self, request: &[u8]) -> Result<Vec<u8>, PortError> {
        match self.0.request(request) {
            Ok(response) => Ok(response.bytes().to_vec()),
            Err(DiagError::Refused(_)) => Err(PortError::Refused),
            Err(DiagError::Timeout { .. } | DiagError::FrameBudgetExhausted { .. }) => {
                Err(PortError::Timeout)
            }
            Err(DiagError::Rejected { code, .. }) => Err(PortError::Rejected { code }),
            Err(DiagError::Transport(BridgeError::Closed { .. })) => Err(PortError::Closed),
            Err(DiagError::Transport(e) | DiagError::BadReply(e)) => Err(PortError::Transport(e)),
            Err(_) => Err(PortError::Transport(BridgeError::Malformed {
                what: "diag request",
                detail: "unknown channel error",
            })),
        }
    }
}

impl Modem for QualcommModem {
    fn servers(&mut self) -> Result<Vec<Server>, String> {
        let result = lookup_service(0, DEFAULT_LOOKUP_TIMEOUT).map_err(text)?;
        self.servers = result.map.servers().to_vec();
        Ok(self.servers.clone())
    }

    fn verno(&mut self) -> Result<Verno, String> {
        self.channel()?.verno().map_err(text)
    }

    fn ext_build_id(&mut self) -> Result<ExtBuildId, String> {
        self.channel()?.ext_build_id().map_err(text)
    }

    fn list_efs(&mut self, path: &Efs2Path) -> Result<DirListing, String> {
        // One EFS2 session per probe run: the first listing runs HELLO, later listings reuse
        // the session. A port error makes the client want HELLO again, and the next listing
        // runs it.
        let session = self.efs_session;
        let channel = self.channel()?;
        let mut client = if session {
            Efs2Client::with_session(DiagPort(channel))
        } else {
            Efs2Client::new(DiagPort(channel))
        };
        let listing = client.list_dir(path);
        let ready = !client.hello_needed();
        self.efs_session = ready;
        listing.map_err(text)
    }

    fn ota_sample(&mut self, window: Duration) -> Result<OtaCounts, String> {
        crate::ota_sample::sample(window)
    }
}
