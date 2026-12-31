"""One approved Linux command. Only its temporary reader survives SSH EOF."""
import codecs
import ctypes
import errno
import hashlib
import json
import os
import re
import select
import signal
import socket
import struct
import subprocess
import sys
import time


CAPACITY = 1024 * 1024
RETAIN_SECONDS = 120
STOP_SECONDS = 2
STREAMS = ("stdout", "stderr")
PR_SET_CHILD_SUBREAPER = 36


def encode(value):
    return json.dumps(value, separators=(",", ":")).encode("ascii")


def error(status, ident):
    return dict(status=status, command_id=ident, ok=False, state="unconfirmed",
                terminationConfirmed=False, timedOut=False, outputRead=False)


def number(data, key, minimum, maximum):
    value = data.get(key)
    return type(value) is int and minimum <= value <= maximum


def valid(data, ident, control=False):
    if not isinstance(data, dict) or data.get("command_id") != ident:
        return False
    op = data.get("op")
    if op == "shell_stop":
        return len(data) == 2
    if not number(data, "wait_ms", 0, 30000):
        return False
    if op == "shell_output":
        return (len(data) == 6 and data.get("stream") in STREAMS
                and number(data, "offset", 0, (1 << 64) - 1)
                and number(data, "limit_bytes", 4, 16384))
    if op != "shell":
        return False
    if control:
        # The local control protocol has no field for executing more work.
        return len(data) == 3
    command = data.get("command")
    root = data.get("directory", "")
    return (len(data) == 5 + ("directory" in data) and number(data, "timeout_ms", 1000, 600000)
            and isinstance(root, str) and "\0" not in root
            and isinstance(command, str) and command.strip() and "\0" not in command
            and len(command.encode()) <= 65536)


class Capture:
    """Keep a stable prefix and a moving tail, counting discarded raw bytes."""
    def __init__(self):
        self.total = 0
        self.head = bytearray()
        self.tail = bytearray()

    def append(self, data):
        self.total += len(data)
        keep = CAPACITY // 2
        take = min(len(data), keep - len(self.head))
        self.head.extend(data[:take])
        self.tail.extend(data[take:])
        if len(self.tail) > keep:
            del self.tail[:-keep]

    def page(self, offset, limit, finished):
        begin = self.total - len(self.tail)
        start = offset
        if start < len(self.head):
            raw = self.head[start:start + limit]
            if begin == len(self.head):
                raw.extend(self.tail[:limit - len(raw)])
        else:
            start = max(begin, start)
            raw = self.tail[start - begin:start - begin + limit]
        # If the gap cuts a character, resume at the first complete one.
        if begin > len(self.head) and start == begin:
            while start - begin < 3 and self.tail[start - begin] & 0xc0 == 0x80:
                start += 1
            raw = self.tail[start - begin:start - begin + limit]
        final = finished and start + len(raw) == self.total
        text, consumed = codecs.utf_8_decode(raw, "replace", final)
        if start + len(raw) == len(self.head) < begin and consumed == 0:
            # Incomplete bytes just before a gap can never be decoded.
            rest = self.page(begin, limit, finished)
            rest["skippedBytes"] = rest["offset"] - offset
            return rest
        return dict(text=text, offset=start, nextOffset=start + consumed,
                    totalBytes=self.total, skippedBytes=start - offset)

    def preview(self, finished):
        page = self.page(0, 4096, finished)
        return page["text"], dict(totalBytes=self.total,
                                  storedBytes=len(self.head) + len(self.tail),
                                  omittedBytes=self.total - page["nextOffset"])


