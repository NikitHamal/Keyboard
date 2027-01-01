#!/usr/bin/env python3
"""Compile lex_ne.tsv into the canonical TLX2 v2 memory-mapped binary lexicon (lex_ne.tlx / lex_ne.tlx2).

Format (little-endian, 8-byte aligned sections, 192-byte fixed header):
  - Header (192 bytes): magic "TLX2", version 2, header_size 192, flags, 11 u32 counts,
    13 u64 section offsets / file_size, IEEE CRC32 over [0x00..0xA0), 28 zero bytes.
  - EntryRec[entry_count] (12B: u32 word_off, u16 word_len, u16 flags, u32 freq)
  - word_lex[entry_count] (u32, sorted by unsigned UTF-8 byte order)
  - BucketRec (12B: u32 key_off, u16 key_len, u16 count, u32 post_off) + u32 postings
    for rkey, nn (nasal-delta), hdkey, and fixkey
  - SnapRec (12B: u32 key_off, u16 key_len, u16 reserved, u32 entry_id) for cbsnap
  - Deduplicated UTF-8 string_pool

Uses only the Python 3 standard library and is invoked at iOS build/test time so Android
assets and release APK size remain completely unaffected.
"""
import re
import struct
import sys
import unicodedata
import zlib
from pathlib import Path

TLX2_MAGIC = b"TLX2"
TLX2_VERSION = 2
TLX2_HEADER_SIZE = 192

TLX2_FLAG_RKEY = 1 << 0
TLX2_FLAG_NN = 1 << 1
TLX2_FLAG_HDKEY = 1 << 2
TLX2_FLAG_FIXKEY = 1 << 3
TLX2_FLAG_CBSNAP = 1 << 4
TLX2_ALL_FLAGS = (
    TLX2_FLAG_RKEY | TLX2_FLAG_NN | TLX2_FLAG_HDKEY | TLX2_FLAG_FIXKEY | TLX2_FLAG_CBSNAP
)

ENTRY_HAS_NASAL = 1 << 0
ENTRY_NODIAC_DIFFERS = 1 << 1
ENTRY_HAS_CHANDRABINDU = 1 << 2

_HEADER_BODY_FMT = "<4sHHIIIIIIIIIIIIQQQQQQQQQQQQQ"
assert struct.calcsize(_HEADER_BODY_FMT) == 160
_ENTRY_STRUCT = struct.Struct("<IHHI")
_BUCKET_STRUCT = struct.Struct("<IHHI")
_SNAP_STRUCT = struct.Struct("<IHHI")
_U32_STRUCT = struct.Struct("<I")

DC = {
    "क": "k", "ख": "K", "ग": "g", "घ": "G", "ङ": "n", "च": "C", "छ": "C",
    "ज": "j", "झ": "Z", "ञ": "n", "ट": "t", "ठ": "T", "ड": "d", "ढ": "D",
    "ण": "n", "त": "t", "थ": "T", "द": "d", "ध": "D", "न": "n", "प": "p",
    "फ": "P", "ब": "b", "भ": "B", "म": "m", "य": "y", "र": "r", "ल": "l",
    "व": "b", "श": "s", "ष": "s", "स": "s", "ह": "h", "ळ": "l",
}
DV = {
    "अ": "a", "आ": "a", "इ": "i", "ई": "i", "उ": "u", "ऊ": "u", "ऋ": "ri",
    "ए": "e", "ऐ": "ai", "ओ": "o", "औ": "au", "ा": "a", "ि": "i", "ी": "i",
    "ु": "u", "ू": "u", "ृ": "ri", "े": "e", "ै": "ai", "ो": "o", "ौ": "au",
    "ॉ": "o",
}
LAB = "पफबभम"
NUK = [("क़", "क"), ("ख़", "ख"), ("ग़", "ग"), ("ज़", "ज"), ("ड़", "ड"), ("ढ़", "ढ"), ("फ़", "फ")]
HD_NASAL_RE = re.compile("[ङञणन]्")
HD_TR = str.maketrans({"ी": "ि", "ू": "ु", "ई": "इ", "ऊ": "उ", "ँ": "ं", "श": "स", "ष": "स"})


def _align8(n: int) -> int:
    return (n + 7) & ~7


