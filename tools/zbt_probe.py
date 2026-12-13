#!/usr/bin/env python3
"""
Non-destructive live probe for gocsdk_8800's Android Auto Bluetooth RFCOMM bridge (TCP :3152)
on the K2401 head unit (192.168.1.143:5555).

Usage:
  # 1. Check whether gocsdk_8800 is listening on :3152 and verify ADB/tethering permissions:
  python3 tools/zbt_probe.py --check

  # 2. Forward :3152 over ADB, temporarily stop z-link (auto-restored on exit), and listen
  #    for MESSAGE_ZBT_LINK_INFO / 0x0105 MESSAGE_ZBT_RFCOMM_DATA frames when phone connects:
  python3 tools/zbt_probe.py --probe --stop-zlink --duration 30
"""
import argparse
import socket
import struct
import subprocess
import sys
import time

DEFAULT_DEVICE = "192.168.1.143:5555"
ZBT_PORT = 3152
ZBT_MAGIC = 0x0000FFFF
ZBT_VERSION = 0x00000101
MSG_ZBT_INIT_REQUEST = 0x0101
MSG_ZBT_RFCOMM_DATA = 0x0105


def adb(device, *args, check=True):
    cmd = ["adb", "-s", device, *args]
    res = subprocess.run(cmd, capture_output=True, text=True)
    if check and res.returncode != 0:
        raise RuntimeError(f"{' '.join(cmd)} failed:\n{res.stderr.strip()}")
    return res.stdout.strip()


def connect_device(device):
    subprocess.run(["adb", "connect", device], check=False, capture_output=True, text=True)
    out = subprocess.run(["adb", "devices"], capture_output=True, text=True).stdout
    if device not in out or "offline" in out:
        raise SystemExit(f"Head unit {device} is not reachable over ADB.")


def check_unit(device):
    print(f"[*] Checking {device} ...")
    sockets = adb(device, "shell", "netstat -tlnp 2>/dev/null | grep -E '3152|57677|gocsdk' || true", check=False)
    print("[*] Listening sockets matching 3152/57677/gocsdk:")
    print(sockets or "  (none found)")
    ps = adb(device, "shell", "ps -A | grep -E 'gocsdk|zlink|z-link' || true", check=False)
    print("[*] Relevant processes:")
    print(ps or "  (none)")
    appops = adb(device, "shell", "appops get dev.hizpo.launcher WRITE_SETTINGS", check=False)
    print(f"[*] dev.hizpo.launcher WRITE_SETTINGS: {appops}")


def recv_exact(sock, n):
    buf = bytearray()
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            return None
        buf.extend(chunk)
    return bytes(buf)


def send_frame(sock, msg_id, payload=b"", flags=ZBT_VERSION):
    hdr = struct.pack(">IIII", ZBT_MAGIC, flags, msg_id, len(payload))
    sock.sendall(hdr + payload)


def build_wifi_version_request():
    # WifiVersionRequest (rfcomm_msg_id=4): major=1 (1), minor=0 (2), dual_band=2 (3)
    proto = b"\x08\x01\x10\x00\x18\x02"
    return struct.pack(">HH", len(proto), 4) + proto


def probe_zbt(device, stop_zlink, duration_s, send_init, send_rfcomm_ver):
    zlink_stopped = False
    try:
        if stop_zlink:
            print("[*] Stopping Z-Link temporarily (will restore on exit)...")
            adb(device, "shell", "am force-stop com.zjinnova.zlink; su -c 'killall z-link 2>/dev/null || true'", check=False)
            zlink_stopped = True
            time.sleep(0.5)

        adb(device, "forward", f"tcp:{ZBT_PORT}", f"tcp:{ZBT_PORT}")
        print(f"[*] Forwarded 127.0.0.1:{ZBT_PORT} -> {device}:{ZBT_PORT}")

        with socket.create_connection(("127.0.0.1", ZBT_PORT), timeout=5.0) as sock:
            sock.settimeout(1.0)
            print(f"[+] Connected to gocsdk_8800 on :{ZBT_PORT}")
            if send_init:
                # zj.zbt.request_init: required id=0x0101 (1), required enable_type=2 [AA] (2)
                send_frame(sock, MSG_ZBT_INIT_REQUEST, b"\x08\x81\x02\x10\x02")
                print("[*] Sent ZBT INIT_REQUEST (id=0x0101, enable_type=2 [AA])")
            if send_rfcomm_ver:
                rfcomm_pkt = build_wifi_version_request()
                send_frame(sock, MSG_ZBT_RFCOMM_DATA, rfcomm_pkt)
                print(f"[*] Sent WifiVersionRequest over 0x0105 ({rfcomm_pkt.hex()})")

            print(f"[*] Listening for {duration_s}s (pair/connect phone BT now if idle)...")
            deadline = time.monotonic() + duration_s
            while time.monotonic() < deadline:
                try:
                    hdr = recv_exact(sock, 16)
                except socket.timeout:
                    continue
                if not hdr:
                    print("[!] Socket closed by peer")
                    break
                magic, flags, msg_id, plen = struct.unpack(">IIII", hdr)
                if magic != ZBT_MAGIC or plen > 65536:
                    print(f"[!] Unexpected header: magic=0x{magic:08x} flags=0x{flags:08x} msg=0x{msg_id:04x} len={plen}")
                    break
                payload = b""
                if plen > 0:
                    sock.settimeout(5.0)
                    payload = recv_exact(sock, plen) or b""
                    sock.settimeout(1.0)
                tag = "RFCOMM_DATA" if msg_id == MSG_ZBT_RFCOMM_DATA else f"MSG_0x{msg_id:04x}"
                preview = payload[:48].hex()
                print(f"[RX] {tag} flags=0x{flags:x} len={plen} hex={preview}{'...' if plen > 48 else ''}")
    finally:
        subprocess.run(["adb", "-s", device, "forward", "--remove", f"tcp:{ZBT_PORT}"], check=False, capture_output=True)
        if zlink_stopped:
            print("[*] Restoring Z-Link daemon...")
            adb(device, "shell", "am broadcast -a zjinnova.android.intent.action.START_DAEMON_SERVICE -p com.zjinnova.zlink", check=False)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--device", default=DEFAULT_DEVICE)
    ap.add_argument("--check", action="store_true", help="Inspect :3152 socket, processes, and appops")
    ap.add_argument("--probe", action="store_true", help="Connect to :3152 and dump ZBT frames")
    ap.add_argument("--stop-zlink", action="store_true", help="Temporarily stop Z-Link during --probe (restored on exit)")
    ap.add_argument("--send-init", action="store_true", help="Send ZBT INIT_REQUEST (id=0x0101, enable_type=2 AA)")
    ap.add_argument("--send-rfcomm-version", action="store_true", help="Send AA WifiVersionRequest over 0x0105")
    ap.add_argument("--duration", type=int, default=30, help="Seconds to listen in --probe mode")
    args = ap.parse_args()

    if not args.check and not args.probe:
        ap.print_help()
        sys.exit(1)

    connect_device(args.device)
    if args.check:
        check_unit(args.device)
    if args.probe:
        probe_zbt(args.device, args.stop_zlink, args.duration, args.send_init, args.send_rfcomm_version)


if __name__ == "__main__":
    main()
