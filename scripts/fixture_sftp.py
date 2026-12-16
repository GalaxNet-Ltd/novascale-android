# Copyright (C) 2026 NovaScale contributors
# SPDX-License-Identifier: Apache-2.0
"""Allowlisted in-memory SFTP for the SSH and native Herdr Android fixtures."""
import os
import re

import paramiko


def upload_attributes(mode, size):
    attrs = paramiko.SFTPAttributes()
    attrs.st_mode, attrs.st_size = mode, size
    return attrs


class UploadHandle(paramiko.SFTPHandle):
    """A bounded in-memory file. Client paths never reach the host filesystem."""
    def __init__(self):
        super().__init__()
        self.data = bytearray()
        self.closed = False

    def write(self, offset, data):
        end = offset + len(data)
        if self.closed or end > 128 * 1024:
            return paramiko.SFTP_FAILURE
        if end > len(self.data):
            self.data.extend(bytes(end - len(self.data)))
        self.data[offset:end] = data
        return paramiko.SFTP_OK

    def stat(self):
        return upload_attributes(0o100600, len(self.data))

    def close(self):
        self.closed = True


class UploadServer(paramiko.SFTPServerInterface):
    def __init__(self, server, receipts, paths=None):
        super().__init__(server)
        self.receipts = receipts
        self.paths = paths
        self.directory = self.path = self.handle = None

    def mkdir(self, path, attr):
        if self.directory or not re.fullmatch(r"/tmp/novascale-[0-9a-f]{32}", path) or attr.st_mode != 0o700:
            return paramiko.SFTP_PERMISSION_DENIED
        self.directory = path
        return paramiko.SFTP_OK

    def open(self, path, flags, attr):
        expected = os.O_WRONLY | os.O_CREAT | os.O_EXCL
        if (not self.directory or self.handle or flags != expected or attr.st_mode != 0o600
                or not path.startswith(self.directory + "/")):
            return paramiko.SFTP_PERMISSION_DENIED
        name = path[len(self.directory) + 1:]
        if name != "fixture data.bin" and not re.fullmatch(r"clipboard-[0-9a-f-]{36}\.png", name):
            return paramiko.SFTP_PERMISSION_DENIED
        self.path, self.handle = path, UploadHandle()
        return self.handle

    def lstat(self, path):
        if path == self.directory:
            return upload_attributes(0o040700, 0)
        if path != self.path or not self.handle.closed:
            return paramiko.SFTP_NO_SUCH_FILE
        data = self.handle.data
        if path.endswith(".png") and data[:8] == b"\x89PNG\r\n\x1a\n" and data[16:24] == b"\0\0\0\3\0\0\0\2":
            self.receipts.append("image")
        elif path.endswith("fixture data.bin") and data == bytes(range(256)) * 280:
            self.receipts.append("file")
        else:
            return paramiko.SFTP_FAILURE
        if self.paths is not None:
            self.paths.append(path)
        return self.handle.stat()
