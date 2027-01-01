"""Tiny RCON client for the isolated PlayerKernel E2E servers.

Usage:
  py -3 pk_rcon.py <port> <command> [--json]

The password is read from PK_RCON_PASSWORD, or defaults to the local-only
password configured for these disposable test servers.
"""
import json
import os
import select
import socket
import struct
import sys


def packet(req_id, kind, body):
    payload = struct.pack("<ii", req_id, kind) + body.encode("utf-8") + b"\x00\x00"
    return struct.pack("<i", len(payload)) + payload


def read_exact(sock, size):
    chunks = []
    while size:
        part = sock.recv(size)
        if not part:
            raise EOFError("RCON connection closed")
        chunks.append(part)
        size -= len(part)
    return b"".join(chunks)


def read_packet(sock):
    (size,) = struct.unpack("<i", read_exact(sock, 4))
    if size < 10 or size > 65536:
        raise ValueError(f"unexpected RCON packet size {size}")
    data = read_exact(sock, size)
    req_id, kind = struct.unpack("<ii", data[:8])
    return req_id, kind, data[8:-2].decode("utf-8", errors="replace")


def main():
    port = int(sys.argv[1])
    command = sys.argv[2]
    password = os.environ.get("PK_RCON_PASSWORD", "pk-e2e-local-only")
    with socket.create_connection(("127.0.0.1", port), timeout=8) as sock:
        sock.sendall(packet(1, 3, password))
        auth_id, auth_kind, _ = read_packet(sock)
        if auth_id == -1:
            raise SystemExit("RCON authentication failed")
        if auth_id != 1 or auth_kind != 2:
            raise SystemExit(f"unexpected RCON auth response id={auth_id} kind={auth_kind}")
        sock.sendall(packet(2, 2, command))
        pieces = []
        while True:
            ready, _, _ = select.select([sock], [], [], 0.18 if pieces else 8)
            if not ready:
                break
            req_id, kind, body = read_packet(sock)
            if req_id != 2:
                raise SystemExit(f"unexpected RCON response id={req_id} kind={kind}")
            pieces.append(body)
        out = "".join(pieces)
    if "--json" in sys.argv[3:]:
        print(json.dumps({"port": port, "command": command, "response": out}, ensure_ascii=False))
    else:
        print(out)


if __name__ == "__main__":
    main()
