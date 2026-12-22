#!/usr/bin/env python3
"""
Servidor local (HTTP + WebSocket RFC 6455) para BROTE: LOS MÉDANOS (v16).
- Sin dependencias externas (solo Python 3 estándar). Funciona en Termux, Windows, Linux y Mac.
- Soporta reconexión automática del anfitrión (gracia de 25s sin botar a los jugadores).
- Informa la IP real de la red LAN al anfitrión aunque abra el juego desde 127.0.0.1.
Uso: python3 servidor_local.py [puerto]
"""

import base64
import hashlib
import json
import os
import socket
import struct
import sys
import threading
import time

PORT = int(sys.argv[1]) if len(sys.argv) > 1 else 8765
WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
BASE_DIR = os.path.dirname(os.path.abspath(__file__))
HOST_GRACE_SECONDS = 25.0

lock = threading.Lock()
host_sock = None
host_grace_timer = None
clients = {}  # addr -> sock


def get_local_ip():
    ip = "127.0.0.1"
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        ip = s.getsockname()[0]
        s.close()
    except Exception:
        try:
            ip = socket.gethostbyname(socket.gethostname())
        except Exception:
            pass
    return ip


def send_ws(sock, text):
    data = text.encode("utf-8")
    n = len(data)
    header = bytearray([0x81])
    if n < 126:
        header.append(n)
    elif n <= 65535:
        header.append(126)
        header.extend(struct.pack("!H", n))
    else:
        header.append(127)
        header.extend(struct.pack("!Q", n))
    try:
        sock.sendall(bytes(header) + data)
        return True
    except Exception:
        return False


def recv_exact(sock, n):
    buf = bytearray()
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            return None
        buf.extend(chunk)
    return bytes(buf)


def read_ws_frame(sock):
    hdr = recv_exact(sock, 2)
    if not hdr:
        return None, None
    b0, b1 = hdr[0], hdr[1]
    opcode = b0 & 0x0F
    masked = (b1 & 0x80) != 0
    length = b1 & 0x7F
    if length == 126:
        ext = recv_exact(sock, 2)
        if not ext:
            return None, None
        length = struct.unpack("!H", ext)[0]
    elif length == 127:
        ext = recv_exact(sock, 8)
        if not ext:
            return None, None
        length = struct.unpack("!Q", ext)[0]
    if length > 1024 * 1024:
        return None, None
    mask = recv_exact(sock, 4) if masked else b""
    payload = recv_exact(sock, length) if length else b""
    if payload is None:
        return None, None
    if masked:
        payload = bytes(b ^ mask[i & 3] for i, b in enumerate(payload))
    return opcode, payload


def serve_http_file(sock, path):
    clean = path.split("?")[0].lstrip("/") or "index.html"
    if ".." in clean:
        clean = "index.html"
    full = os.path.join(BASE_DIR, clean)
    if not os.path.isfile(full):
        resp = b"HTTP/1.1 404 Not Found\r\nContent-Length: 9\r\nConnection: close\r\n\r\nNot Found"
        sock.sendall(resp)
        return
    ctype = "text/html; charset=utf-8"
    if clean.endswith(".json"):
        ctype = "application/json; charset=utf-8"
    elif clean.endswith(".js"):
        ctype = "application/javascript; charset=utf-8"
    elif clean.endswith(".css"):
        ctype = "text/css; charset=utf-8"
    with open(full, "rb") as f:
        body = f.read()
    hdr = (
        f"HTTP/1.1 200 OK\r\n"
        f"Content-Type: {ctype}\r\n"
        f"Content-Length: {len(body)}\r\n"
        f"Cache-Control: no-store, no-cache, must-revalidate\r\n"
        f"Access-Control-Allow-Origin: *\r\n"
        f"Connection: close\r\n\r\n"
    ).encode("utf-8")
    sock.sendall(hdr + body)


def _expire_host_grace():
    global host_grace_timer
    with lock:
        host_grace_timer = None
        if host_sock is None:
            for cs in list(clients.values()):
                try:
                    cs.close()
                except Exception:
                    pass
            clients.clear()


