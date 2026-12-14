import os
import subprocess
import sys
import time
from socket import (
    AF_INET,
    MSG_WAITALL,
    SHUT_WR,
    SOCK_DGRAM,
    create_connection,
    inet_aton,
    socket,
)
from struct import pack, unpack

if not __debug__:
    sys.exit(
        "Run the smoke test without Python -O. / 运行冒烟测试时请勿使用 Python 的 -O 选项。"
    )


def checksum(buf):
    buf += b"\0" * (len(buf) % 2)
    total = sum(unpack("!%dH" % (len(buf) // 2), buf))
    while total >> 16:
        total = (total & 65535) + (total >> 16)
    return (~total) & 65535


src, dst = map(inet_aton, ("10.0.0.2", "10.0.2.2"))


def packet(proto, segment):
    h = pack("!BBHHHBBH4s4s", 69, 0, 20 + len(segment), 7, 0, 64, proto, 0, src, dst)
    return h[:10] + pack("!H", checksum(h)) + h[12:] + segment


def udp(port, data):
    return packet(17, pack("!HHHH", 33442, port, len(data) + 8, 0) + data)


def tcp(port, seq, ack, fl, data=b""):
    t = pack("!HHIIBBHHH", 33441, port, seq, ack, 80, fl, 32768, 0, 0) + data
    check = checksum(src + dst + pack("!BBH", 0, 6, len(t)) + t)
    return packet(6, t[:16] + pack("!H", check) + t[18:])


def getip(f):
    start = f.read(20)
    assert len(start) == 20 and start[12:20] == dst + src and checksum(start) == 0
    return start + f.read(int.from_bytes(start[2:4], "big") - 20)


with socket() as temp:
    temp.bind(("127.0.0.1", 0))
    addr = temp.getsockname()
relay = subprocess.Popen(
    [
        os.path.join(os.environ["GNIREHTET_LINUX"], "gnirehtet"),
        "relay",
        "-p",
        str(addr[1]),
    ]
)
try:
    for _ in range(60):
        if relay.poll() is not None:
            raise RuntimeError("Relay exited / 中继程序已退出")
        try:
            s = create_connection(addr, 3)
            break
        except ConnectionRefusedError:
            time.sleep(0.05)
    else:
        raise RuntimeError("Relay startup timed out / 中继程序启动超时")
    with (
        s,
        s.makefile("rb") as f,
        socket(AF_INET, SOCK_DGRAM) as u,
        socket() as listener,
    ):
        assert f.read(4) == bytes(4)
        print("PASS · Client ID 0 / 通过 · 客户端 ID 为 0")
        u.bind(("127.0.0.1", 0))
        u.settimeout(3)
        payload = b"wireless-gnirehtet-udp"
        s.sendall(udp(u.getsockname()[1], payload))
        data, peer = u.recvfrom(512)
        assert data == payload
        u.sendto(data, peer)
        response = getip(f)
        assert response[9] == 17 and response[28:] == payload
        print("PASS · UDP round trip / 通过 · UDP 往返通信")
        listener.bind(("127.0.0.1", 0))
        listener.listen()
        listener.settimeout(3)
        port = listener.getsockname()[1]
        s.sendall(tcp(port, 100, 0, 2))
        with listener.accept()[0] as c:
            c.settimeout(3)
            resp = getip(f)
            assert (
                resp[9] == 6
                and resp[33] & 18 == 18
                and int.from_bytes(resp[28:32], "big") == 101
            )
            ack = (int.from_bytes(resp[24:28], "big") + 1) % 2**32
            s.sendall(tcp(port, 101, ack, 16))
            msg = b"wireless-gnirehtet-tcp"
            s.sendall(tcp(port, 101, ack, 24, msg))
            data = c.recv(len(msg), MSG_WAITALL)
            assert data == msg
            c.sendall(data)
            for _ in range(3):
                resp = getip(f)
                if resp[20 + (resp[32] >> 4) * 4 :] == msg:
                    break
            else:
                raise RuntimeError("Missing TCP response / 未收到 TCP 响应")
            print("PASS · TCP round trip / 通过 · TCP 往返通信")
            # Drain the tunnel before the echo endpoint queues a final TCP FIN.
            # 在回显端将最后一个 TCP FIN 放入队列前，读完隧道中的剩余数据。
            s.shutdown(SHUT_WR)
            f.read()
    with create_connection(addr, 2) as s:
        assert s.makefile("rb").read(4) == bytes([0, 0, 0, 1])
        print("PASS · Reconnected with client ID 1 / 通过 · 重新连接后客户端 ID 为 1")
finally:
    relay.terminate()
    relay.wait(timeout=3)
