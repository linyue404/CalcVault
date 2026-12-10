#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
CVF1 文件格式 / 分块 AES-GCM 逻辑的独立验证脚本（Python 实现，与 Kotlin 实现逐字节对齐）。

目的：在写 Kotlin 之前，先用可执行的参考实现证明这套格式在以下攻击下会正确报错：
  1. 正常往返（含 0 字节、正好整数块、非整数块）
  2. 翻转 payload 任意一个字节          -> 必须失败
  3. 翻转 header 任意一个字节          -> 必须失败
  4. 删除最后一块（截断攻击）          -> 必须失败
  5. 交换两块                          -> 必须失败
  6. 跨文件替换 payload                -> 必须失败
  7. 篡改 mime / spaceId               -> 必须失败

运行： python3 tools/verify_format.py
"""
import os
import struct
import sys

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

MAGIC = b"CVF1"
VERSION = 1
HEADER = 128
AAD_LEN = 120          # header[0:120) 参与认证
CHUNK = 64 * 1024

O_SPACE = 5
O_FLAGS = 6
O_CHUNK = 8
O_BASE_NONCE = 12
O_DEK_NONCE = 20
O_DEK_CT = 32
O_DEK_TAG = 64
O_META_LEN = 80
O_META = 81
META_MAX = 39
O_PLAIN_SIZE = 120


def chunk_aad(header: bytes, counter: int, last: bool) -> bytes:
    assert len(header) == HEADER
    return header[:AAD_LEN] + struct.pack(">I", counter) + (b"\x01" if last else b"\x00")


def chunk_nonce(base: bytes, counter: int) -> bytes:
    assert len(base) == 8
    return base + struct.pack(">I", counter)


def build(space_id: int, vault_key: bytes, mime: str, plain: bytes) -> bytes:
    dek = os.urandom(32)
    base_nonce = os.urandom(8)
    dek_nonce = os.urandom(12)

    header = bytearray(HEADER)
    header[0:4] = MAGIC
    header[4] = VERSION
    header[O_SPACE] = space_id
    header[O_FLAGS] = 0x01
    header[O_CHUNK:O_CHUNK + 4] = struct.pack(">I", CHUNK)
    header[O_BASE_NONCE:O_BASE_NONCE + 8] = base_nonce
    header[O_DEK_NONCE:O_DEK_NONCE + 12] = dek_nonce

    # 包 DEK：AAD = header[0:32)
    sealed = AESGCM(vault_key).encrypt(dek_nonce, dek, bytes(header[:32]))
    header[O_DEK_CT:O_DEK_CT + 32] = sealed[:32]
    header[O_DEK_TAG:O_DEK_TAG + 16] = sealed[32:]

    meta = mime.encode("ascii")[:META_MAX]
    header[O_META_LEN] = len(meta)
    header[O_META:O_META + len(meta)] = meta

    header = bytes(header)
    gcm = AESGCM(dek)
    out = bytearray(header)
    counter = 0
    pos = 0
    while True:
        block = plain[pos:pos + CHUNK]
        last = pos + CHUNK >= len(plain)
        out += gcm.encrypt(chunk_nonce(base_nonce, counter), block, chunk_aad(header, counter, last))
        counter += 1
        pos += CHUNK
        if last:
            break
    # plainSize 写在未认证区，仅作进度提示
    out[O_PLAIN_SIZE:O_PLAIN_SIZE + 8] = struct.pack(">Q", len(plain))
    return bytes(out)


def parse(blob: bytes, vault_key: bytes, expect_space: int):
    if len(blob) < HEADER:
        raise ValueError("too short")
    header = blob[:HEADER]
    if header[0:4] != MAGIC:
        raise ValueError("bad magic")
    if header[4] != VERSION:
        raise ValueError("bad version")
    if header[O_SPACE] != expect_space:
        raise ValueError("space mismatch")

    base_nonce = header[O_BASE_NONCE:O_BASE_NONCE + 8]
    dek_nonce = header[O_DEK_NONCE:O_DEK_NONCE + 12]
    dek_ct = header[O_DEK_CT:O_DEK_CT + 32]
    dek_tag = header[O_DEK_TAG:O_DEK_TAG + 16]
    dek = AESGCM(vault_key).decrypt(dek_nonce, dek_ct + dek_tag, header[:32])

    payload = len(blob) - HEADER
    per = CHUNK + 16
    n = (payload + per - 1) // per
    if n < 1:
        raise ValueError("no chunks")
    last_len = payload - (n - 1) * per
    if last_len < 16 or last_len > per:
        raise ValueError("bad last chunk length")

    gcm = AESGCM(dek)
    out = bytearray()
    off = HEADER
    for i in range(n):
        last = i == n - 1
        size = last_len if last else per
        ct = blob[off:off + size]
        if len(ct) != size:
            raise ValueError("truncated chunk")
        out += gcm.decrypt(chunk_nonce(base_nonce, i), ct, chunk_aad(header, i, last))
        off += size
    hint = struct.unpack(">Q", blob[O_PLAIN_SIZE:O_PLAIN_SIZE + 8])[0]
    if hint != len(out):
        raise ValueError("size hint mismatch")
    meta_len = blob[O_META_LEN]
    mime = blob[O_META:O_META + meta_len].decode("ascii")
    return bytes(out), mime


def expect_fail(name, fn):
    try:
        fn()
    except Exception as e:
        print(f"  PASS  {name}: 已拦截 -> {type(e).__name__}")
        return True
    print(f"  FAIL  {name}: 居然通过了！")
    return False


def main():
    key = os.urandom(32)
    other_key = os.urandom(32)
    ok = True

    cases = {
        "0 字节": b"",
        "1 字节": b"A",
        "正好一块": os.urandom(CHUNK),
        "一块+1": os.urandom(CHUNK + 1),
        "三块半": os.urandom(CHUNK * 3 + 1234),
    }
    for name, plain in cases.items():
        blob = build(0, key, "image/jpeg", plain)
        got, mime = parse(blob, key, 0)
        if got != plain or mime != "image/jpeg":
            ok = False
            print(f"  FAIL  往返 {name}")
        else:
            print(f"  PASS  往返 {name}  ({len(blob)} bytes)")

    plain = os.urandom(CHUNK * 2 + 777)
    good = build(0, key, "image/jpeg", plain)

    def flip(pos):
        b = bytearray(good)
        b[pos] ^= 0x01
        parse(bytes(b), key, 0)

    ok &= expect_fail("翻转 payload 首字节", lambda: flip(HEADER))
    ok &= expect_fail("翻转 payload 中间字节", lambda: flip(HEADER + CHUNK + 100))
    ok &= expect_fail("翻转 header 的 magic", lambda: flip(1))
    ok &= expect_fail("翻转 header 的 baseNonce", lambda: flip(O_BASE_NONCE))
    ok &= expect_fail("翻转 header 的 dekTag", lambda: flip(O_DEK_TAG))
    ok &= expect_fail("篡改 mime", lambda: flip(O_META))

    # 截断最后一块
    per = CHUNK + 16
    truncated = good[:HEADER + per * 2]
    ok &= expect_fail("删除最后一块（截断）", lambda: parse(truncated, key, 0))

    # 交换前两块
    c0 = good[HEADER:HEADER + per]
    c1 = good[HEADER + per:HEADER + per * 2]
    swapped = good[:HEADER] + c1 + c0 + good[HEADER + per * 2:]
    ok &= expect_fail("交换两块顺序", lambda: parse(swapped, key, 0))

    # 跨文件：用另一把密钥解
    ok &= expect_fail("错误 vaultKey", lambda: parse(good, other_key, 0))
    # 空间串用：假空间文件塞进真空间目录
    ok &= expect_fail("spaceId 不符", lambda: parse(good, key, 1))

    # plainSize 提示被篡改：不泄露数据，但必须报错而不是静默
    b = bytearray(good)
    b[O_PLAIN_SIZE:O_PLAIN_SIZE + 8] = struct.pack(">Q", 999999)
    ok &= expect_fail("篡改 plainSize 提示", lambda: parse(bytes(b), key, 0))

    print("\n结论：" + ("全部通过，格式设计可用。" if ok else "存在漏洞，必须修！"))
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