def handle_conn(sock, addr_tuple):
    global host_sock, host_grace_timer
    addr = f"{addr_tuple[0]}:{addr_tuple[1]}"
    is_host = False
    registered_client = False
    try:
        sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_KEEPALIVE, 1)
    except Exception:
        pass
    try:
        raw = b""
        while b"\r\n\r\n" not in raw and len(raw) < 8192:
            ch = sock.recv(1024)
            if not ch:
                return
            raw += ch
        head_text = raw.decode("utf-8", errors="ignore")
        lines = head_text.split("\r\n")
        if not lines:
            return
        req_parts = lines[0].split(" ")
        path = req_parts[1] if len(req_parts) > 1 else "/"
        headers = {}
        for line in lines[1:]:
            if ":" in line:
                k, v = line.split(":", 1)
                headers[k.strip().lower()] = v.strip()

        ws_key = headers.get("sec-websocket-key")
        if not ws_key:
            serve_http_file(sock, path)
            return

        accept = base64.b64encode(hashlib.sha1((ws_key + WS_GUID).encode("utf-8")).digest()).decode("ascii")
        resp = (
            "HTTP/1.1 101 Switching Protocols\r\n"
            "Upgrade: websocket\r\n"
            "Connection: Upgrade\r\n"
            f"Sec-WebSocket-Accept: {accept}\r\n\r\n"
        ).encode("utf-8")
        sock.sendall(resp)

        is_host = "role=host" in path
        with lock:
            if is_host:
                if host_grace_timer:
                    host_grace_timer.cancel()
                    host_grace_timer = None
                if host_sock and host_sock is not sock:
                    try:
                        host_sock.close()
                    except Exception:
                        pass
                host_sock = sock
                send_ws(host_sock, json.dumps({"_sys": "info", "ip": get_local_ip(), "port": PORT}))
                for c_addr in list(clients.keys()):
                    send_ws(host_sock, json.dumps({"_sys": "join", "from": c_addr}))
            else:
                clients[addr] = sock
                registered_client = True
                if host_sock:
                    send_ws(host_sock, json.dumps({"_sys": "join", "from": addr}))

        while True:
            opcode, payload = read_ws_frame(sock)
            if opcode is None or opcode == 0x8:
                break
            if opcode == 0x9:
                try:
                    sock.sendall(bytes([0x8A, len(payload)]) + payload)
                except Exception:
                    break
                continue
            if opcode != 0x1:
                continue
            text = payload.decode("utf-8", errors="ignore")
            if text == '{"t":"ping"}':
                send_ws(sock, '{"t":"pong"}')
                continue
            if is_host:
                try:
                    pkt = json.loads(text)
                except Exception:
                    continue
                if isinstance(pkt, dict) and "_relay" in pkt:
                    target = pkt.get("to")
                    inner = pkt.get("data", "")
                    with lock:
                        if target:
                            cs = clients.get(target)
                            if cs:
                                send_ws(cs, inner)
                        else:
                            for cs in list(clients.values()):
                                send_ws(cs, inner)
                elif isinstance(pkt, dict) and pkt.get("_sys") == "close_room":
                    with lock:
                        for cs in list(clients.values()):
                            try:
                                cs.close()
                            except Exception:
                                pass
                        clients.clear()
            else:
                with lock:
                    if host_sock:
                        send_ws(host_sock, json.dumps({"_sys": "msg", "from": addr, "data": text}))
    except Exception:
        pass
    finally:
        try:
            sock.close()
        except Exception:
            pass
        with lock:
            if is_host and host_sock is sock:
                host_sock = None
                if host_grace_timer:
                    host_grace_timer.cancel()
                host_grace_timer = threading.Timer(HOST_GRACE_SECONDS, _expire_host_grace)
                host_grace_timer.daemon = True
                host_grace_timer.start()
            elif registered_client:
                clients.pop(addr, None)
                if host_sock:
                    send_ws(host_sock, json.dumps({"_sys": "left", "from": addr}))


def main():
    ip = get_local_ip()
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("0.0.0.0", PORT))
    srv.listen(16)
    print("=" * 56)
    print("  BROTE: LOS MÉDANOS - Servidor Local por IP (v16)")
    print("=" * 56)
    print(f"  Abre en ambos celulares:  http://{ip}:{PORT}")
    print(f"  IP para unirse:           {ip}   (Puerto: {PORT})")
    print("  Reconexión automática activa (gracia 25s).")
    print("  Presiona Ctrl+C para cerrar.")
    print("=" * 56)
    try:
        while True:
            csock, caddr = srv.accept()
            threading.Thread(target=handle_conn, args=(csock, caddr), daemon=True).start()
    except KeyboardInterrupt:
        print("\nServidor cerrado.")
    finally:
        srv.close()


if __name__ == "__main__":
    main()
