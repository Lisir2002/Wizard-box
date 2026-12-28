#!/usr/bin/env python3
"""Phase 0 宿主验证：启动 aarch64 QEMU，验证直接内核启动、9p、virtio-serial 握手、
QMP 动态 hostfwd、guest HTTP 转发与 exec.run RTT，并写 phase0-report.json。"""
from __future__ import annotations

import argparse
import json
import os
import shutil
import signal
import socket
import struct
import subprocess
import sys
import time
import urllib.request
from pathlib import Path

MAGIC = b"WAG1"
TYPE_HELLO = 1
TYPE_HELLO_ACK = 2
TYPE_REQUEST = 3
TYPE_RESPONSE = 4
TYPE_PING = 8
TYPE_PONG = 9


def pack_frame(typ: int, req_id: int, payload: bytes) -> bytes:
    return struct.pack(">4sBBHIIII", MAGIC, 1, typ, 0, req_id, 0, 0, len(payload)) + payload


def recv_exact(sock: socket.socket, n: int) -> bytes:
    buf = b""
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            raise EOFError("socket closed")
        buf += chunk
    return buf


def recv_frame(sock: socket.socket) -> tuple[int, int, bytes]:
    hdr = recv_exact(sock, 24)
    magic, version, typ, flags, req_id, stream_id, seq, plen = struct.unpack(">4sBBHIIII", hdr)
    if magic != MAGIC or version != 1:
        raise ValueError(f"bad frame header magic={magic!r} version={version}")
    if plen > (1 << 20):
        raise ValueError(f"payload too large: {plen}")
    return typ, req_id, recv_exact(sock, plen)


class Qmp:
    def __init__(self, path: Path, timeout: float = 5.0):
        self.sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        self.sock.settimeout(timeout)
        self.sock.connect(str(path))
        self.file = self.sock.makefile("rwb")
        self.greeting = json.loads(self.file.readline())
        self._cmd("qmp_capabilities")

    def _cmd(self, cmd: str, args: dict | None = None) -> dict:
        msg = {"execute": cmd}
        if args:
            msg["arguments"] = args
        self.file.write((json.dumps(msg) + "\n").encode())
        self.file.flush()
        while True:
            line = self.file.readline()
            if not line:
                raise EOFError("QMP closed")
            obj = json.loads(line)
            if "event" in obj:
                continue
            if "error" in obj:
                raise RuntimeError(f"QMP {cmd} failed: {obj['error']}")
            return obj.get("return", {})

    def command(self, cmd: str, args: dict | None = None):
        return self._cmd(cmd, args)

    def hmp(self, line: str):
        return self._cmd("human-monitor-command", {"command-line": line})

    def close(self):
        try:
            self.file.close()
            self.sock.close()
        except OSError:
            pass


def wait_for(predicate, timeout: float, interval: float = 0.2, what: str = "condition"):
    deadline = time.time() + timeout
    last = None
    while time.time() < deadline:
        last = predicate()
        if last:
            return last
        time.sleep(interval)
    raise TimeoutError(f"timeout waiting for {what}")


def make_disk(path: Path, size_mb: int, label: str, src_dir: Path | None = None):
    if path.exists():
        path.unlink()
    with open(path, "wb") as f:
        f.truncate(size_mb * 1024 * 1024)
    cmd = ["mke2fs", "-q", "-t", "ext4", "-F", "-L", label]
    if src_dir is not None:
        cmd += ["-d", str(src_dir)]
    cmd.append(str(path))
    subprocess.run(cmd, check=True)


