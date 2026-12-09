"""Read members of a zip on R2 by HTTP range (rclone cat --offset/--count): open_zip(remote, size) -> zipfile.ZipFile."""
import io
import subprocess
import zipfile


class Range(io.RawIOBase):
    def __init__(self, remote, size):
        self.remote, self.size, self.pos = remote, size, 0

    def readable(self):
        return True

    def seekable(self):
        return True

    def tell(self):
        return self.pos

    def seek(self, off, whence=0):
        self.pos = off if whence == 0 else self.pos + off if whence == 1 else self.size + off
        return self.pos

    def readinto(self, b):
        n = min(len(b), self.size - self.pos)
        if n <= 0:
            return 0
        data = subprocess.run(["rclone", "cat", self.remote, "--offset", str(self.pos), "--count", str(n)],
                              capture_output=True, check=True).stdout
        b[:len(data)] = data
        self.pos += len(data)
        return len(data)


def open_zip(remote, size):
    return zipfile.ZipFile(io.BufferedReader(Range(remote, size), 1 << 22))


def name(info):
    n = info.filename
    if not info.flag_bits & 0x800:
        try:
            n = n.encode("cp437").decode("utf-8")
        except UnicodeError:
            pass
    return n