def _finish(s: str) -> str:
    if not s:
        return s
    out = [s[0]]
    for c in s[1:]:
        if c == "a":
            continue
        if out[-1] != c:
            out.append(c)
    return "".join(out)


def _dkey(w0: str) -> str:
    w = unicodedata.normalize("NFC", w0)
    if "्" in w:
        w = w.replace("क्ष", "C").replace("ज्ञ", "J")
    for a, b in NUK:
        if a in w:
            w = w.replace(a, b)
    sb = []
    n = len(w)
    for i, ch in enumerate(w):
        dc = DC.get(ch)
        if dc is not None:
            sb.append(dc)
            continue
        dv = DV.get(ch)
        if dv is not None:
            sb.append(dv)
        elif ch == "ं" or ch == "ँ":
            sb.append("m" if i + 1 < n and w[i + 1] in LAB else "n")
        elif ch == "ः":
            sb.append("h")
        elif ch == "C" or ch == "J":
            sb.append(ch)
    return _finish("".join(sb))


def _hdkey(w0: str) -> str:
    m = unicodedata.normalize("NFC", w0).translate(HD_TR)
    return HD_NASAL_RE.sub("ं", m) if "्" in m else m


class _StringPool:
    __slots__ = ("_map", "_chunks", "_size")

    def __init__(self) -> None:
        self._map: dict[bytes, tuple[int, int]] = {}
        self._chunks: list[bytes] = []
        self._size = 0

    def intern(self, b: bytes) -> tuple[int, int]:
        hit = self._map.get(b)
        if hit is not None:
            return hit
        blen = len(b)
        if blen > 0xFFFF:
            raise ValueError(f"TLX2 string exceeds 65535 bytes: len={blen}")
        off = self._size
        self._chunks.append(b)
        self._size = off + blen
        res = (off, blen)
        self._map[b] = res
        return res

    def to_bytes(self) -> bytes:
        return b"".join(self._chunks)


def _pack_buckets(
    bucket_map: dict[str, list[int]],
    pool: _StringPool,
) -> tuple[bytes, bytes, int, int]:
    items = [(k.encode("utf-8"), ids) for k, ids in bucket_map.items()]
    items.sort(key=lambda kv: kv[0])
    n_buckets = len(items)
    n_postings = sum(len(ids) for _, ids in items)
    b_buf = bytearray(n_buckets * 12)
    p_buf = bytearray(n_postings * 4)
    b_pos = 0
    p_idx = 0
    for kb, ids in items:
        cnt = len(ids)
        if cnt > 0xFFFF:
            raise ValueError(f"TLX2 bucket count {cnt} exceeds 65535")
        k_off, k_len = pool.intern(kb)
        _BUCKET_STRUCT.pack_into(b_buf, b_pos, k_off, k_len, cnt, p_idx)
        b_pos += 12
        for eid in ids:
            _U32_STRUCT.pack_into(p_buf, p_idx * 4, eid)
            p_idx += 1
    return bytes(b_buf), bytes(p_buf), n_buckets, n_postings


