//! The control-packet codec matches the reference client byte for byte and never panics on
//! bad input.

mod common;

use common::{
    DEL_SERVER_DIAG_CMD, LOOKUP_4097, LOOKUP_ALL, NEW_SERVER_DIAG_CMD, NEW_SERVER_DIAG_DCI,
    NEW_SERVER_END, NEW_SERVER_NAS_INST1, pack5,
};
use nj_core::{BridgeError, MAX_FRAME_LEN};
use nj_qrtr::{CTRL_PKT_LEN, ControlPacket, Server, ServerBody};

#[test]
fn new_lookup_encodes_like_the_reference_client() {
    let packet = ControlPacket::NewLookup {
        service: 4097,
        instance: 0,
    };
    assert_eq!(packet.encode(), LOOKUP_4097);
    let all = ControlPacket::NewLookup {
        service: 0,
        instance: 0,
    };
    assert_eq!(all.encode(), LOOKUP_ALL);
}

#[test]
fn recorded_diag_command_server_decodes_to_version_1_port_35() {
    let packet = ControlPacket::decode(&NEW_SERVER_DIAG_CMD).unwrap();
    let ControlPacket::NewServer(body) = packet else {
        panic!("expected NEW_SERVER, got {packet:?}");
    };
    assert!(!body.is_terminator());
    let server = Server::from_body(&body);
    assert_eq!(server.service, 4097);
    assert_eq!(server.version, 1);
    assert_eq!(server.instance, 0);
    assert_eq!(server.node, 0);
    assert_eq!(server.port, 35);
}

#[test]
fn recorded_diag_dci_server_decodes_to_version_3_port_38() {
    let packet = ControlPacket::decode(&NEW_SERVER_DIAG_DCI).unwrap();
    let ControlPacket::NewServer(body) = packet else {
        panic!("expected NEW_SERVER, got {packet:?}");
    };
    let server = Server::from_body(&body);
    assert_eq!(
        (
            server.service,
            server.version,
            server.instance,
            server.node,
            server.port
        ),
        (4097, 3, 0, 0, 38)
    );
}

#[test]
fn version_is_low_byte_and_instance_is_the_rest() {
    let packet = ControlPacket::decode(&NEW_SERVER_NAS_INST1).unwrap();
    let ControlPacket::NewServer(body) = packet else {
        panic!("expected NEW_SERVER, got {packet:?}");
    };
    let server = Server::from_body(&body);
    assert_eq!((server.version, server.instance), (1, 1));

    let max = Server::from_raw(1, u32::MAX, 0, 1);
    assert_eq!(max.version, 0xFF);
    assert_eq!(max.instance, 0x00FF_FFFF);
    let zero = Server::from_raw(1, 0, 0, 1);
    assert_eq!((zero.version, zero.instance), (0, 0));
    let only_instance = Server::from_raw(1, 0x0000_0100, 0, 1);
    assert_eq!((only_instance.version, only_instance.instance), (0, 1));
}

#[test]
fn all_zero_server_reply_is_the_terminator() {
    let packet = ControlPacket::decode(&NEW_SERVER_END).unwrap();
    let ControlPacket::NewServer(body) = packet else {
        panic!("expected NEW_SERVER, got {packet:?}");
    };
    assert!(body.is_terminator());
    // The reference client does not check the instance word.
    assert!(ServerBody::new(0, 7, 0, 0).is_terminator());
    assert!(!ServerBody::new(1, 0, 0, 0).is_terminator());
    assert!(!ServerBody::new(0, 0, 1, 0).is_terminator());
    assert!(!ServerBody::new(0, 0, 0, 1).is_terminator());
}

#[test]
fn del_server_decodes() {
    let packet = ControlPacket::decode(&DEL_SERVER_DIAG_CMD).unwrap();
    assert_eq!(
        packet,
        ControlPacket::DelServer(ServerBody::new(4097, 1, 0, 35))
    );
}

#[test]
fn every_command_from_2_to_11_round_trips() {
    let body = ServerBody::new(0x0102_0304, 0x0506_0708, 0x090A_0B0C, 0x0D0E_0F10);
    let packets = [
        ControlPacket::Hello,
        ControlPacket::Bye,
        ControlPacket::NewServer(body),
        ControlPacket::DelServer(body),
        ControlPacket::DelClient { node: 3, port: 9 },
        ControlPacket::ResumeTx { node: 4, port: 10 },
        ControlPacket::Exit,
        ControlPacket::Ping,
        ControlPacket::NewLookup {
            service: 21,
            instance: 0x101,
        },
        ControlPacket::DelLookup {
            service: 36,
            instance: 2,
        },
    ];
    for (packet, expected_cmd) in packets.into_iter().zip(2_u32..) {
        assert_eq!(packet.command(), expected_cmd);
        let bytes = packet.encode();
        assert_eq!(bytes.len(), CTRL_PKT_LEN);
        assert_eq!(bytes[..4], expected_cmd.to_le_bytes());
        assert_eq!(ControlPacket::decode(&bytes).unwrap(), packet);
    }
}

#[test]
fn client_and_bodyless_packets_encode_unused_words_as_zero() {
    assert_eq!(
        ControlPacket::DelClient { node: 3, port: 9 }
            .encode()
            .to_vec(),
        pack5([6, 3, 9, 0, 0])
    );
    assert_eq!(
        ControlPacket::Ping.encode().to_vec(),
        pack5([9, 0, 0, 0, 0])
    );
}

#[test]
fn input_shorter_than_header_is_truncated() {
    for len in 0..CTRL_PKT_LEN {
        let err = ControlPacket::decode(&NEW_SERVER_DIAG_CMD[..len]).unwrap_err();
        assert!(
            matches!(err, BridgeError::Truncated { needed: 20, available, .. } if available == len),
            "len {len}: {err:?}"
        );
    }
}

#[test]
fn bytes_after_the_header_are_ignored() {
    let mut long = NEW_SERVER_DIAG_CMD.to_vec();
    long.extend_from_slice(&[0xAA; 5]);
    assert_eq!(
        ControlPacket::decode(&long).unwrap(),
        ControlPacket::decode(&NEW_SERVER_DIAG_CMD).unwrap()
    );
}

#[test]
fn input_at_the_frame_limit_decodes_and_longer_input_is_refused() {
    let mut at_limit = NEW_SERVER_DIAG_CMD.to_vec();
    at_limit.resize(MAX_FRAME_LEN, 0);
    assert!(ControlPacket::decode(&at_limit).is_ok());

    let mut too_long = at_limit;
    too_long.push(0);
    let err = ControlPacket::decode(&too_long).unwrap_err();
    assert!(matches!(err, BridgeError::TooLong { len, .. } if len > MAX_FRAME_LEN));
}

#[test]
fn unknown_commands_are_unsupported() {
    for command in [0_u32, 1, 12, 13, 0x100, u32::MAX] {
        let err = ControlPacket::decode(&pack5([command, 0, 0, 0, 0])).unwrap_err();
        assert!(
            matches!(err, BridgeError::Unsupported { .. }),
            "command {command}: {err:?}"
        );
        assert!(err.is_input_error());
    }
}

#[test]
fn any_first_byte_never_panics() {
    for first in 0..=u8::MAX {
        let mut bytes = NEW_SERVER_DIAG_CMD;
        bytes[0] = first;
        let _ = ControlPacket::decode(&bytes);
        for len in 0..=CTRL_PKT_LEN {
            let _ = ControlPacket::decode(&bytes[..len]);
        }
    }
}