class Job:
    def __init__(self, plan):
        self.ident = plan["command_id"]
        self.streams = {name: Capture() for name in STREAMS}
        self.pipes = {}
        self.deadline = time.monotonic() + plan["timeout_ms"] / 1000
        self.ended = None
        self.reason = None
        self.exit_code = None
        self.state = "running"
        try:
            # Reap only this command's descendants, without relying on PID 1
            # in the SSH host's process namespace.
            if ctypes.CDLL(None).prctl(PR_SET_CHILD_SUBREAPER, 1, 0, 0, 0) != 0:
                raise OSError("subreaper")
            self.proc = subprocess.Popen(
                [b"/bin/sh", b"-c", plan["command"].encode()],
                stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                bufsize=0, start_new_session=True,
                cwd=os.path.join(os.path.expanduser("~"), plan.get("directory", "")))
        except OSError:
            self.finish("failed_to_start")
            return
        self.pipes = {getattr(self.proc, name): self.streams[name] for name in STREAMS}

    def read(self, pipe):
        data = os.read(pipe.fileno(), 65536)
        if data:
            self.pipes[pipe].append(data)
        else:
            del self.pipes[pipe]
            pipe.close()

    def finish(self, state):
        self.state = state
        self.ended = time.monotonic()
        self.deadline = self.ended + RETAIN_SECONDS
        for pipe in self.pipes:
            pipe.close()
        self.pipes.clear()

    def stop(self, reason):
        if self.ended is not None or self.reason is not None:
            return
        # Signal once, before reaping the leader. A late stop must never
        # target an unrelated process group that reused the numeric PID.
        self.reason = reason
        self.deadline = time.monotonic() + STOP_SECONDS
        try:
            os.killpg(self.proc.pid, signal.SIGKILL)
        except ProcessLookupError:
            pass
        except PermissionError:
            self.finish("unconfirmed")

    def advance(self):
        if self.ended is not None:
            return
        if self.reason is None:
            exit_info = None
            if not self.pipes:
                exit_info = os.waitid(os.P_PID, self.proc.pid, os.WEXITED | os.WNOHANG | os.WNOWAIT)
            if exit_info and exit_info.si_pid == self.proc.pid:
                self.stop("exited")
            elif time.monotonic() >= self.deadline:
                self.stop("timed_out")
            else:
                return
        self.exit_code = self.proc.poll()
        if self.exit_code is not None and not self.pipes:
            # Adopted grandchildren can otherwise remain zombies in the
            # group even after the shell has gone, notably in containers.
            try:
                while os.waitpid(-self.proc.pid, os.WNOHANG)[0]:
                    pass
            except ChildProcessError:
                pass
            try:
                os.killpg(self.proc.pid, 0)
            except ProcessLookupError:
                self.finish(self.reason)
                return
            except PermissionError:
                self.finish("unconfirmed")
                return
        if time.monotonic() >= self.deadline:
            self.finish("unconfirmed")

    def receipt(self, request):
        op = request["op"]
        ok = (self.state == "running" or self.state == "exited" and self.exit_code == 0
              or self.state == "stopped" and op == "shell_stop")
        finished = self.ended is not None
        result = dict(status="ok", command_id=self.ident, state=self.state, ok=ok,
                      timedOut=self.reason == "timed_out",
                      terminationConfirmed=finished and self.state != "unconfirmed")
        if self.exit_code is not None and self.exit_code >= 0:
            result["exitCode"] = self.exit_code
        if op == "shell_output":
            name = request["stream"]
            result.update(stream=name, outputRead=True)
            result.update(self.streams[name].page(request["offset"], request["limit_bytes"], finished))
        elif op == "shell":
            for name, stream in self.streams.items():
                result[name], result[name + "Info"] = stream.preview(finished)
        return result


def same_account(peer):
    fmt = "iII"
    raw = peer.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, struct.calcsize(fmt))
    return struct.unpack(fmt, raw)[1] == os.geteuid()


def reply(peer, response):
    with peer:
        try:
            peer.setblocking(False)
            peer.send(encode(response))
        except OSError:
            # The SSH reader can go away at any moment. The command and its
            # captured bytes belong to the job, not to this reader.
            pass


def accept(listener, job, waiting):
    try:
        peer, _ = listener.accept()
    except (BlockingIOError, ConnectionAbortedError):
        return
    try:
        if not same_account(peer):
            peer.close()
            return
        peer.settimeout(0.1)
        request = json.loads(peer.recv(1024))
        if not valid(request, job.ident, control=True):
            peer.close()
            return
        # A full set of waiting reads must still leave room for the stop.
        stop = request["op"] == "shell_stop"
        if len(waiting) >= (33 if stop else 32):
            reply(peer, error("busy", job.ident))
            return
        if stop:
            job.stop("stopped")
            until = job.deadline
        else:
            until = time.monotonic() + request["wait_ms"] / 1000
        waiting[peer] = (request, until)
    except (ValueError, RecursionError, OSError):
        peer.close()


