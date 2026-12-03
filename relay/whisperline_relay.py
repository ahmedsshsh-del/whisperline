#!/usr/bin/env python3
"""Stateless encrypted UDP relay server for WhisperLine.

Relays opaque encrypted UDP datagrams between up to two peers per room token.
Never logs payloads or keys, and stores nothing on disk.
"""

import argparse
import socket
import sys
import time

MAGIC_REGISTER = b"WLRG"
MAGIC_FORWARD = b"WLFW"
ACK_PACKET = b"WLOK"

ROOM_TOKEN_LEN = 16
SENDER_SLOT_LEN = 4
HEADER_LEN = 4 + ROOM_TOKEN_LEN + SENDER_SLOT_LEN  # 24 bytes

DEFAULT_HOST = "0.0.0.0"
DEFAULT_PORT = 51820
SLOT_TTL_SECONDS = 90.0
MAX_SLOTS_PER_ROOM = 2
PRUNE_INTERVAL_SECONDS = 15.0
RECV_BUFFER_SIZE = 65535


def register_slot(
    rooms: dict[bytes, dict[bytes, tuple[tuple[str, int], float]]],
    room_token: bytes,
    sender_slot: bytes,
    addr: tuple[str, int],
    now: float,
) -> dict[bytes, tuple[tuple[str, int], float]]:
    """Register or refresh a sender slot in a room, capping at 2 slots."""
    room = rooms.setdefault(room_token, {})
    room[sender_slot] = (addr, now)
    while len(room) > MAX_SLOTS_PER_ROOM:
        oldest_slot = min(room, key=lambda slot: room[slot][1])
        del room[oldest_slot]
    return room


def prune_rooms(
    rooms: dict[bytes, dict[bytes, tuple[tuple[str, int], float]]],
    now: float,
) -> None:
    """Remove expired slots (>90s inactive) and empty rooms."""
    empty_rooms = []
    for room_token, room in rooms.items():
        expired_slots = [
            slot
            for slot, (_, last_seen) in room.items()
            if (now - last_seen) > SLOT_TTL_SECONDS
        ]
        for slot in expired_slots:
            del room[slot]
        if not room:
            empty_rooms.append(room_token)

    for room_token in empty_rooms:
        del rooms[room_token]


def run_relay(host: str, port: int) -> None:
    """Run the UDP relay event loop."""
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.bind((host, port))
    sock.settimeout(PRUNE_INTERVAL_SECONDS)

    rooms: dict[bytes, dict[bytes, tuple[tuple[str, int], float]]] = {}
    last_prune = time.monotonic()

    print(f"WhisperLine UDP relay listening on {host}:{port}", flush=True)

    try:
        while True:
            try:
                data, addr = sock.recvfrom(RECV_BUFFER_SIZE)
            except TimeoutError:
                now = time.monotonic()
                prune_rooms(rooms, now)
                last_prune = now
                continue
            except OSError:
                # Ignore transient UDP socket errors (e.g. ICMP port unreachable)
                continue

            now = time.monotonic()

            if len(data) >= HEADER_LEN:
                magic = data[:4]
                room_token = data[4 : 4 + ROOM_TOKEN_LEN]
                sender_slot = data[4 + ROOM_TOKEN_LEN : HEADER_LEN]

                if magic == MAGIC_REGISTER:
                    register_slot(rooms, room_token, sender_slot, addr, now)
                    try:
                        sock.sendto(ACK_PACKET, addr)
                    except OSError:
                        pass
                elif magic == MAGIC_FORWARD:
                    payload = data[HEADER_LEN:]
                    room = register_slot(rooms, room_token, sender_slot, addr, now)
                    for slot, (peer_addr, last_seen) in list(room.items()):
                        if slot != sender_slot and (now - last_seen) <= SLOT_TTL_SECONDS:
                            try:
                                sock.sendto(payload, peer_addr)
                            except OSError:
                                pass

            if (now - last_prune) >= PRUNE_INTERVAL_SECONDS:
                prune_rooms(rooms, now)
                last_prune = now
    except KeyboardInterrupt:
        print("\nShutting down WhisperLine UDP relay.", flush=True)
    finally:
        sock.close()


def parse_args(argv: list[str]) -> argparse.Namespace:
    """Parse CLI arguments."""
    parser = argparse.ArgumentParser(
        description="Stateless encrypted UDP relay server for WhisperLine."
    )
    parser.add_argument(
        "--host",
        default=DEFAULT_HOST,
        help=f"UDP bind address (default: {DEFAULT_HOST})",
    )
    parser.add_argument(
        "--port",
        type=int,
        default=DEFAULT_PORT,
        help=f"UDP listen port (default: {DEFAULT_PORT})",
    )
    return parser.parse_args(argv)


def main() -> int:
    """Entry point."""
    args = parse_args(sys.argv[1:])
    run_relay(args.host, args.port)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
