#!/usr/bin/env python3
"""
Lightweight TV / PC audio sender for BtRelay.
Streams 48 kHz 16-bit little-endian stereo PCM to the BtRelay Host phone over UDP.

Examples:
  # Send a stereo test chime without any external audio setup:
  python tools/tv_sender.py --host 192.168.1.42 --port 5004 --mode tone

  # Pipe live audio from ffmpeg into BtRelay (framed BTR1 packets):
  ffmpeg -f dshow -i audio="Stereo Mix" -ar 48000 -ac 2 -f s16le - | \
      python tools/tv_sender.py --host 192.168.1.42 --port 5004 --mode stdin
"""

import argparse
import math
import socket
import struct
import sys
import time

SAMPLE_RATE = 48000
CHANNELS = 2
FRAMES_PER_PACKET = 256  # 1024 PCM bytes (~5.33 ms per packet)
PAYLOAD_BYTES = FRAMES_PER_PACKET * CHANNELS * 2
MAGIC = b"BTR1"


def pack_btr1(seq: int, pcm: bytes, muted: bool = False) -> bytes:
    header = struct.pack(
        ">4sIHBB",
        MAGIC,
        seq & 0xFFFFFFFF,
        SAMPLE_RATE // 10,
        CHANNELS,
        1 if muted else 0,
    )
    return header + pcm


def stream_tone(sock: socket.socket, addr: tuple[str, int], raw: bool) -> None:
    print(f"Streaming 440/554 Hz stereo test chime to {addr[0]}:{addr[1]} (Ctrl+C to stop)")
    packet_ns = int(FRAMES_PER_PACKET * 1_000_000_000 / SAMPLE_RATE)
    next_tick = time.monotonic_ns()
    sample_idx = 0
    seq = 0
    while True:
        buf = bytearray(PAYLOAD_BYTES)
        for i in range(FRAMES_PER_PACKET):
            t = sample_idx / SAMPLE_RATE
            env = 0.25 + 0.15 * math.sin(2 * math.pi * 0.5 * t)
            left = int(max(-32768, min(32767, math.sin(2 * math.pi * 440.0 * t) * env * 22000)))
            right = int(max(-32768, min(32767, math.sin(2 * math.pi * 554.37 * t) * env * 22000)))
            struct.pack_into("<hh", buf, i * 4, left, right)
            sample_idx += 1
        data = bytes(buf) if raw else pack_btr1(seq, bytes(buf))
        sock.sendto(data, addr)
        seq += 1
        next_tick += packet_ns
        sleep_s = (next_tick - time.monotonic_ns()) / 1_000_000_000
        if sleep_s > 0:
            time.sleep(sleep_s)
        elif sleep_s < -0.05:
            next_tick = time.monotonic_ns()


def stream_stdin(sock: socket.socket, addr: tuple[str, int], raw: bool) -> None:
    print(f"Reading s16le 48kHz stereo PCM from stdin -> {addr[0]}:{addr[1]} (Ctrl+C to stop)")
    stdin = sys.stdin.buffer
    seq = 0
    while True:
        chunk = stdin.read(PAYLOAD_BYTES)
        if not chunk:
            break
        aligned = len(chunk) - (len(chunk) % 4)
        if aligned <= 0:
            continue
        payload = chunk[:aligned]
        data = payload if raw else pack_btr1(seq, payload)
        sock.sendto(data, addr)
        seq += 1


def main() -> None:
    parser = argparse.ArgumentParser(description="Send stereo PCM audio to BtRelay over UDP.")
    parser.add_argument("--host", required=True, help="BtRelay Host phone IP address")
    parser.add_argument("--port", type=int, default=5004, help="UDP input port (default: 5004)")
    parser.add_argument("--mode", choices=["tone", "stdin"], default="tone", help="Audio source mode")
    parser.add_argument("--raw", action="store_true", help="Send raw PCM without BTR1 header")
    args = parser.parse_args()

    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    addr = (args.host, args.port)
    try:
        if args.mode == "tone":
            stream_tone(sock, addr, args.raw)
        else:
            stream_stdin(sock, addr, args.raw)
    except KeyboardInterrupt:
        print("\nStopped.")
    finally:
        sock.close()


if __name__ == "__main__":
    main()
