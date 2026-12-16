#!/usr/bin/env python3
"""Build IMAGEWTY test images for the SunFlasher parser tests.

- plain-v3.img: v3 layout (header_version 0x300), plaintext.
- enc-v1.img:   v1 layout (header_version 0x100), RC6-encrypted
  (header key 0x00*31+'i', fileheaders key 0x01*31+'m',
   content key 0x02*31+'g'), matching awimage's scheme.

RC6 here is a from-spec implementation, self-checked against the
standard RC6-32/20/16 zero-key test vector before use.
"""
import os
import struct

ROOT = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.join(ROOT, "testdata")

M32 = 0xFFFFFFFF
P32 = 0xB7E15163
Q32 = 0x9E3779B9
R = 20


def rotl(x, n):
    n &= 31
    return ((x << n) | (x >> (32 - n))) & M32


def expand_key(key: bytes):
    c = max(1, (len(key) + 3) // 4)
    L = [0] * c
    for i, b in enumerate(key):
        L[i // 4] |= b << (8 * (i % 4))
    t = 2 * R + 4
    S = [0] * t
    S[0] = P32
    for i in range(1, t):
        S[i] = (S[i - 1] + Q32) & M32
    a = b = i = j = 0
    for _ in range(3 * max(t, c)):
        a = S[i] = rotl((S[i] + a + b) & M32, 3)
        b = L[j] = rotl((L[j] + a + b) & M32, (a + b) & 31)
        i = (i + 1) % t
        j = (j + 1) % c
    return S


def encrypt_block(S, block: bytes) -> bytes:
    A, B, C, D = struct.unpack("<4I", block)
    B = (B + S[0]) & M32
    D = (D + S[1]) & M32
    for i in range(1, R + 1):
        t = rotl((B * (2 * B + 1)) & M32, 5)
        u = rotl((D * (2 * D + 1)) & M32, 5)
        A = (rotl(A ^ t, u & 31) + S[2 * i]) & M32
        C = (rotl(C ^ u, t & 31) + S[2 * i + 1]) & M32
        A, B, C, D = B, C, D, A
    A = (A + S[2 * R + 2]) & M32
    C = (C + S[2 * R + 3]) & M32
    return struct.pack("<4I", A, B, C, D)


def rc6_encrypt(key: bytes, data: bytes) -> bytes:
    S = expand_key(key)
    out = bytearray()
    for off in range(0, len(data) - (len(data) % 16), 16):
        out += encrypt_block(S, data[off:off + 16])
    out += data[len(out):]
    return bytes(out)


def self_check():
    # RC6-32/20/16, zero key, zero plaintext.
    ct = rc6_encrypt(bytes(16), bytes(16))
    assert ct.hex() == "8fc3a53656b1f778c129df4e9848a41e", ct.hex()
    print("RC6 self-check ok")


def pad512(n):
    return (n + 511) & ~511


FILES = [
    ("boot.fex", "BOOT", b"ANDROID!" + bytes(range(256)) * 8 + b"fake-boot-image-tail"),
    ("u-boot.fex", "UBOOT", b"\x00\x01\x02\x03" * 1000),
    ("sys_config.fex", "CFG", b"[target]\nboot_clock = 1008\n" * 10),
    ("empty.fex", "EMPTY", b""),
]


def build_v3(path):
    num = len(FILES)
    data_off = 1024 * (num + 1)
    headers = bytearray()
    datas = bytearray()
    off = data_off
    for name, mtype, content in FILES:
        stored = pad512(len(content)) if content else 0
        fh = bytearray(1024)
        struct.pack_into("<I", fh, 0, len(name))
        struct.pack_into("<I", fh, 4, 1024)
        fh[8:8 + len(mtype)] = mtype.encode()
        fh[16:16 + 4] = b"SUBT"
        fh[36:36 + len(name)] = name.encode()
        struct.pack_into("<I", fh, 292, stored)
        struct.pack_into("<I", fh, 300, len(content))
        struct.pack_into("<I", fh, 308, off)
        headers += fh
        datas += content + bytes(stored - len(content))
        off += stored
    total = off
    gh = bytearray(1024)
    gh[0:8] = b"IMAGEWTY"
    struct.pack_into("<I", gh, 8, 0x300)     # header_version
    struct.pack_into("<I", gh, 12, 96)       # header_size
    struct.pack_into("<I", gh, 16, 0x40000000)  # base_ram
    struct.pack_into("<I", gh, 20, 0x100234)    # format_version
    struct.pack_into("<I", gh, 24, total)       # total_image_size
    struct.pack_into("<I", gh, 28, 1024)        # header_size_aligned
    struct.pack_into("<I", gh, 32, 1024)        # file_header_length
    struct.pack_into("<I", gh, 36, 0xEFE8)      # usb pid
    struct.pack_into("<I", gh, 40, 0x1F3A)      # usb vid
    struct.pack_into("<I", gh, 44, 0x1855)      # hardware id
    struct.pack_into("<I", gh, 48, 0x1234)      # firmware id
    struct.pack_into("<I", gh, 60, num)         # num_files
    with open(path, "wb") as f:
        f.write(gh + headers + datas)
    print(f"wrote {path} ({total} bytes)")


def build_v1_encrypted(path):
    num = len(FILES)
    data_off = 1024 * (num + 1)
    headers = bytearray()
    datas = bytearray()
    off = data_off
    for name, mtype, content in FILES:
        stored = pad512(len(content)) if content else 0
        fh = bytearray(1024)
        struct.pack_into("<I", fh, 0, len(name))
        struct.pack_into("<I", fh, 4, 1024)
        fh[8:8 + len(mtype)] = mtype.encode()
        fh[16:16 + 4] = b"SUBT"
        struct.pack_into("<I", fh, 36, stored)          # stored_length (v1)
        struct.pack_into("<I", fh, 40, len(content))     # original_length (v1)
        struct.pack_into("<I", fh, 44, off)              # offset (v1)
        fh[52:52 + len(name)] = name.encode()           # filename (v1)
        headers += fh
        datas += content + bytes(stored - len(content))
        off += stored
    total = off
    gh = bytearray(1024)
    gh[0:8] = b"IMAGEWTY"
    struct.pack_into("<I", gh, 8, 0x100)     # header_version v1
    struct.pack_into("<I", gh, 12, 80)
    struct.pack_into("<I", gh, 16, 0x40000000)
    struct.pack_into("<I", gh, 20, 0x100234)
    struct.pack_into("<I", gh, 24, total)
    struct.pack_into("<I", gh, 28, 1024)
    struct.pack_into("<I", gh, 32, 0xEFE8)   # pid (v1 offset)
    struct.pack_into("<I", gh, 36, 0x1F3A)   # vid (v1 offset)
    struct.pack_into("<I", gh, 40, 0x1855)   # hardware id (v1 offset)
    struct.pack_into("<I", gh, 44, 0x1234)   # firmware id (v1 offset)
    struct.pack_into("<I", gh, 56, num)      # num_files (v1 offset)

    key_h = bytes(31) + b"i"
    key_f = bytes([1] * 31) + b"m"
    key_c = bytes([2] * 31) + b"g"
    enc_gh = rc6_encrypt(key_h, bytes(gh))
    enc_headers = rc6_encrypt(key_f, bytes(headers))
    # contents encrypted per file over its stored slot
    enc_datas = bytearray()
    pos = 0
    for name, mtype, content in FILES:
        stored = pad512(len(content)) if content else 0
        slot = bytes(datas[pos:pos + stored])
        enc_datas += rc6_encrypt(key_c, slot)
        pos += stored
    with open(path, "wb") as f:
        f.write(enc_gh + enc_headers + enc_datas)
    print(f"wrote {path} ({total} bytes, encrypted)")


def main():
    os.makedirs(OUT, exist_ok=True)
    self_check()
    build_v3(os.path.join(OUT, "plain-v3.img"))
    build_v1_encrypted(os.path.join(OUT, "enc-v1.img"))
    # expected payloads for the Kotlin test
    for name, _, content in FILES:
        with open(os.path.join(OUT, f"expected-{name}"), "wb") as f:
            f.write(content)
    print("expected payloads written")


if __name__ == "__main__":
    main()
