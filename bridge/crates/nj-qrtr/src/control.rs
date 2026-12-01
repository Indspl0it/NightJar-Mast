//! Codec for QRTR control packets (commands 2 to 11).
//!
//! A control packet is five little-endian `u32` words, 20 bytes in total:
//! `cmd`, then a body that depends on the command. Server commands carry
//! `service, instance, node, port`. Client commands carry `node, port`. The other
//! commands carry no body, but the packet still has 20 bytes.

use nj_core::{BridgeError, MAX_FRAME_LEN};

/// The length of one control packet in bytes.
pub const CTRL_PKT_LEN: usize = 20;

/// The port of the QRTR name service on every node.
pub const QRTR_PORT_CTRL: u32 = 0xFFFF_FFFE;

/// The broadcast node address.
pub const QRTR_NODE_BCAST: u32 = 0xFFFF_FFFF;

/// Command numbers, as in the Linux `qrtr_pkt_type` list.
pub mod cmd {
    /// A node says hello.
    pub const HELLO: u32 = 2;
    /// A node says goodbye. Its servers and clients are gone.
    pub const BYE: u32 = 3;
    /// A server is present.
    pub const NEW_SERVER: u32 = 4;
    /// A server is gone.
    pub const DEL_SERVER: u32 = 5;
    /// A client port is gone.
    pub const DEL_CLIENT: u32 = 6;
    /// The receiver can take more data.
    pub const RESUME_TX: u32 = 7;
    /// The sender stops.
    pub const EXIT: u32 = 8;
    /// A ping.
    pub const PING: u32 = 9;
    /// Start a lookup for a service.
    pub const NEW_LOOKUP: u32 = 10;
    /// Stop a lookup for a service.
    pub const DEL_LOOKUP: u32 = 11;
}

/// The raw body of a server command, as it is on the wire.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
#[non_exhaustive]
pub struct ServerBody {
    /// The service number.
    pub service: u32,
    /// The raw instance word. The low 8 bits are the version, the rest is the instance.
    pub instance: u32,
    /// The node of the server.
    pub node: u32,
    /// The port of the server.
    pub port: u32,
}

impl ServerBody {
    /// Makes a server body from its four raw words.
    pub fn new(service: u32, instance: u32, node: u32, port: u32) -> Self {
        Self {
            service,
            instance,
            node,
            port,
        }
    }

    /// True for the reply that ends a lookup: service, node and port are all zero.
    ///
    /// The instance word is not checked, the same as the reference client.
    pub fn is_terminator(&self) -> bool {
        self.service == 0 && self.node == 0 && self.port == 0
    }
}

/// One decoded control packet.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[non_exhaustive]
pub enum ControlPacket {
    /// Command 2.
    Hello,
    /// Command 3.
    Bye,
    /// Command 4.
    NewServer(ServerBody),
    /// Command 5.
    DelServer(ServerBody),
    /// Command 6.
    DelClient {
        /// The node of the client.
        node: u32,
        /// The port of the client.
        port: u32,
    },
    /// Command 7.
    ResumeTx {
        /// The node of the client.
        node: u32,
        /// The port of the client.
        port: u32,
    },
    /// Command 8.
    Exit,
    /// Command 9.
    Ping,
    /// Command 10. Instance 0 matches every instance.
    NewLookup {
        /// The service to look up. Service 0 matches every service.
        service: u32,
        /// The raw instance word to match. 0 matches every instance.
        instance: u32,
    },
    /// Command 11.
    DelLookup {
        /// The service of the lookup to stop.
        service: u32,
        /// The raw instance word of the lookup to stop.
        instance: u32,
    },
}

impl ControlPacket {
    /// The command number of this packet.
    pub fn command(&self) -> u32 {
        match self {
            Self::Hello => cmd::HELLO,
            Self::Bye => cmd::BYE,
            Self::NewServer(_) => cmd::NEW_SERVER,
            Self::DelServer(_) => cmd::DEL_SERVER,
            Self::DelClient { .. } => cmd::DEL_CLIENT,
            Self::ResumeTx { .. } => cmd::RESUME_TX,
            Self::Exit => cmd::EXIT,
            Self::Ping => cmd::PING,
            Self::NewLookup { .. } => cmd::NEW_LOOKUP,
            Self::DelLookup { .. } => cmd::DEL_LOOKUP,
        }
    }

    /// Encodes the packet as 20 bytes. Unused words are zero.
    pub fn encode(&self) -> [u8; CTRL_PKT_LEN] {
        let words: [u32; 4] = match *self {
            Self::Hello | Self::Bye | Self::Exit | Self::Ping => [0; 4],
            Self::NewServer(s) | Self::DelServer(s) => [s.service, s.instance, s.node, s.port],
            Self::DelClient { node, port } | Self::ResumeTx { node, port } => [node, port, 0, 0],
            Self::NewLookup { service, instance } | Self::DelLookup { service, instance } => {
                [service, instance, 0, 0]
            }
        };
        let [a, b, c, d] = words;
        let mut out = [0_u8; CTRL_PKT_LEN];
        let (chunks, _) = out.as_chunks_mut::<4>();
        for (chunk, word) in chunks.iter_mut().zip([self.command(), a, b, c, d]) {
            *chunk = word.to_le_bytes();
        }
        out
    }

    /// Decodes one control packet.
    ///
    /// Bytes after the first 20 are ignored, the same as the reference client.
    ///
    /// # Errors
    /// - [`BridgeError::TooLong`] when the input is longer than [`MAX_FRAME_LEN`].
    /// - [`BridgeError::Truncated`] when the input is shorter than 20 bytes.
    /// - [`BridgeError::Unsupported`] when the command is not 2 to 11.
    pub fn decode(bytes: &[u8]) -> Result<Self, BridgeError> {
        if bytes.len() > MAX_FRAME_LEN {
            return Err(BridgeError::TooLong {
                what: "qrtr control packet",
                len: bytes.len(),
                limit: MAX_FRAME_LEN,
            });
        }
        let head = bytes.get(..CTRL_PKT_LEN).ok_or(BridgeError::Truncated {
            what: "qrtr control packet",
            needed: CTRL_PKT_LEN,
            available: bytes.len(),
        })?;
        let mut words = [0_u32; 5];
        let (chunks, _) = head.as_chunks::<4>();
        for (word, chunk) in words.iter_mut().zip(chunks) {
            *word = u32::from_le_bytes(*chunk);
        }
        let [command, a, b, c, d] = words;
        let packet = match command {
            cmd::HELLO => Self::Hello,
            cmd::BYE => Self::Bye,
            cmd::NEW_SERVER => Self::NewServer(ServerBody::new(a, b, c, d)),
            cmd::DEL_SERVER => Self::DelServer(ServerBody::new(a, b, c, d)),
            cmd::DEL_CLIENT => Self::DelClient { node: a, port: b },
            cmd::RESUME_TX => Self::ResumeTx { node: a, port: b },
            cmd::EXIT => Self::Exit,
            cmd::PING => Self::Ping,
            cmd::NEW_LOOKUP => Self::NewLookup {
                service: a,
                instance: b,
            },
            cmd::DEL_LOOKUP => Self::DelLookup {
                service: a,
                instance: b,
            },
            _ => {
                return Err(BridgeError::Unsupported {
                    what: "qrtr control command",
                });
            }
        };
        Ok(packet)
    }
}