def pack_lexicon(src_path: str, dst_path: str) -> int:
    raw = Path(src_path).read_bytes()
    freq_map: dict[str, int] = {}
    for line in raw.decode("utf-8").splitlines():
        parts = line.split("\t")
        if len(parts) < 2 or not parts[0]:
            continue
        try:
            freq = int(parts[1])
        except ValueError:
            continue
        if freq >= 0:
            freq_map[parts[0]] = freq

    rows = sorted(freq_map.items(), key=lambda item: (-item[1], item[0]))
    entry_count = len(rows)

    pool = _StringPool()
    entries_buf = bytearray(entry_count * 12)
    word_bytes_list: list[tuple[bytes, int]] = []
    rkey_map: dict[str, list[int]] = {}
    nn_map: dict[str, list[int]] = {}
    hdkey_map: dict[str, list[int]] = {}
    fixkey_map: dict[str, list[int]] = {}
    cbsnap_map: dict[str, int] = {}

    for eid, (w, f) in enumerate(rows):
        wb = w.encode("utf-8")
        w_off, w_len = pool.intern(wb)

        eflags = 0
        if "ँ" in w:
            eflags |= ENTRY_HAS_NASAL | ENTRY_HAS_CHANDRABINDU
            cbk = w.replace("ँ", "")
            if cbk not in cbsnap_map:
                cbsnap_map[cbk] = eid
        elif "ं" in w:
            eflags |= ENTRY_HAS_NASAL

        rk = _dkey(w)
        nk = rk.replace("n", "")
        if nk != rk:
            eflags |= ENTRY_NODIAC_DIFFERS
            nn_map.setdefault(nk, []).append(eid)

        _ENTRY_STRUCT.pack_into(entries_buf, eid * 12, w_off, w_len, eflags, f)
        word_bytes_list.append((wb, eid))

        rkey_map.setdefault(rk, []).append(eid)
        hk = _hdkey(w)
        hdkey_map.setdefault(hk, []).append(eid)
        fixkey_map.setdefault(hk.replace("ब", "व"), []).append(eid)

    word_bytes_list.sort(key=lambda pair: pair[0])
    word_lex_buf = bytearray(entry_count * 4)
    for idx, (_, eid) in enumerate(word_bytes_list):
        _U32_STRUCT.pack_into(word_lex_buf, idx * 4, eid)

    rkey_b, rkey_p, rkey_bc, rkey_pc = _pack_buckets(rkey_map, pool)
    nn_b, nn_p, nn_bc, nn_pc = _pack_buckets(nn_map, pool)
    hd_b, hd_p, hd_bc, hd_pc = _pack_buckets(hdkey_map, pool)
    fix_b, fix_p, fix_bc, fix_pc = _pack_buckets(fixkey_map, pool)

    cb_items = [(k.encode("utf-8"), eid) for k, eid in cbsnap_map.items()]
    cb_items.sort(key=lambda kv: kv[0])
    cbsnap_buf = bytearray(len(cb_items) * 12)
    for idx, (kb, eid) in enumerate(cb_items):
        k_off, k_len = pool.intern(kb)
        _SNAP_STRUCT.pack_into(cbsnap_buf, idx * 12, k_off, k_len, 0, eid)

    pool_bytes = pool.to_bytes()

    sections = [
        bytes(entries_buf),
        bytes(word_lex_buf),
        rkey_b,
        rkey_p,
        nn_b,
        nn_p,
        hd_b,
        hd_p,
        fix_b,
        fix_p,
        bytes(cbsnap_buf),
        pool_bytes,
    ]

    offsets: list[int] = []
    cur = TLX2_HEADER_SIZE
    for sec in sections:
        cur = _align8(cur)
        offsets.append(cur)
        cur += len(sec)
    file_size = _align8(cur)

    header_body = struct.pack(
        _HEADER_BODY_FMT,
        TLX2_MAGIC,
        TLX2_VERSION,
        TLX2_HEADER_SIZE,
        TLX2_ALL_FLAGS,
        entry_count,
        rkey_bc,
        rkey_pc,
        nn_bc,
        nn_pc,
        hd_bc,
        hd_pc,
        fix_bc,
        fix_pc,
        len(cb_items),
        len(pool_bytes),
        offsets[0],
        offsets[1],
        offsets[2],
        offsets[3],
        offsets[4],
        offsets[5],
        offsets[6],
        offsets[7],
        offsets[8],
        offsets[9],
        offsets[10],
        offsets[11],
        file_size,
    )
    header_crc = zlib.crc32(header_body) & 0xFFFFFFFF
    header = header_body + struct.pack("<I", header_crc) + (b"\x00" * 28)
    assert len(header) == TLX2_HEADER_SIZE

    out = bytearray(file_size)
    out[0:TLX2_HEADER_SIZE] = header
    for off, sec in zip(offsets, sections):
        if sec:
            out[off:off + len(sec)] = sec

    out_path = Path(dst_path)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_bytes(bytes(out))
    print(
        f"Packed {dst_path} (TLX2 v2): {entry_count} words, {rkey_bc} rkey, "
        f"{nn_bc} nn-delta, {hd_bc} hdkey, {fix_bc} fixkey, {len(cb_items)} cbsnap, {file_size} bytes"
    )
    return file_size


if __name__ == "__main__":
    if len(sys.argv) < 3:
        print(f"Usage: {sys.argv[0]} <lex_ne.tsv> <output_lex_ne.tlx>", file=sys.stderr)
        sys.exit(2)
    pack_lexicon(sys.argv[1], sys.argv[2])