def supervise(listener, job):
    # Pending readers never block draining either pipe or accepting a stop.
    waiting = {}
    try:
        while True:
            job.advance()
            now = time.monotonic()
            wake = job.deadline
            for peer, (request, until) in list(waiting.items()):
                if job.ended is not None or now >= until:
                    del waiting[peer]
                    reply(peer, job.receipt(request))
                else:
                    wake = min(wake, until)
            if job.ended is not None and now >= job.deadline:
                return
            if job.ended is None and (not job.pipes or job.reason):
                wake = min(wake, now + 0.025)
            ready, _, _ = select.select([listener, *job.pipes], [], [], max(0, wake - now))
            for source in ready:
                if source is listener:
                    accept(listener, job, waiting)
                elif source in job.pipes:
                    job.read(source)
    finally:
        job.stop("unconfirmed")


def launch(address, plan):
    with socket.socket(socket.AF_UNIX, socket.SOCK_SEQPACKET) as listener:
        try:
            listener.bind(address)
        except OSError as failure:
            if failure.errno == errno.EADDRINUSE:
                return False
            raise
        listener.listen(16)
        listener.setblocking(False)
        # Acquire the address before forking; no race with the first query
        # and only the winning launch can ever reach Popen for this address.
        signal.signal(signal.SIGHUP, signal.SIG_IGN)
        if os.fork():
            return True
        try:
            os.setsid()
            signal.signal(signal.SIGHUP, signal.SIG_DFL)
            signal.signal(signal.SIGCHLD, signal.SIG_DFL)
            sink = os.open(os.devnull, os.O_RDWR)
            for fd in (0, 1, 2):
                os.dup2(sink, fd)
            os.closerange(3, listener.fileno())
            os.closerange(listener.fileno() + 1, os.sysconf("SC_OPEN_MAX"))
            job = Job(plan)
            del plan["command"]
            supervise(listener, job)
        finally:
            os._exit(0)


def handle(plan, ident):
    # Abstract names are visible to local users. The raw random capability
    # stays in stdin and in messages exchanged with the same Unix user.
    address = b"\0dalapp-command-" + hashlib.sha256(ident.encode()).hexdigest().encode()
    launching = plan["op"] == "shell"
    if launching:
        if not launch(address, plan):
            return error("busy", ident)
        plan = dict(op="shell", command_id=ident, wait_ms=plan["wait_ms"])
    with socket.socket(socket.AF_UNIX, socket.SOCK_SEQPACKET) as peer:
        peer.settimeout(3)
        try:
            peer.connect(address)
        except ConnectionRefusedError:
            return error("unconfirmed" if launching else "missing", ident)
        if not same_account(peer):
            return error("unconfirmed", ident)
        peer.send(encode(plan))
        peer.settimeout(4 + plan.get("wait_ms", 0) / 1000)
        return json.loads(peer.recv(128 * 1024))


def read_timeout(signum, frame):
    raise TimeoutError


def main():
    ident = None
    try:
        signal.signal(signal.SIGALRM, read_timeout)
        signal.alarm(15)
        try:
            frame = sys.stdin.buffer.readline(512 * 1024)
        finally:
            signal.alarm(0)
        if not frame.endswith(b"\n"):
            return error("invalid", ident)
        plan = json.loads(frame)
        token = plan.get("command_id") if isinstance(plan, dict) else None
        if not isinstance(token, str) or not re.fullmatch("[0-9a-f]{64}", token):
            return error("invalid", ident)
        ident = token
        if not valid(plan, ident):
            return error("invalid", ident)
    except (OSError, ValueError, RecursionError):
        return error("invalid", ident)
    try:
        return handle(plan, ident)
    except (OSError, ValueError, RecursionError):
        return error("unconfirmed", ident)


if __name__ == "__main__":
    print(encode(main()).decode("ascii"), flush=True)
