//! The control-packet codec against the frames in `tests/golden/control_packets.hex`.
//!
//! The frames are synthetic. A Python script made them with `struct.pack("<5I", ...)` from the
//! QRTR control packet layout, apart from the Rust code. Each frame must decode to the packet
//! that its name says, and that packet must encode to the same 20 bytes.
#![cfg(test)]

use nj_qrtr::{ControlPacket, ServerBody};

const GOLDEN: &str = include_str!("golden/control_packets.hex");

fn packet_named(name: &str) -> ControlPacket {
    match name {
        "hello" => ControlPacket::Hello,
        "new_server_diag_cmd" => ControlPacket::NewServer(ServerBody::new(4097, 1, 0, 35)),
        "new_server_end" => ControlPacket::NewServer(ServerBody::new(0, 0, 0, 0)),
        "del_client" => ControlPacket::DelClient {
            node: 1,
            port: 0x4000,
        },
        "new_lookup_service" => ControlPacket::NewLookup {
            service: 4097,
            instance: 0,
        },
        other => panic!("the golden file has a frame that the test does not know: {other}"),
    }
}

#[test]
fn golden_frames_decode_and_encode_byte_for_byte() {
    let mut seen = 0;
    for line in GOLDEN.lines().map(str::trim) {
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let (name, hex) = line.split_once(' ').unwrap();
        let bytes: Vec<u8> = hex
            .as_bytes()
            .chunks(2)
            .map(|pair| u8::from_str_radix(std::str::from_utf8(pair).unwrap(), 16).unwrap())
            .collect();
        let packet = packet_named(name);
        assert_eq!(ControlPacket::decode(&bytes).unwrap(), packet, "{name}");
        assert_eq!(packet.encode().to_vec(), bytes, "{name}");
        seen += 1;
    }
    assert_eq!(seen, 5);
}
