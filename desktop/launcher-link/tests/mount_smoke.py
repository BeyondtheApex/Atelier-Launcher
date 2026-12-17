"""Exercise stdio -> tray -> SSH/SFTP -> directory mount on Windows with WinFsp."""

import argparse
import base64
import errno
import hashlib
import json
import os
from pathlib import Path
import socket
import subprocess
import tempfile
import threading
import uuid

import paramiko


class ScratchSftp(paramiko.SFTPServerInterface):
    def __init__(self, server, root):
        super().__init__(server)
        self.root = root

    def path(self, name):
        result = (self.root / name.lstrip("/")).resolve()
        if not result.is_relative_to(self.root):
            raise PermissionError(errno.EACCES, name)
        return result

    def stat(self, name):
        try:
            return paramiko.SFTPAttributes.from_stat(self.path(name).stat())
        except OSError as error:
            return paramiko.SFTPServer.convert_errno(error.errno)

    lstat = stat

    def list_folder(self, name):
        try:
            return [
                paramiko.SFTPAttributes.from_stat(path.stat(), path.name)
                for path in self.path(name).iterdir()
            ]
        except OSError as error:
            return paramiko.SFTPServer.convert_errno(error.errno)

    def open(self, name, flags, _attrs):
        try:
            descriptor = os.open(self.path(name), flags | os.O_BINARY, 0o600)
            mode = "r+b" if flags & os.O_RDWR else "wb" if flags & os.O_WRONLY else "rb"
            handle = paramiko.SFTPHandle(flags)
            handle.readfile = handle.writefile = os.fdopen(descriptor, mode)
            return handle
        except OSError as error:
            return paramiko.SFTPServer.convert_errno(error.errno)

    def chattr(self, name, attrs):
        try:
            if attrs.st_size is not None:
                os.truncate(self.path(name), attrs.st_size)
            return paramiko.SFTP_OK
        except OSError as error:
            return paramiko.SFTPServer.convert_errno(error.errno)

    def remove(self, name):
        try:
            self.path(name).unlink()
            return paramiko.SFTP_OK
        except OSError as error:
            return paramiko.SFTPServer.convert_errno(error.errno)

    def rename(self, old, new):
        try:
            self.path(old).rename(self.path(new))
            return paramiko.SFTP_OK
        except OSError as error:
            return paramiko.SFTPServer.convert_errno(error.errno)


class Connection(paramiko.ServerInterface):
    def __init__(self, fixture):
        self.fixture = fixture
        self.user = None

    def check_auth_password(self, username, password):
        if password != self.fixture.secret or username not in ("launcher-link", "workspace"):
            return paramiko.AUTH_FAILED
        self.user = username
        return paramiko.AUTH_SUCCESSFUL

    def check_channel_request(self, kind, _channel_id):
        return paramiko.OPEN_SUCCEEDED if kind == "session" else paramiko.OPEN_FAILED_ADMINISTRATIVELY_PROHIBITED

    def check_channel_exec_request(self, channel, command):
        if self.user != "launcher-link" or command != b"launcher-link-rpc":
            return False
        threading.Thread(target=self.run_rpc, args=(channel,), daemon=True).start()
        return True

    def run_rpc(self, channel):
        with channel.makefile("rb") as stream:
            size = int.from_bytes(stream.read(4), "big")
            request = json.loads(stream.read(size))
            reply = self.fixture.reply(request["method"], request["arguments"])
            channel.sendall(json.dumps(reply).encode())
            channel.send_exit_status(0)
            channel.close()