def http_get_json(url: str, timeout: float = 3.0) -> dict:
    with urllib.request.urlopen(url, timeout=timeout) as r:
        return json.loads(r.read().decode())


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--qemu", required=True)
    ap.add_argument("--kernel", required=True)
    ap.add_argument("--initrd", required=True)
    ap.add_argument("--out-dir", required=True)
    ap.add_argument("--boot-timeout", type=float, default=90.0)
    ap.add_argument("--memory", type=int, default=2048)
    ap.add_argument("--vcpu", type=int, default=2)
    args = ap.parse_args()

    out = Path(args.out_dir).resolve()
    if out.exists():
        shutil.rmtree(out)
    run = out / "run"
    share = out / "hostshare"
    data_root = out / "data-root"
    for d in (run, share, data_root):
        d.mkdir(parents=True, exist_ok=True)
    (share / "phase0-share.txt").write_text("wizard phase0 shared workspace\n", encoding="utf-8")
    (data_root / ".wmb-data").write_text("phase0\n", encoding="utf-8")

    data_img = out / "data.ext4"
    sys_img = out / "system.ext4"
    make_disk(data_img, 32, "wmb-data", data_root)
    make_disk(sys_img, 16, "wmb-system")

    serial = out / "serial.log"
    qemu_log = out / "qemu.log"
    qmp_sock = run / "qmp.sock"
    agent_sock = run / "agent.sock"
    pidfile = run / "vm.pid"

    argv = [
        args.qemu,
        "-machine", "virt",
        "-accel", "tcg,thread=multi,tb-size=256",
        "-cpu", "max,pauth-impdef=on",
        "-smp", str(args.vcpu),
        "-m", str(args.memory),
        "-kernel", str(Path(args.kernel).resolve()),
        "-initrd", str(Path(args.initrd).resolve()),
        "-append", "console=ttyAMA0 rdinit=/init net.ifnames=0 mitigations=off arm64.nompam",
        "-drive", f"if=none,id=sys,file={sys_img},format=raw,cache=writeback,discard=unmap,aio=threads",
        "-device", "virtio-blk-device,drive=sys",
        "-drive", f"if=none,id=data,file={data_img},format=raw,cache=writeback,discard=unmap,aio=threads",
        "-device", "virtio-blk-device,drive=data",
        "-netdev", "user,id=net0,net=10.0.2.0/24,host=10.0.2.2,dhcpstart=10.0.2.15",
        "-device", "virtio-net-device,netdev=net0",
        "-virtfs", f"local,path={share},mount_tag=hostshare,security_model=none,id=hostshare",
        "-chardev", f"socket,id=agent,path={agent_sock},server=on,wait=off",
        "-device", "virtio-serial-device",
        "-device", "virtserialport,chardev=agent,name=org.wizard.agent",
        "-device", "virtio-rng-device",
        "-device", "virtio-balloon-device",
        "-display", "none",
        "-serial", f"file:{serial}",
        "-qmp", f"unix:{qmp_sock},server=on,wait=off",
        "-pidfile", str(pidfile),
    ]
    report: dict = {"argv": argv, "startedAt": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())}
    t0 = time.monotonic()
    qlog = open(qemu_log, "wb")
    proc = subprocess.Popen(argv, stdout=qlog, stderr=subprocess.STDOUT, stdin=subprocess.DEVNULL)
    report["pid"] = proc.pid
    qmp = None
    agent = None
    ok = False
    try:
        wait_for(lambda: qmp_sock.exists(), 10, what="qmp socket")
        qmp = Qmp(qmp_sock)
        report["qmpGreeting"] = qmp.greeting
        report["qmpCapabilities"] = True
        report["queryStatusBoot"] = qmp.command("query-status")
        report["vmStateBoot"] = qmp.command("query-status").get("status")

        wait_for(
            lambda: serial.exists() and "WMB_PHASE0_READY" in serial.read_text(errors="replace"),
            args.boot_timeout,
            what="guest READY marker",
        )
        report["bootMs"] = int((time.monotonic() - t0) * 1000)
        report["serialReady"] = [l for l in serial.read_text(errors="replace").splitlines() if "WMB_PHASE0" in l]
        if "host_mount=ok" not in serial.read_text(errors="replace") or "data_mount=ok" not in serial.read_text(errors="replace") or "share_mark=ok" not in serial.read_text(errors="replace"):
            raise RuntimeError("guest mount checks failed: " + repr(report["serialReady"]))

        # QMP 动态 hostfwd 到 guest :8080 的 HTTP 状态页（宿主环境可能占用固定端口，先取空闲端口）
        with socket.socket() as probe:
            probe.bind(("127.0.0.1", 0))
            host_port = probe.getsockname()[1]
        hmp_add = qmp.hmp(f"hostfwd_add net0 tcp:127.0.0.1:{host_port}-:8080")
        report["hostfwdAdd"] = hmp_add
        wait_for(lambda: _try_http(host_port), 10, what="guest http via hostfwd")
        report["guestHttp"] = http_get_json(f"http://127.0.0.1:{host_port}/phase0")
        report["hostfwdRemove"] = qmp.hmp(f"hostfwd_remove net0 tcp:127.0.0.1:{host_port}")
        report["httpAfterRemove"] = _try_http(host_port) is None

        # virtio-serial guest agent：HELLO / PING / exec.run
        wait_for(lambda: agent_sock.exists(), 5, what="agent chardev socket")
        agent = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        agent.settimeout(5)
        agent.connect(str(agent_sock))
        t_hello = time.monotonic()
        agent.sendall(pack_frame(TYPE_HELLO, 1, b'{"protocol":1,"clientVersion":"phase0"}'))
        typ, rid, payload = recv_frame(agent)
        report["agentHelloType"] = typ
        report["agentHelloMs"] = int((time.monotonic() - t_hello) * 1000)
        if typ != TYPE_HELLO_ACK or rid != 1:
            raise RuntimeError(f"unexpected HELLO_ACK type={typ} rid={rid}")
        report["agentHello"] = json.loads(payload)
        if not report["agentHello"].get("workspaceMounted") or not report["agentHello"].get("dataMounted"):
            raise RuntimeError("agent reports mounts not ready")

        agent.sendall(pack_frame(TYPE_PING, 2, b"phase0-ping"))
        typ, rid, payload = recv_frame(agent)
        report["agentPong"] = {"type": typ, "requestId": rid, "payload": payload.decode(errors="replace")}

        t_req = time.monotonic()
        req = {"method": "exec.run", "params": {"argv": ["/bin/uname", "-a"], "timeoutMs": 8000}}
        agent.sendall(pack_frame(TYPE_REQUEST, 3, json.dumps(req).encode()))
        typ, rid, payload = recv_frame(agent)
        report["agentExecMs"] = int((time.monotonic() - t_req) * 1000)
        if typ != TYPE_RESPONSE or rid != 3:
            raise RuntimeError(f"unexpected exec response type={typ} rid={rid}")
        report["agentExec"] = json.loads(payload)
        if not report["agentExec"].get("ok"):
            raise RuntimeError("agent exec failed")

        report["balloon"] = qmp.command("balloon", {"value": 1536 * 1024 * 1024})
        report["queryStatusRun"] = qmp.command("query-status")
        report["pidAlive"] = proc.poll() is None
        ok = True
    except Exception as exc:
        report["error"] = f"{type(exc).__name__}: {exc}"
        err_serial = serial.read_text(errors="replace")[-4000:] if serial.exists() else ""
        report["serialTail"] = err_serial
        if qemu_log.exists():
            report["qemuLogTail"] = qemu_log.read_text(errors="replace")[-2000:]
    finally:
        if agent:
            try:
                agent.close()
            except OSError:
                pass
        if qmp:
            try:
                qmp.command("quit")
            except Exception:
                pass
            qmp.close()
        try:
            proc.wait(timeout=5)
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.wait(timeout=5)
        qlog.close()
        report["exitCode"] = proc.returncode
        report["totalMs"] = int((time.monotonic() - t0) * 1000)
        report["ok"] = ok
        (out / "phase0-report.json").write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps(report, ensure_ascii=False, indent=2))
    return 0 if ok else 1


def _try_http(port: int):
    try:
        return http_get_json(f"http://127.0.0.1:{port}/phase0", timeout=0.6)
    except Exception:
        return None


if __name__ == "__main__":
    sys.exit(main())
