#!/usr/bin/env python3
"""
Debug receiver for LAN Audio — run it on a PC to test the phone sender without the TV.

  python3 pc_receiver.py                 # listen on 50505, write capture.wav
  python3 pc_receiver.py --port 50505 --out test.wav --seconds 30

Then on the phone, type this PC's IP into "Receiver address" and tap Start.
(mDNS advertising is not implemented here, so use the manual IP field.)
The script reports packet rate, sequence gaps and whether audio is all-zero (= capture blocked).
"""
import argparse
import socket
import struct
import time
import wave

HEADER = struct.Struct(">IBBBBIIqI")  # must match LanAudioProtocol.kt (28 bytes, big-endian)
MAGIC = 0x4C415544
assert HEADER.size == 28


def read_exact(sock, n):
    buf = bytearray()
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            raise ConnectionError("sender closed the connection")
        buf += chunk
    return bytes(buf)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--port", type=int, default=50505)
    ap.add_argument("--out", default="capture.wav")
    ap.add_argument("--seconds", type=float, default=0, help="stop after N seconds (0 = until Ctrl+C)")
    a = ap.parse_args()

    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("0.0.0.0", a.port))
    srv.listen(1)
    print(f"Listening on 0.0.0.0:{a.port} …")
    conn, addr = srv.accept()
    print(f"Sender connected from {addr[0]}")

    wav = None
    start = time.time()
    last_report = start
    packets = gaps = nonzero = 0
    expected_seq = None
    try:
        while True:
            magic, ver, codec, ch, _flags, rate, seq, ts, length = HEADER.unpack(read_exact(conn, HEADER.size))
            if magic != MAGIC:
                raise ValueError(f"bad magic 0x{magic:08X}")
            payload = read_exact(conn, length)
            if wav is None:
                wav = wave.open(a.out, "wb")
                wav.setnchannels(ch)
                wav.setsampwidth(2)
                wav.setframerate(rate)
                print(f"Format: v{ver} codec={codec} {rate} Hz, {ch} ch, {length} bytes/packet")
            wav.writeframes(payload)
            packets += 1
            if any(payload):
                nonzero += 1
            if expected_seq is not None and seq != expected_seq:
                gaps += 1
            expected_seq = (seq + 1) & 0xFFFFFFFF

            now = time.time()
            if now - last_report >= 2:
                pct = 100 * nonzero / max(packets, 1)
                print(f"{packets} packets ({packets / (now - start):.0f}/s), gaps={gaps}, "
                      f"non-silent={pct:.0f}%" + ("   <-- all zeros: capture blocked?" if nonzero == 0 else ""))
                last_report = now
            if a.seconds and now - start >= a.seconds:
                break
    except (KeyboardInterrupt, ConnectionError) as e:
        print(f"Stopped: {e or 'Ctrl+C'}")
    finally:
        if wav:
            wav.close()
            print(f"Wrote {a.out}")
        conn.close()
        srv.close()


if __name__ == "__main__":
    main()
