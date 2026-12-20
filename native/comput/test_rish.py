"""Host integration test of the native relay, including real SCM_RIGHTS and PTY.

The peer stands in for Android's Binder endpoint; this does not assert Android UID.
"""
import array
import os
import pathlib
import pty
import select
import socket
import struct
import subprocess
import tempfile
import threading
import time
import unittest
import uuid

SOURCE = pathlib.Path(__file__).with_name("rish.c")


def read_exact(sock, size):
    data = bytearray()
    while len(data) < size:
        chunk = sock.recv(size - len(data))
        if not chunk:
            raise EOFError("client disconnected")
        data.extend(chunk)
    return bytes(data)


def unpack_int(sock):
    return struct.unpack("!i", read_exact(sock, 4))[0]


def status(sock, code, message=b""):
    sock.sendall(struct.pack("!ii", code, len(message)) + message)


class Peer:
    def __init__(self, handler):
        self.name = "comput-test-" + uuid.uuid4().hex
        self.server = socket.socket(socket.AF_UNIX)
        self.server.bind("\0" + self.name)
        self.server.listen(1)
        self.server.settimeout(10)
        self.handler = handler
        self.error = None
        self.thread = threading.Thread(target=self.run, daemon=True)
        self.thread.start()

    def run(self):
        fds = []
        try:
            with self.server.accept()[0] as conn:
                conn.settimeout(10)
                data, ancillary, _, _ = conn.recvmsg(1, socket.CMSG_SPACE(3 * 4))
                assert len(data) == 1
                for level, typ, value in ancillary:
                    if level == socket.SOL_SOCKET and typ == socket.SCM_RIGHTS:
                        ints = array.array("i")
                        ints.frombytes(value[:len(value) - len(value) % ints.itemsize])
                        fds.extend(ints)
                assert len(fds) == 3
                args = [read_exact(conn, unpack_int(conn)).decode()
                        for _ in range(unpack_int(conn))]
                self.handler(conn, data[0], args, fds)
        except Exception as exc:
            self.error = exc
        finally:
            for fd in fds:
                try:
                    os.close(fd)
                except OSError:
                    pass
            self.server.close()

    def finish(self):
        self.thread.join(12)
        assert not self.thread.is_alive(), "mock peer timed out"
        if self.error:
            raise self.error


class RelayTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.temp = tempfile.TemporaryDirectory()
        cls.binary = pathlib.Path(cls.temp.name) / "rish"
        subprocess.run(["cc", "-std=c11", "-Wall", "-Wextra", "-Werror", "-O2",
                        str(SOURCE), "-o", str(cls.binary)], check=True)

    @classmethod
    def tearDownClass(cls):
        cls.temp.cleanup()

    def command(self, peer, args, **kwargs):
        return subprocess.run([str(self.binary), *args],
                              env={**os.environ, "SHEVERY_RISH_SOCKET": peer.name},
                              timeout=12, **kwargs)

    def test_missing_bridge_is_not_success(self):
        env = dict(os.environ)
        env.pop("SHEVERY_RISH_SOCKET", None)
        result = subprocess.run([str(self.binary), "-c", "id"], env=env,
                                capture_output=True, timeout=5)
        self.assertEqual(result.returncode, 1)
        self.assertIn(b"no active Shevery Termux session", result.stderr)
        self.assertEqual(result.stdout, b"")

    def test_command_streams_and_exact_exit_code(self):
        def handle(conn, tty, args, fds):
            self.assertEqual(tty, 0)
            self.assertEqual(args, ["-c", "printf 'out'; printf 'err' >&2; exit 37"])
            status(conn, 0)
            proc = subprocess.Popen(["/bin/sh", *args], stdin=fds[0],
                                    stdout=fds[1], stderr=fds[2])
            for fd in fds:
                os.close(fd)
            fds.clear()
            self.assertEqual(read_exact(conn, 1), b"\0")
            status(conn, proc.wait(timeout=5))

        peer = Peer(handle)
        result = self.command(peer, ["-c", "printf 'out'; printf 'err' >&2; exit 37"],
                              input=b"", capture_output=True)
        peer.finish()
        self.assertEqual((result.returncode, result.stdout, result.stderr), (37, b"out", b"err"))

    def test_large_full_duplex_does_not_deadlock(self):
        payload = b"z" * 250000
        def handle(conn, tty, args, fds):
            status(conn, 0)
            proc = subprocess.Popen(["/bin/cat"], stdin=fds[0], stdout=fds[1], stderr=fds[2])
            for fd in fds:
                os.close(fd)
            fds.clear()
            self.assertEqual(read_exact(conn, 1), b"\0")
            status(conn, proc.wait(timeout=5))
        peer = Peer(handle)
        result = self.command(peer, [], input=payload, capture_output=True)
        peer.finish()
        self.assertEqual(result.stdout, payload)
        self.assertEqual(result.returncode, 0)

    def test_explicit_failure_not_false_success(self):
        def handle(conn, tty, args, fds):
            status(conn, 1, b"Shevery must be running via ADB")
        peer = Peer(handle)
        result = self.command(peer, ["-c", "id"], input=b"", capture_output=True)
        peer.finish()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn(b"Shevery must be running via ADB", result.stderr)

    def test_interactive_pty_and_resize(self):
        import fcntl
        import termios
        def handle(conn, tty, args, fds):
            self.assertEqual(tty, 7)
            self.assertEqual(args, [])
            status(conn, 0)
            self.assertEqual(read_exact(conn, 1), b"\x01")
            self.assertEqual([unpack_int(conn) for _ in range(4)], [24, 80, 0, 0])
            os.write(fds[1], b"ready\r\n")
            payload = os.read(fds[0], 64)
            self.assertEqual(payload, b"id\n")
            os.write(fds[1], b"interactive output\r\n")
            for fd in fds:
                os.close(fd)
            fds.clear()
            self.assertEqual(read_exact(conn, 1), b"\0")
            status(conn, 0)

        peer = Peer(handle)
        master, slave = pty.openpty()
        fcntl.ioctl(slave, termios.TIOCSWINSZ, struct.pack("HHHH", 24, 80, 0, 0))
        old = termios.tcgetattr(slave)
        proc = subprocess.Popen([str(self.binary)], stdin=slave, stdout=slave, stderr=slave,
                                env={**os.environ, "SHEVERY_RISH_SOCKET": peer.name})
        try:
            data = b""
            deadline = time.monotonic() + 10
            while b"ready" not in data and time.monotonic() < deadline:
                if select.select([master], [], [], 0.2)[0]:
                    data += os.read(master, 4096)
            self.assertIn(b"ready", data)
            os.write(master, b"id\n")
            while b"interactive output" not in data and time.monotonic() < deadline:
                if select.select([master], [], [], 0.2)[0]:
                    data += os.read(master, 4096)
            self.assertIn(b"interactive output", data)
            self.assertEqual(proc.wait(timeout=5), 0)
            self.assertEqual(termios.tcgetattr(slave), old)
            peer.finish()
        finally:
            if proc.poll() is None:
                proc.kill()
                proc.wait()
            os.close(master)
            os.close(slave)


if __name__ == "__main__":
    unittest.main(verbosity=2)
