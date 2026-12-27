#!/usr/bin/env python3
"""Rewrite tar hard-link entries as relative symlinks.

Android app-data filesystems deny hard links (link(2) returns EACCES), so
Android's toybox tar cannot extract the hard-linked entries in the Ubuntu Base
tarball (the coreutils applets in /usr/lib/cargo/bin/coreutils and perl).
The result is a rootfs whose /usr/bin/env, /usr/bin/ls, ... symlinks dangle.

This script streams an Ubuntu rootfs tar(.gz) and converts every hard-link
entry (typeflag '1') into a relative symlink (typeflag '2') that points at the
same target. All other entries are copied verbatim. The output is always a
gzip-compressed tar.
"""

import gzip
import os
import posixpath
import sys


def read_exact(stream, size):
    data = stream.read(size)
    if len(data) != size:
        raise EOFError("unexpected end of tar stream")
    return data


def field(header, start, end):
    return header[start:end].split(b"\0", 1)[0]


def main():
    if len(sys.argv) != 3:
        print(f"Usage: {sys.argv[0]} <input.tar|input.tar.gz> <output.tar.gz>", file=sys.stderr)
        return 2

    src, dst = sys.argv[1], sys.argv[2]
    tmp = dst + ".tmp"
    hardlinks = 0

    opener = gzip.open if src.endswith(".gz") else open
    try:
        with opener(src, "rb") as fin, gzip.open(tmp, "wb", compresslevel=6) as fout:
            while True:
                header = fin.read(512)
                if not header:
                    break
                if len(header) < 512:
                    raise EOFError("truncated tar header")
                if header == b"\0" * 512:
                    fout.write(header)
                    # Copy any remaining zero padding blocks verbatim.
                    while True:
                        rest = fin.read(65536)
                        if not rest:
                            break
                        fout.write(rest)
                    break

                typeflag = header[156:157]
                size_bytes = field(header, 124, 136).strip()
                size = int(size_bytes, 8) if size_bytes else 0
                data_blocks = ((size + 511) // 512) * 512

                if typeflag == b"1":
                    name = field(header, 0, 100).decode("utf-8", "surrogateescape")
                    prefix = field(header, 345, 500).decode("utf-8", "surrogateescape")
                    if prefix:
                        name = prefix + "/" + name
                    linkname = field(header, 157, 257).decode("utf-8", "surrogateescape")
                    name = name[2:] if name.startswith("./") else name
                    linkname = linkname[2:] if linkname.startswith("./") else linkname
                    target = posixpath.relpath(linkname, posixpath.dirname(name) or ".")
                    encoded = target.encode("utf-8", "surrogateescape")
                    if len(encoded) > 100:
                        raise ValueError(f"symlink target too long for tar header: {target}")

                    new_header = bytearray(header)
                    new_header[156:157] = b"2"
                    new_header[157:257] = encoded.ljust(100, b"\0")
                    new_header[148:156] = b"        "
                    checksum = sum(new_header)
                    new_header[148:156] = ("%06o\0 " % checksum).encode("ascii")
                    header = bytes(new_header)
                    hardlinks += 1

                fout.write(header)
                remaining = data_blocks
                while remaining > 0:
                    chunk = fin.read(min(65536, remaining))
                    if not chunk:
                        raise EOFError("truncated tar entry data")
                    fout.write(chunk)
                    remaining -= len(chunk)

        os.replace(tmp, dst)
    except Exception:
        try:
            os.unlink(tmp)
        except OSError:
            pass
        raise

    print(f"normalize-ubuntu-tar: converted {hardlinks} hard link(s) to symlinks")
    return 0


if __name__ == "__main__":
    sys.exit(main())