class Fixture:
    def __init__(self, root):
        self.root = root
        self.secret = uuid.uuid4().hex
        self.device = str(uuid.uuid4())
        self.project = str(uuid.uuid4())
        self.second = str(uuid.uuid4())
        self.shared = {self.project, self.second}
        self.lease = None
        self.prepares = 0
        self.key = paramiko.RSAKey.generate(2048)
        self.connected = threading.Event()
        self.listener = socket.socket()
        self.listener.bind(("127.0.0.1", 0))
        self.listener.listen()
        self.port = self.listener.getsockname()[1]
        threading.Thread(target=self.accept, daemon=True).start()

    def accept(self):
        while True:
            client, _ = self.listener.accept()
            transport = paramiko.Transport(client)
            transport.get_security_options().kex = ("diffie-hellman-group14-sha256",)
            transport.add_server_key(self.key)
            transport.set_subsystem_handler("sftp", paramiko.SFTPServer, ScratchSftp, self.root)
            transport.start_server(server=Connection(self))
            threading.Thread(target=self.drain, args=(transport,), daemon=True).start()

    @staticmethod
    def drain(transport):
        channels = []
        while transport.is_active():
            channel = transport.accept(1)
            if channel is not None:
                channels.append(channel)
            channels = [channel for channel in channels if not channel.closed]

    def pairing(self):
        digest = hashlib.sha256(self.key.asbytes()).digest()
        return {
            "id": self.device, "name": "Mount fixture", "secret": self.secret,
            "fingerprint": "SHA256:" + base64.b64encode(digest).decode().rstrip("="),
            "addresses": ["127.0.0.1"], "port": self.port,
        }

    def reply(self, method, args):
        if method == "device.status":
            self.connected.set()
        project = args.get("projectId")
        if method == "projects.list":
            return {"result": [{"id": key} for key in sorted(self.shared)]}
        if method not in ("tools.list", "device.status") and project not in self.shared:
            return {"error": "project_not_shared"}
        if method == "workspace.prepare":
            self.prepares += 1
            self.lease = str(uuid.uuid4())
        if method in ("workspace.sftp", "workspace.close", "workspace.replaceFile") and args["lease"] != self.lease:
            return {"error": "workspace_expired"}
        if method == "workspace.replaceFile":
            assert args["from"] == "edit.tmp" and args["to"] == "source.txt"
            (self.root / "edit.tmp").replace(self.root / "source.txt")
            return {"result": {"replaced": True}}
        if method == "workspace.close":
            self.lease = None
        results = {
            "device.status": {"device": self.device, "protocol": 2, "runner": "ready"},
            "projects.select": {"id": project},
            "workspace.validate": {"workspaceEpoch": "unchanged", "valid": args.get("lease") == self.lease},
            "tools.list": [{"name": "test.output", "description": "Fixture tool",
                            "inputSchema": {"type": "object", "properties": {}}}],
            "workspace.prepare": {"lease": self.lease, "project": project, "workspaceEpoch": "unchanged"},
            "workspace.sftp": {"port": self.port, "secret": self.secret, "fingerprint": self.pairing()["fingerprint"]},
            "workspace.close": {"closed": True},
        }
        return {"result": results.get(method, {"project": project})}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("exe", type=Path)
    options = parser.parse_args()
    exe = options.exe.resolve(strict=True)
    # Keep test credentials separate from the installed tray instance.
    with tempfile.TemporaryDirectory(dir=Path.cwd(), ignore_cleanup_errors=True) as temporary:
        root = Path(temporary)
        remote = root / "remote"
        agent = root / "agent"
        remote.mkdir()
        agent.mkdir()
        (remote / "source.txt").write_text("original")
        fixture = Fixture(remote)
        env = dict(os.environ, LOCALAPPDATA=str(root / "profile"))
        subprocess.run([exe, "pair"], input=json.dumps(fixture.pairing()), text=True, env=env, check=True)
        fixture.connected.clear()
        proc = subprocess.Popen([exe, "tray"], env=env)
        sessions = []
        try:
            # Wait for the explicit tray to serve its first search before starting stdio.
            # Otherwise the first client can race it and leave an auto-launched tray behind.
            assert fixture.connected.wait(timeout=25), "Tray failed to connect"

            def client():
                child = subprocess.Popen([exe, "mcp"], text=True, env=env, cwd=agent,
                                         stdin=subprocess.PIPE, stdout=subprocess.PIPE)
                sessions.append(child)
                return child
            first, second = client(), client()

            def request(method, params, session=first):
                line = json.dumps({"jsonrpc": "2.0", "id": 1, "method": method, "params": params})
                session.stdin.write(line + "\n")
                session.stdin.flush()
                payload = json.loads(session.stdout.readline())
                assert "error" not in payload, payload
                return payload["result"]

            def call(name, session=first, **arguments):
                result = request("tools/call", {"name": name, "arguments": arguments}, session)
                assert not result["isError"], result
                return result["structuredContent"]["result"]

            assert "test.output" in [tool["name"] for tool in request("tools/list", {})["tools"]]
            missing = request("tools/call", {"name": "test.output"})
            assert missing["structuredContent"]["error"] == "project_required"
            call("projects.select", projectId=fixture.project)
            call("projects.select", second, projectId=fixture.second)
            assert call("test.output", second)["project"] == fixture.second
            assert call("test.output", projectId=fixture.second)["project"] == fixture.second
            assert call("test.output")["project"] == fixture.project
            assert [p["id"] for p in call("projects.list") if p["selected"]] == [fixture.project]
            mounted = Path(call("workspace.open", workspaceRoot=str(agent))["path"])
            assert mounted.is_relative_to(agent)
            assert (mounted / "source.txt").read_text() == "original"
            assert sorted(path.name for path in mounted.iterdir()) == ["source.txt"]
            (mounted / "draft.tmp").write_text("changed")
            (mounted / "draft.tmp").rename(mounted / "edit.tmp")
            (mounted / "edit.tmp").replace(mounted / "source.txt")
            assert not (mounted / "edit.tmp").exists()
            assert (remote / "source.txt").read_text() == "changed"
            assert (mounted / "source.txt").read_text() == "changed"
            # A replacement changes the Runner draft without changing the shared project ID.
            call("workspace.open", workspaceRoot=str(agent))
            assert fixture.prepares == 1
            fixture.lease = None
            call("workspace.open", workspaceRoot=str(agent))
            assert fixture.prepares == 2 and (mounted / "source.txt").read_text() == "changed"
            fixture.lease = None
            expired = request("tools/call", {"name": "workspace.reload",
                              "arguments": {"workspaceRoot": str(agent), "paths": ["lib/main.dart"]}})
            assert expired["isError"] and expired["structuredContent"]["error"] == "workspace_expired"
            call("workspace.open", workspaceRoot=str(agent))
            assert fixture.prepares == 3
            assert call("workspace.close", workspaceRoot=str(agent))["closed"]
            assert fixture.lease is None
            call("workspace.open", workspaceRoot=str(agent))
            fixture.shared.remove(fixture.project)
            assert all(not p["selected"] for p in call("projects.list"))
            assert not mounted.exists()
            denied = request("tools/call", {"name": "test.output"})
            assert denied["structuredContent"]["error"] == "project_not_shared"
            assert call("test.output", second)["project"] == fixture.second
            print("Pairing, isolated project selection, live saves, replacement, reload, close and revocation passed")
        finally:
            for session in sessions:
                session.stdin.close()
                session.wait(timeout=10)
            proc.terminate()
            proc.wait(timeout=10)


if __name__ == "__main__":
    main()
