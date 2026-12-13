#!/usr/bin/env python3
"""Decode CAN box frames from the vendor app's log.

    adb logcat | python3 tools/canframes.py
    python3 tools/canframes.py < saved_logcat.txt
"""
import re
import sys

LINE = re.compile(r"(\d\d:\d\d:\d\d\.\d+).*DataHandler\.java--distribution--\d+------(2E[0-9A-F]+)\s*$")
KEYS = {0x01: "volume up", 0x02: "volume down", 0x03: "scroll (03)", 0x04: "scroll (04)",
        0x05: "source", 0x80: "trip button"}
STATES = {0: "released", 1: "pressed", 2: "held"}
DOORS = ((0x80, "front right"), (0x40, "front left"), (0x20, "rear right"),
         (0x10, "rear left"), (0x08, "boot"), (0x04, "bonnet"))


def u16(data, i, scale=1):
    value = data[i] << 8 | data[i + 1]
    return None if value == 0xFFFF else value / scale if scale != 1 else value


def decode(frame):
    """Return (kind, fields) for one frame: 2E, type, length, data, checksum."""
    if len(frame) < 4 or frame[0] != 0x2E or len(frame) != frame[2] + 4:
        raise ValueError("bad length or header")
    if (sum(frame[1:-1]) & 0xFF) ^ 0xFF != frame[-1]:
        raise ValueError("bad checksum")
    kind, data = frame[1], frame[3:-1]
    if kind == 0x01 and len(data) >= 11:
        return "status", {
            "avg_speed_kmh": data[0],
            "range_km": u16(data, 1),
            "distance_km": u16(data, 3),
            "instant_l_100km": u16(data, 5, 10),
            "avg_l_100km": u16(data, 7, 10),
            "outside_temp_c": data[9],  # unsigned in the vendor app; below zero unverified
            "open": [name for bit, name in DOORS if data[10] & bit],
        }
    if kind == 0x20 and len(data) >= 2:
        return "key", {"key": KEYS.get(data[0], hex(data[0])), "state": STATES.get(data[1], data[1])}
    return f"type {kind:#04x}", {"data": data.hex()}


def main():
    sys.stdin.reconfigure(errors="replace")  # the log has non-UTF-8 lines
    last_status = None
    total = bad = 0
    for line in sys.stdin:
        match = LINE.search(line)
        if not match:
            continue
        total += 1
        try:
            kind, fields = decode(bytes.fromhex(match.group(2)))
        except ValueError as error:
            bad += 1
            print(match.group(1), "invalid:", error, match.group(2))
            continue
        if kind == "status":
            if fields == last_status:
                continue
            last_status = fields
        print(match.group(1), kind, fields, flush=True)
    print(f"{total} frames, {bad} invalid", file=sys.stderr)


if __name__ == "__main__":
    main()
