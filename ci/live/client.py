"""Short-lived, loopback-only offline player. No account, chat or admin privileges."""
import json
import socket
import threading
import struct
import uuid


def varint(number):
    out = bytearray()
    while number >= 128:
        out.append((number & 127) | 128)
        number >>= 7
    out.append(number)
    return bytes(out)


def read_int(stream):
    value = 0
    for shift in range(0, 35, 7):
        byte = stream.read(1)
        if not byte:
            raise EOFError("server closed player connection")
        value |= (byte[0] & 127) << shift
        if byte[0] < 128:
            return value
    raise ValueError("oversize varint")


def string(value):
    data = value.encode()
    return varint(len(data)) + data


def play(root, controls, username="PerkTester"):
    import io
    packets = json.loads((root / "packets.json").read_text())
    version = json.loads((root / "version.json").read_text())
    protocol = version["protocol_version"]
    phase = "login"
    loaded = False
    with socket.create_connection(("127.0.0.1", 25565), timeout=30) as sock:
        stream = sock.makefile("rb")

        lock = threading.Lock()

        def send(number, data=b""):
            data = varint(number) + data
            with lock:
                sock.sendall(varint(len(data)) + data)

        def reply(name, data=b""):
            send(packets[phase]["serverbound"]["minecraft:" + name]["protocol_id"], data)

        def interact(cue):
            if cue != "respawn":
                raise ValueError(cue)
            reply("client_command", varint(0))

        send(0, varint(protocol) + string("127.0.0.1") + struct.pack(">H", 25565) + varint(2))
        send(0, string(username) + uuid.UUID(int=1 if username == "PerkTester" else 2).bytes)
        names = {state: {p["protocol_id"]: key.split(":")[-1]
                         for key, p in packets[state]["clientbound"].items()}
                 for state in ("login", "configuration", "play")}
        while True:
            size = read_int(stream)
            if not 0 < size <= 8388608:
                raise ValueError(size)
            data = io.BytesIO(stream.read(size))
            packet = names[phase][read_int(data)]
            if "disconnect" in packet:
                raise RuntimeError(data.read(500))
            if phase == "login":
                if packet == "apply_options":
                    reply("options_applied")
                elif packet == "login_finished":
                    reply("login_acknowledged")
                    phase = "configuration"
                else:
                    raise RuntimeError(packet)
            elif packet == "select_known_packs":
                reply("select_known_packs", varint(0))
            elif packet == "finish_configuration":
                reply("finish_configuration")
                phase = "play"
                controls.put(interact)
            elif packet == "keep_alive":
                reply("keep_alive", data.read())
            elif packet == "respawn":
                loaded = False
            elif packet == "player_position":
                ack = varint(read_int(data))
                position = data.read(24)
                print("Player position", struct.unpack(">ddd", position), "bytes", size, flush=True)
                if version["id"].startswith("26."):
                    # 26.3+ echoes XYZ and yaw/pitch for our absolute teleports.
                    data.read(24)  # velocity
                    ack += position + data.read(8)
                reply("accept_teleportation", ack)
                if not loaded:
                    reply("player_loaded")
                    loaded = True
