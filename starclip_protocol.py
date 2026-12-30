#!/usr/bin/env python3
"""StarClip battery-probe packet helper extracted from the two MOJAWA APKs.

Only the request checksum is fully confirmed by decompiled code. The response
layout below is confirmed, but complete response bytes were not captured on
real hardware. Keep raw notifications when testing a new firmware version.
"""
from __future__ import annotations

import argparse
from dataclasses import asdict, dataclass


SERVICE_UUID = "0000ac00-0000-1000-8000-00805f9b34fb"
WRITE_UUID = "0000ac01-0000-1000-8000-00805f9b34fb"
NOTIFY_UUID = "0000ac02-0000-1000-8000-00805f9b34fb"
CCCD_UUID = "00002902-0000-1000-8000-00805f9b34fb"


def crc16_mj(data: bytes) -> bytes:
    """CRC-16/0xA001 reflected, init 0, returned in the wire byte order."""
    value = 0
    for byte in data:
        value ^= byte
        for _ in range(8):
            value = ((value >> 1) ^ 0xA001) if (value & 1) else (value >> 1)
    return bytes((value & 0xFF, (value >> 8) & 0xFF))


# Fit 2.2.100: Constant.starQueryElectricity (spaces removed), CRC appended by
# BluetoothDeviceManager.bindChannelWriteStar().
_QUERY_FIT_2_2_100 = bytes.fromhex("4D4A3030310101040004000000")

# Music 2.3.204: reconstructed from MJCommandValue.bleCommandValue() for
# STARR/SC01 + queryBattery + WRITE. The APK computes this frame at runtime.
_QUERY_MUSIC_2_3_204 = bytes.fromhex("4D4A303031010105000400010000")


def query_packets() -> dict[str, bytes]:
    return {
        "fit_2.2.100": _QUERY_FIT_2_2_100 + crc16_mj(_QUERY_FIT_2_2_100),
        "music_2.3.204": _QUERY_MUSIC_2_3_204 + crc16_mj(_QUERY_MUSIC_2_3_204),
    }


@dataclass(frozen=True)
class BatteryReading:
    left: int
    right: int
    case: int
    raw_frame: str

    @staticmethod
    def _display(value: int) -> str:
        # Both decompiled UIs treat 0 as unavailable for the earbuds and clamp
        # values above 100. 0xFF is also an unknown sentinel. The case value 0
        # is rendered as 0% by Fit, but as -- by Music; preserve raw integers.
        return f"{min(value, 100)}%" if 1 <= value <= 100 else "--"

    @property
    def display(self) -> dict[str, str]:
        return {
            "left": self._display(self.left),
            "right": self._display(self.right),
            "case": self._display(self.case),
        }

    def as_dict(self) -> dict:
        result = asdict(self)
        result["display"] = self.display
        return result


def parse_battery_frame(frame: bytes) -> BatteryReading | None:
    """Parse one complete AC02 notification.

    Confirmed invariants from Fit 2.2.100's setFouthSuccessData() and from BOTH
    apps' battery getters:
      - first 6 bytes: 4D 4A 30 30 31 02
      - byte 9: 04 (battery response type)
      - bytes 13, 14, 15: left, right, case, each an unsigned hex byte

    Response checksum/byte-swap and whether a notification can span or combine
    frames remain to be verified with a hardware capture. This function only
    accepts a frame that already contains at least bytes 0..15.
    """
    prefix = bytes.fromhex("4D4A30303102")
    start = frame.find(prefix)
    if start < 0:
        return None
    candidate = frame[start:]
    if len(candidate) < 16 or candidate[9] != 0x04:
        return None
    return BatteryReading(
        left=candidate[13],
        right=candidate[14],
        case=candidate[15],
        raw_frame=candidate.hex(" ").upper(),
    )


def _self_test() -> None:
    packets = query_packets()
    assert packets["fit_2.2.100"].hex().upper() == "4D4A3030310101040004000000837C"
    assert packets["music_2.3.204"].hex().upper() == "4D4A3030310101050004000100007CA1"
    # Byte-position test only; this is a synthetic frame, not a hardware sample.
    synthetic = bytes.fromhex("4D4A30303102010400040000005A5A46") + bytes(8)
    parsed = parse_battery_frame(synthetic)
    assert parsed is not None
    assert (parsed.left, parsed.right, parsed.case) == (90, 90, 70)
    assert parsed.display == {"left": "90%", "right": "90%", "case": "70%"}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--parse-hex", help="parse a captured AC02 notification, hex with optional spaces")
    args = parser.parse_args()
    _self_test()
    if args.parse_hex:
        reading = parse_battery_frame(bytes.fromhex(args.parse_hex))
        print("no battery frame recognized" if reading is None else reading.as_dict())
    else:
        for source, packet in query_packets().items():
            print(f"{source}: {packet.hex(' ').upper()}  ({len(packet)} bytes)")
