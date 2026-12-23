#!/usr/bin/env python3
"""Compile lex_ne.tsv into the iOS TLX2 memory-mapped binary lexicon index (lex_ne.tlx).

Preserves the TLX1 data payload (words, full, extra_nn, snap) and appends fixed-stride
sorted offset tables plus an IDX2 directory so iOS MappedTlmLexicon can binary-search
directly on memory-mapped pages without decoding lex_ne.tsv or allocating heap dictionaries.
Uses only the Python 3 standard library and is invoked at iOS build/test time so Android
assets and release APK size remain completely unaffected.
"""
import re
import sys
import unicodedata
import zlib
from pathlib import Path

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


def _put_varint(buf: bytearray, v: int) -> None:
    if v < 0:
        raise ValueError(f"Negative varint: {v}")
    while v >= 0x80:
        buf.append((v & 0x7F) | 0x80)
        v >>= 7
    buf.append(v)


def _put_utf8(buf: bytearray, s: str) -> None:
    b = s.encode("utf-8")
    _put_varint(buf, len(b))
    buf += b


def pack_lexicon(src_path: str, dst_path: str) -> int:
    raw = Path(src_path).read_bytes()
    source_crc = zlib.crc32(raw) & 0xFFFFFFFF
    rows = []
    for line in raw.decode("utf-8").splitlines():
        parts = line.split("\t")
        if len(parts) < 2:
            continue
        try:
            freq = int(parts[1])
        except ValueError:
            continue
        rows.append((parts[0], freq))
    rows.sort(key=lambda item: (-item[1], item[0]))

    full: dict[str, list[int]] = {}
    nn: dict[str, list[int]] = {}
    snap: dict[str, int] = {}
    for wid, (w, _) in enumerate(rows):
        k = _dkey(w)
        full.setdefault(k, []).append(wid)
        nn.setdefault(k.replace("n", ""), []).append(wid)
        hk = _hdkey(w)
        if hk not in snap:
            snap[hk] = wid

    buf = bytearray(b"TLX2")
    buf += len(raw).to_bytes(4, "little")
    buf += source_crc.to_bytes(4, "little")

    word_offsets: list[tuple[int, int]] = []
    _put_varint(buf, len(rows))
    if rows:
        prev_freq = rows[0][1]
        _put_varint(buf, prev_freq)
        for i, (w, f) in enumerate(rows):
            word_offsets.append((len(buf), f))
            _put_utf8(buf, w)
            if i > 0:
                _put_varint(buf, prev_freq - f)
                prev_freq = f

    sorted_full = sorted(full.keys())
    same_as_full = {k for k in sorted_full if "n" not in k and nn.get(k) == full[k]}
    full_offsets: list[int] = []
    _put_varint(buf, len(sorted_full))
    _put_varint(buf, len(nn))
    for k in sorted_full:
        full_offsets.append(len(buf))
        _put_utf8(buf, k)
        ids = full[k]
        _put_varint(buf, (len(ids) << 1) | (1 if k in same_as_full else 0))
        prev = 0
        for wid in ids:
            _put_varint(buf, wid - prev)
            prev = wid

    extra_nn = sorted(k for k in nn.keys() if k not in same_as_full)
    extra_nn_offsets: list[int] = []
    _put_varint(buf, len(extra_nn))
    for k in extra_nn:
        extra_nn_offsets.append(len(buf))
        _put_utf8(buf, k)
        ids = nn[k]
        _put_varint(buf, len(ids))
        prev = 0
        for wid in ids:
            _put_varint(buf, wid - prev)
            prev = wid

    snap_entries = sorted(snap.items(), key=lambda item: item[1])
    snap_key_records: list[tuple[bytes, int, int]] = []
    _put_varint(buf, len(snap_entries))
    prev_wid = -1
    for k, wid in snap_entries:
        _put_varint(buf, wid - prev_wid - 1)
        prev_wid = wid
        if k == rows[wid][0]:
            key_offset = word_offsets[wid][0]
            _put_varint(buf, 0)
        else:
            key_offset = len(buf)
            _put_utf8(buf, k)
        snap_key_records.append((k.encode("utf-8"), wid, key_offset))

    payload_end = len(buf)

    # Fixed-stride sorted offset tables for zero-copy mmap binary search (little-endian uint32).
    word_offsets_pos = len(buf)
    for offset, freq in word_offsets:
        buf += offset.to_bytes(4, "little")
        buf += freq.to_bytes(4, "little")

    words_by_text = sorted(range(len(rows)), key=lambda wid: rows[wid][0].encode("utf-8"))
    words_by_text_pos = len(buf)
    for wid in words_by_text:
        buf += wid.to_bytes(4, "little")

    full_offsets_pos = len(buf)
    for offset in full_offsets:
        buf += offset.to_bytes(4, "little")

    extra_nn_offsets_pos = len(buf)
    for offset in extra_nn_offsets:
        buf += offset.to_bytes(4, "little")

    snap_key_records.sort(key=lambda item: item[0])
    snap_by_key_pos = len(buf)
    for _, wid, key_offset in snap_key_records:
        buf += wid.to_bytes(4, "little")
        buf += key_offset.to_bytes(4, "little")

    # 44-byte IDX2 directory immediately preceding the 4-byte CRC32 footer.
    for val in (
        payload_end,
        len(rows),
        len(sorted_full),
        len(extra_nn),
        len(snap_entries),
        word_offsets_pos,
        words_by_text_pos,
        full_offsets_pos,
        extra_nn_offsets_pos,
        snap_by_key_pos,
    ):
        buf += val.to_bytes(4, "little")
    buf += b"IDX2"

    crc = zlib.crc32(buf) & 0xFFFFFFFF
    buf += crc.to_bytes(4, "little")
    out_path = Path(dst_path)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_bytes(bytes(buf))
    print(
        f"Packed {dst_path} (TLX2): {len(rows)} words, {len(sorted_full)} full, "
        f"{len(nn)} nn ({len(same_as_full)} shared), {len(snap_entries)} snap, {len(buf)} bytes"
    )
    return len(buf)


if __name__ == "__main__":
    if len(sys.argv) < 3:
        print(f"Usage: {sys.argv[0]} <lex_ne.tsv> <output_lex_ne.tlx>", file=sys.stderr)
        sys.exit(2)
    pack_lexicon(sys.argv[1], sys.argv[2])
