#!/usr/bin/env python3
"""Check a NightJar evidence export bundle.

Usage:
    python3 verify_chain.py [BUNDLE]

BUNDLE is the export zip file, or the folder that holds manifest.json. Without BUNDLE, the
script checks the folder above its own folder, because the bundle keeps this script in
verify/.

The script uses only the Python standard library (Python 3.8 or later). It makes no network
connection and writes no files. It checks:

1. manifest.json: the format label, the nonce, the chain head, the record count, and the
   ECDSA P-256 SHA-256 signature over the canonical manifest without its "signature" field.
2. records.jsonl: each line is one canonical JSON object (RFC 8785), the index starts at 0
   and goes up by 1, and each hash is SHA-256(previous hash bytes + canonical record without
   "hash"). The first previous hash is SHA-256("nightjar-export/1" + nonce).
3. raw/: each file has exactly one raw_file record with its SHA-256, and each raw_file record
   has its file.

Exit status:
    0  every check passed
    1  a check failed (the bundle is changed, damaged or incomplete)
    2  the bundle cannot be read, or the command is wrong

The signature shows that the manifest and the chain head were made with the key in the
manifest. It does not show who holds that key. Compare the key fingerprint that this script
prints with the fingerprint that the sender gives you through a different channel.
"""

import base64
import binascii
import hashlib
import os
import re
import stat
import sys
import zipfile
import zlib
from pathlib import Path

FORMAT = "nightjar-export/1"

RECORD_TYPES = frozenset(
    {
        "incident", "finding", "event", "cell", "sample", "paging",
        "gap", "restart", "journal", "download", "arrival", "raw_frame", "raw_file",
    }
)
RECORD_FIELDS = frozenset({"i", "type", "ts", "data", "prev", "hash"})
RAW_PREFIX = "raw/"

# Limits. Input past a limit is refused, never read without bound.
MAX_SAFE_INTEGER = 9007199254740991
MAX_DEPTH = 32
MAX_MANIFEST_BYTES = 1024 * 1024
MAX_LINE_BYTES = 4 * 1024 * 1024
MAX_RECORDS_BYTES = 4 * 1024 * 1024 * 1024
MAX_RECORDS = 50_000_000
MAX_RAW_FILES = 100_000
MAX_RAW_FILE_BYTES = 16 * 1024 * 1024 * 1024
MAX_RAW_TOTAL_BYTES = 64 * 1024 * 1024 * 1024
MAX_ZIP_ENTRIES = 200_000
MAX_NONCE_CHARS = 1024
MAX_KEY_TEXT_CHARS = 4096
READ_CHUNK = 1024 * 1024

HEX64 = re.compile(r"[0-9a-f]{64}")

# Why a record check failed. The codes are the same as in the app's chain verifier.
REASONS = {
    "NOT_JSON": "the line is not valid JSON",
    "NOT_CANONICAL": "the line is not in canonical JSON form",
    "BAD_FIELDS": "the record fields are not correct",
    "WRONG_INDEX": "the record index is not correct",
    "UNKNOWN_TYPE": "the record type is not known",
    "WRONG_PREV": "the previous hash does not match",
    "WRONG_HASH": "the record hash does not match",
    "RAW_FILE_MISSING": "the raw file of the record is missing or cannot be read",
    "RAW_FILE_HASH": "the raw file hash does not match",
    "RAW_FILE_PATH": "the raw file path is not safe, or a record lists it again",
    "COUNT_MISMATCH": "the number of records is not the count in the manifest",
    "HEAD_MISMATCH": "the last hash is not the chain head in the manifest",
    "RAW_FILE_UNLISTED": "a file in raw/ has no record",
    "LINE_TOO_LONG": "the line is longer than the limit",
    "UNREADABLE": "the line cannot be read",
    "RAW_FILE_TOO_LARGE": "the raw file, or all raw files together, are larger than the limit",
    "TOO_MANY_RECORDS": "the file has more records than the limit",
}


# ---------------------------------------------------------------------------------------------
# Strict JSON parser. It follows the app's parser: integers only, no duplicate keys, no raw
# control characters, no lone surrogates, no text after the value, at most 32 levels deep.


class JsonError(ValueError):
    """The text is not valid JSON for the export format."""


_SPACE = " \t\n\r"
_ESCAPES = {'"': '"', "\\": "\\", "/": "/", "b": "\b", "f": "\f", "n": "\n", "r": "\r", "t": "\t"}
_HEX_DIGITS = "0123456789abcdefABCDEF"


class _Parser:
    def __init__(self, text):
        self.text = text
        self.pos = 0

    def fail(self, message):
        raise JsonError("%s at offset %d" % (message, self.pos))

    def skip_space(self):
        text = self.text
        end = len(text)
        pos = self.pos
        while pos < end and text[pos] in _SPACE:
            pos += 1
        self.pos = pos

    def peek(self):
        if self.pos < len(self.text):
            return self.text[self.pos]
        return None

    def value(self, depth):
        if depth > MAX_DEPTH:
            self.fail("nesting is too deep")
        c = self.peek()
        if c is None:
            self.fail("unexpected end of text")
        if c == "{":
            return self.object(depth)
        if c == "[":
            return self.array(depth)
        if c == '"':
            return self.string()
        if c == "-" or "0" <= c <= "9":
            return self.number()
        for word, result in (("true", True), ("false", False), ("null", None)):
            if self.text.startswith(word, self.pos):
                self.pos += len(word)
                return result
        self.fail("unexpected character")
        return None

    def object(self, depth):
        self.pos += 1
        fields = {}
        self.skip_space()
        if self.peek() == "}":
            self.pos += 1
            return fields
        while True:
            self.skip_space()
            if self.peek() != '"':
                self.fail("expected a key")
            key = self.string()
            if key in fields:
                self.fail("duplicate key")
            self.skip_space()
            if self.peek() != ":":
                self.fail("expected a colon")
            self.pos += 1
            self.skip_space()
            fields[key] = self.value(depth + 1)
            self.skip_space()
            c = self.peek()
            if c == ",":
                self.pos += 1
            elif c == "}":
                self.pos += 1
                return fields
            else:
                self.fail("expected a comma or a closing brace")

    def array(self, depth):
        self.pos += 1
        items = []
        self.skip_space()
        if self.peek() == "]":
            self.pos += 1
            return items
        while True:
            self.skip_space()
            items.append(self.value(depth + 1))
            self.skip_space()
            c = self.peek()
            if c == ",":
                self.pos += 1
            elif c == "]":
                self.pos += 1
                return items
            else:
                self.fail("expected a comma or a closing bracket")

    def string(self):
        self.pos += 1
        text = self.text
        end = len(text)
        parts = []
        escaped_surrogate = False
        while True:
            if self.pos >= end:
                self.fail("unterminated string")
            c = text[self.pos]
            self.pos += 1
            if c == '"':
                break
            if c < " ":
                self.pos -= 1
                self.fail("raw control character in string")
            if c != "\\":
                parts.append(c)
                continue
            if self.pos >= end:
                self.fail("unterminated escape")
            e = text[self.pos]
            self.pos += 1
            if e in _ESCAPES:
                parts.append(_ESCAPES[e])
            elif e == "u":
                digits = text[self.pos:self.pos + 4]
                if len(digits) != 4:
                    self.fail("short unicode escape")
                if any(d not in _HEX_DIGITS for d in digits):
                    self.fail("bad unicode escape")
                self.pos += 4
                unit = int(digits, 16)
                if 0xD800 <= unit <= 0xDFFF:
                    escaped_surrogate = True
                parts.append(chr(unit))
            else:
                self.pos -= 1
                self.fail("unknown escape")
        result = "".join(parts)
        if escaped_surrogate:
            # Join escaped surrogate pairs into one character. A lone surrogate fails here.
            try:
                result = result.encode("utf-16-be", "surrogatepass").decode("utf-16-be")
            except UnicodeError:
                self.fail("lone surrogate in string")
        return result

    def number(self):
        start = self.pos
        text = self.text
        if self.peek() == "-":
            self.pos += 1
        c = self.peek()
        if c == "0":
            self.pos += 1
        elif c is not None and "0" <= c <= "9":
            while self.pos < len(text) and "0" <= text[self.pos] <= "9":
                self.pos += 1
                if self.pos - start > 20:
                    self.fail("integer is too large")
        else:
            self.fail("bad number")
        if self.peek() in (".", "e", "E"):
            self.fail("numbers must be integers")
        value = int(text[start:self.pos])
        if not -MAX_SAFE_INTEGER <= value <= MAX_SAFE_INTEGER:
            self.fail("integer is outside the exact JSON range")
        return value


def parse_json(text):
    """Parses one complete JSON value from a str. Raises JsonError on any fault."""
    parser = _Parser(text)
    parser.skip_space()
    result = parser.value(0)
    parser.skip_space()
    if parser.pos != len(text):
        parser.fail("unexpected text after the value")
    return result


# ---------------------------------------------------------------------------------------------
# JSON Canonicalization Scheme (RFC 8785) writer, the same as the app's writer: keys sorted by
# UTF-16 code units, short escapes for \b \t \n \f \r " and \\, lower-case \u00xx for other
# control characters, every other character literal, integers in plain decimal.

_STRING_ESCAPES = {i: "\\u%04x" % i for i in range(0x20)}
_STRING_ESCAPES.update(
    {
        ord("\b"): "\\b", ord("\t"): "\\t", ord("\n"): "\\n", ord("\f"): "\\f",
        ord("\r"): "\\r", ord('"'): '\\"', ord("\\"): "\\\\",
    }
)


def _utf16_key(key):
    # Big-endian UTF-16 bytes compare in the same order as UTF-16 code units.
    return key.encode("utf-16-be", "surrogatepass")


def _write_canonical(value, out):
    if value is None:
        out.append("null")
    elif value is True:
        out.append("true")
    elif value is False:
        out.append("false")
    elif type(value) is int:
        if not -MAX_SAFE_INTEGER <= value <= MAX_SAFE_INTEGER:
            raise ValueError("integer is outside the exact JSON range")
        out.append(str(value))
    elif type(value) is str:
        out.append('"')
        out.append(value.translate(_STRING_ESCAPES))
        out.append('"')
    elif type(value) is list:
        out.append("[")
        for index, item in enumerate(value):
            if index:
                out.append(",")
            _write_canonical(item, out)
        out.append("]")
    elif type(value) is dict:
        out.append("{")
        for index, key in enumerate(sorted(value, key=_utf16_key)):
            if index:
                out.append(",")
            _write_canonical(key, out)
            out.append(":")
            _write_canonical(value[key], out)
        out.append("}")
    else:
        raise ValueError("value has a type that the export format does not use")


def canonical(value):
    """The canonical JSON text of a parsed value."""
    out = []
    _write_canonical(value, out)
    return "".join(out)


# ---------------------------------------------------------------------------------------------
# Hash chain.


def sha256(data):
    return hashlib.sha256(data).digest()


def genesis(nonce):
    """The first previous hash: SHA-256 of the format label and the UTF-8 nonce."""
    return sha256(FORMAT.encode("utf-8") + nonce.encode("utf-8"))


def link(prev_bytes, record_without_hash):
    """The record hash: SHA-256 of the previous hash bytes and the canonical record text."""
    return sha256(prev_bytes + canonical(record_without_hash).encode("utf-8"))


def is_safe_raw_path(path):
    """True for a relative path under raw/ with no empty, "." or ".." part, no backslash, no
    colon and no NUL."""
    if not path.startswith(RAW_PREFIX) or len(path) == len(RAW_PREFIX):
        return False
    if "\\" in path or ":" in path or "\x00" in path:
        return False
    return all(part not in ("", ".", "..") for part in path.split("/"))


class Broken(Exception):
    """A check failed at a record position."""

    def __init__(self, index, reason):
        super().__init__(reason)
        self.index = index
        self.reason = reason


class ChainResult:
    """The outcome of the record checks."""

    def __init__(self, ok, count, head=None, index=None, reason=None):
        self.ok = ok
        self.count = count
        self.head = head
        self.index = index
        self.reason = reason


class _ReadFailure(Exception):
    pass


def iter_lines(stream, max_line=None, max_total=None):
    """Yields the lines of a binary stream without the line feed. A line longer than the
    limit is yielded as None. A last line without a line feed is yielded too. Raises
    _ReadFailure when the stream cannot be read or the total size passes the limit."""
    max_line = MAX_LINE_BYTES if max_line is None else max_line
    max_total = MAX_RECORDS_BYTES if max_total is None else max_total
    buf = bytearray()
    overlong = False
    total = 0
    while True:
        try:
            chunk = stream.read(READ_CHUNK)
        except (OSError, EOFError, zipfile.BadZipFile, zlib.error) as err:
            raise _ReadFailure(str(err))
        if not chunk:
            break
        total += len(chunk)
        if total > max_total:
            raise _ReadFailure("records.jsonl is larger than the limit")
        start = 0
        while True:
            newline = chunk.find(b"\n", start)
            piece = chunk[start:] if newline < 0 else chunk[start:newline]
            if not overlong:
                buf += piece
                if len(buf) > max_line:
                    overlong = True
                    buf = bytearray()
            if newline < 0:
                break
            yield None if overlong else bytes(buf)
            buf = bytearray()
            overlong = False
            start = newline + 1
    if overlong:
        yield None
    elif buf:
        yield bytes(buf)


def _check_line(line, position, prev_bytes, raw, listed):
    """Checks one record line. Returns its hash bytes or raises Broken."""
    if line is None:
        raise Broken(position, "LINE_TOO_LONG")
    try:
        text = line.decode("utf-8")
        parsed = parse_json(text)
    except (UnicodeDecodeError, JsonError):
        raise Broken(position, "NOT_JSON")
    if type(parsed) is not dict:
        raise Broken(position, "BAD_FIELDS")
    if canonical(parsed) != text:
        raise Broken(position, "NOT_CANONICAL")
    if set(parsed) != RECORD_FIELDS:
        raise Broken(position, "BAD_FIELDS")
    index = parsed["i"]
    kind = parsed["type"]
    ts = parsed["ts"]
    data = parsed["data"]
    prev = parsed["prev"]
    digest = parsed["hash"]
    if (
        type(index) is not int
        or type(kind) is not str
        or type(ts) is not int
        or type(data) is not dict
        or type(prev) is not str
        or type(digest) is not str
    ):
        raise Broken(position, "BAD_FIELDS")
    if not HEX64.fullmatch(prev) or not HEX64.fullmatch(digest):
        raise Broken(position, "BAD_FIELDS")
    if index != position:
        raise Broken(position, "WRONG_INDEX")
    if kind not in RECORD_TYPES:
        raise Broken(position, "UNKNOWN_TYPE")
    if bytes.fromhex(prev) != prev_bytes:
        raise Broken(position, "WRONG_PREV")
    without_hash = {key: value for key, value in parsed.items() if key != "hash"}
    expected = link(prev_bytes, without_hash)
    if expected != bytes.fromhex(digest):
        raise Broken(position, "WRONG_HASH")
    if kind == "raw_file":
        path = data.get("path")
        file_hash = data.get("sha256")
        if type(path) is not str or type(file_hash) is not str:
            raise Broken(position, "BAD_FIELDS")
        if not is_safe_raw_path(path) or path in listed:
            raise Broken(position, "RAW_FILE_PATH")
        listed.add(path)
        if path not in raw.paths():
            raise Broken(position, "RAW_FILE_MISSING")
        actual = raw.hash_raw(path)
        if actual is None:
            raise Broken(position, "RAW_FILE_MISSING")
        if actual == "too large":
            raise Broken(position, "RAW_FILE_TOO_LARGE")
        if actual != file_hash:
            raise Broken(position, "RAW_FILE_HASH")
    return expected


def verify_records(lines, nonce, expected_head, expected_count, raw):
    """Checks the record lines with the same algorithm as the app's chain verifier.

    lines is an iterable of bytes lines (None for a line past the length limit). raw gives the
    files under raw/: raw.paths() is the set of paths, raw.hash_raw(path) is the lower-case hex
    SHA-256, None when the file is missing or cannot be read, or "too large" when the file or
    all raw files together pass the limit. Every argument is required.
    """
    prev_bytes = genesis(nonce)
    listed = set()
    position = 0
    try:
        for line in lines:
            if position >= MAX_RECORDS:
                raise Broken(position, "TOO_MANY_RECORDS")
            prev_bytes = _check_line(line, position, prev_bytes, raw, listed)
            position += 1
    except Broken as broken:
        return ChainResult(False, position, index=broken.index, reason=broken.reason)
    except _ReadFailure:
        return ChainResult(False, position, index=position, reason="UNREADABLE")
    if position != expected_count:
        return ChainResult(False, position, index=position, reason="COUNT_MISMATCH")
    head = prev_bytes.hex()
    if head != expected_head:
        return ChainResult(False, position, index=position, reason="HEAD_MISMATCH")
    if not raw.paths() <= listed:
        return ChainResult(False, position, index=position, reason="RAW_FILE_UNLISTED")
    return ChainResult(True, position, head=head)


# ---------------------------------------------------------------------------------------------
# ECDSA P-256 with SHA-256, verification only. Public data, so constant time is not needed.

_P = 0xFFFFFFFF00000001000000000000000000000000FFFFFFFFFFFFFFFFFFFFFFFF
_A = _P - 3
_B = 0x5AC635D8AA3A93E7B3EBBD55769886BC651D06B0CC53B0F63BCE3C3E27D2604B
_N = 0xFFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551
_GX = 0x6B17D1F2E12C4247F8BCE6E563A440F277037D812DEB33A0F4A13945D898C296
_GY = 0x4FE342E2FE1A7F9B8EE7EB4A7C0F9E162BCE33576B315ECECBB6406837BF51F5
_INFINITY = (1, 1, 0)


def _double(p):
    x, y, z = p
    if z == 0 or y == 0:
        return _INFINITY
    yy = y * y % _P
    s = 4 * x * yy % _P
    zz = z * z % _P
    m = 3 * (x - zz) * (x + zz) % _P
    x3 = (m * m - 2 * s) % _P
    y3 = (m * (s - x3) - 8 * yy * yy) % _P
    z3 = 2 * y * z % _P
    return (x3, y3, z3)


def _add(p, q):
    x1, y1, z1 = p
    x2, y2, z2 = q
    if z1 == 0:
        return q
    if z2 == 0:
        return p
    z1z1 = z1 * z1 % _P
    z2z2 = z2 * z2 % _P
    u1 = x1 * z2z2 % _P
    u2 = x2 * z1z1 % _P
    s1 = y1 * z2 * z2z2 % _P
    s2 = y2 * z1 * z1z1 % _P
    if u1 == u2:
        if s1 != s2:
            return _INFINITY
        return _double(p)
    h = (u2 - u1) % _P
    r = (s2 - s1) % _P
    hh = h * h % _P
    hhh = h * hh % _P
    v = u1 * hh % _P
    x3 = (r * r - hhh - 2 * v) % _P
    y3 = (r * (v - x3) - s1 * hhh) % _P
    z3 = z1 * z2 * h % _P
    return (x3, y3, z3)


def _multiply(k, point):
    result = _INFINITY
    for bit in bin(k)[2:]:
        result = _double(result)
        if bit == "1":
            result = _add(result, point)
    return result


def _affine_x(point):
    x, _, z = point
    z_inv = pow(z, _P - 2, _P)
    return x * z_inv * z_inv % _P


def on_curve(x, y):
    """True for a point of P-256 with both coordinates in range."""
    if not (0 <= x < _P and 0 <= y < _P):
        return False
    return (y * y - (x * x * x + _A * x + _B)) % _P == 0


def ecdsa_p256_verify(public_xy, message, r, s):
    """True when (r, s) is a valid ECDSA P-256 SHA-256 signature of message."""
    x, y = public_xy
    if not on_curve(x, y):
        return False
    if not (1 <= r < _N and 1 <= s < _N):
        return False
    e = int.from_bytes(sha256(message), "big")
    w = pow(s, _N - 2, _N)
    u1 = e * w % _N
    u2 = r * w % _N
    point = _add(_multiply(u1, (_GX, _GY, 1)), _multiply(u2, (x, y, 1)))
    if point[2] == 0:
        return False
    return _affine_x(point) % _N == r


# ---------------------------------------------------------------------------------------------
# DER and base64.


class FormatError(ValueError):
    """A key or signature encoding is not valid."""


def _der_element(data, pos):
    """Reads one DER element. Returns (tag, content, next position)."""
    if pos + 2 > len(data):
        raise FormatError("DER element is cut short")
    tag = data[pos]
    first = data[pos + 1]
    pos += 2
    if first < 0x80:
        length = first
    elif first == 0x81:
        if pos + 1 > len(data) or data[pos] < 0x80:
            raise FormatError("DER length is not minimal")
        length = data[pos]
        pos += 1
    elif first == 0x82:
        if pos + 2 > len(data):
            raise FormatError("DER length is cut short")
        length = (data[pos] << 8) | data[pos + 1]
        if length < 0x100:
            raise FormatError("DER length is not minimal")
        pos += 2
    else:
        raise FormatError("DER length form is not supported")
    end = pos + length
    if end > len(data):
        raise FormatError("DER element is cut short")
    return tag, data[pos:end], end


def _der_positive_integer(content):
    if not content or len(content) > 33:
        raise FormatError("DER integer has a bad length")
    if content[0] & 0x80:
        raise FormatError("DER integer is negative")
    if content[0] == 0 and len(content) > 1 and not content[1] & 0x80:
        raise FormatError("DER integer is not minimal")
    return int.from_bytes(content, "big")


_EC_ALGORITHM = bytes.fromhex(
    # SEQUENCE content: OID 1.2.840.10045.2.1 (EC public key), OID 1.2.840.10045.3.1.7 (P-256)
    "06072a8648ce3d0201" "06082a8648ce3d030107"
)


def parse_spki_p256(der):
    """The (x, y) point of a DER SubjectPublicKeyInfo for an uncompressed P-256 key."""
    tag, content, end = _der_element(der, 0)
    if tag != 0x30 or end != len(der):
        raise FormatError("public key is not one DER sequence")
    tag, algorithm, pos = _der_element(content, 0)
    if tag != 0x30 or algorithm != _EC_ALGORITHM:
        raise FormatError("public key is not an EC P-256 key")
    tag, bits, pos = _der_element(content, pos)
    if tag != 0x03 or pos != len(content):
        raise FormatError("public key has no single bit string")
    if len(bits) != 66 or bits[0] != 0 or bits[1] != 0x04:
        raise FormatError("public key is not an uncompressed P-256 point")
    x = int.from_bytes(bits[2:34], "big")
    y = int.from_bytes(bits[34:66], "big")
    if not on_curve(x, y):
        raise FormatError("public key point is not on the P-256 curve")
    return x, y


def parse_der_signature(der):
    """The (r, s) values of a DER ECDSA signature."""
    tag, content, end = _der_element(der, 0)
    if tag != 0x30 or end != len(der):
        raise FormatError("signature is not one DER sequence")
    tag, r_bytes, pos = _der_element(content, 0)
    if tag != 0x02:
        raise FormatError("signature r is not an integer")
    tag, s_bytes, pos = _der_element(content, pos)
    if tag != 0x02 or pos != len(content):
        raise FormatError("signature s is not an integer")
    return _der_positive_integer(r_bytes), _der_positive_integer(s_bytes)


def strict_base64(text):
    """Decodes standard base64 with padding. Any other form raises FormatError."""
    if len(text) > MAX_KEY_TEXT_CHARS:
        raise FormatError("base64 text is too long")
    try:
        data = base64.b64decode(text.encode("ascii"), validate=True)
    except (UnicodeEncodeError, binascii.Error):
        raise FormatError("text is not valid base64")
    if base64.b64encode(data).decode("ascii") != text:
        raise FormatError("base64 text is not in its standard form")
    return data


# ---------------------------------------------------------------------------------------------
# Bundle access. A bundle is a folder or a zip file. Nothing is extracted, and links are not
# followed.


class BundleError(Exception):
    """The bundle cannot be opened. Exit status 2."""


class BundleProblem(Exception):
    """The bundle can be opened but its structure is not acceptable. Exit status 1."""


def _hash_stream(stream, budget):
    """Returns (lower-case hex SHA-256 or "too large", bytes read). The stream may give at most
    MAX_RAW_FILE_BYTES and at most budget bytes."""
    limit = min(MAX_RAW_FILE_BYTES, max(budget, 0))
    digest = hashlib.sha256()
    total = 0
    while True:
        chunk = stream.read(READ_CHUNK)
        if not chunk:
            return digest.hexdigest(), total
        total += len(chunk)
        if total > limit:
            return "too large", total
        digest.update(chunk)


def is_link_stat(info):
    """True for a symbolic link, and on Windows for every reparse point (a junction, a mount
    point or a symbolic link). Such an entry is never followed."""
    if stat.S_ISLNK(info.st_mode):
        return True
    return bool(getattr(info, "st_file_attributes", 0) & stat.FILE_ATTRIBUTE_REPARSE_POINT)


def _reason(err):
    return err.strerror or str(err) or type(err).__name__


class FolderBundle:
    def __init__(self, root):
        self.root = root
        self._raw = None
        self._raw_bytes = 0

    def close(self):
        pass

    def _relative(self, full):
        try:
            return Path(full).relative_to(self.root).as_posix()
        except (TypeError, ValueError):
            return "raw/"

    def _regular(self, relative):
        """Returns (path, size) of a plain file, or None when there is no plain file there.
        Raises OSError when the entry exists but cannot be examined."""
        full = self.root.joinpath(*relative.split("/"))
        try:
            info = os.lstat(full)
        except (FileNotFoundError, NotADirectoryError):
            return None
        if is_link_stat(info) or not stat.S_ISREG(info.st_mode):
            return None
        return full, info.st_size

    def read_small(self, name, limit):
        try:
            found = self._regular(name)
            if found is None:
                return None
            full, size = found
            if size > limit:
                raise BundleProblem("%s is larger than the limit" % name)
            with open(full, "rb") as handle:
                data = handle.read(limit + 1)
        except OSError as err:
            raise BundleError("%s cannot be read: %s" % (name, _reason(err)))
        if len(data) > limit:
            raise BundleProblem("%s is larger than the limit" % name)
        return data

    def open_stream(self, name):
        try:
            found = self._regular(name)
            if found is None:
                return None
            return open(found[0], "rb")
        except OSError as err:
            raise BundleError("%s cannot be read: %s" % (name, _reason(err)))

    def paths(self):
        if self._raw is None:
            self._raw = self._scan_raw()
        return self._raw

    def _scan_raw(self):
        raw_dir = self.root / "raw"
        try:
            info = os.lstat(raw_dir)
        except (FileNotFoundError, NotADirectoryError):
            return frozenset()
        except OSError:
            raise BundleProblem("raw/ cannot be read")
        if is_link_stat(info) or not stat.S_ISDIR(info.st_mode):
            raise BundleProblem("raw/ is not a plain folder")

        def refuse(err):
            raise BundleProblem("%s cannot be read" % self._relative(err.filename))

        found = set()
        for folder, dirs, files in os.walk(raw_dir, onerror=refuse, followlinks=False):
            relative = self._relative(folder)
            # A link or junction to a folder is listed as an entry, never entered.
            entered = []
            for name in dirs:
                full = os.path.join(folder, name)
                try:
                    linked = is_link_stat(os.lstat(full))
                except OSError:
                    raise BundleProblem("%s cannot be read" % self._relative(full))
                if linked:
                    files.append(name)
                else:
                    entered.append(name)
            dirs[:] = entered
            for name in files:
                found.add(relative + "/" + name)
                if len(found) > MAX_RAW_FILES:
                    raise BundleProblem("raw/ has more files than the limit")
        return frozenset(found)

    def hash_raw(self, path):
        try:
            found = self._regular(path)
            if found is None:
                return None
            with open(found[0], "rb") as handle:
                result, size = _hash_stream(handle, MAX_RAW_TOTAL_BYTES - self._raw_bytes)
        except OSError:
            # A file that cannot be read gives the same reason as in a zip bundle.
            return None
        self._raw_bytes += size
        return result


class ZipBundle:
    def __init__(self, path):
        try:
            self.zip = zipfile.ZipFile(path)
        except (OSError, zipfile.BadZipFile) as err:
            raise BundleError("the file cannot be read as a zip file: %s" % err)
        try:
            infos = self.zip.infolist()
            if len(infos) > MAX_ZIP_ENTRIES:
                raise BundleProblem("the zip file has more entries than the limit")
            self.entries = {}
            self._raw_bytes = 0
            for info in infos:
                original = info.orig_filename
                if original != info.filename or "\\" in original or "\x00" in original:
                    # The zip reader changes such a name (a backslash turns into a folder
                    # separator, a NUL cuts the name), so the name that was signed is not the
                    # name that is read.
                    raise BundleProblem("a zip entry name is not safe: %r" % original)
                if info.filename in self.entries:
                    raise BundleProblem("the zip file has two entries named %r" % info.filename)
                if not info.filename.endswith("/"):
                    self.entries[info.filename] = info
        except BaseException:
            self.zip.close()
            raise
        self._raw = frozenset(
            name for name in self.entries if name.startswith(RAW_PREFIX)
        )
        if len(self._raw) > MAX_RAW_FILES:
            self.zip.close()
            raise BundleProblem("raw/ has more files than the limit")

    def close(self):
        self.zip.close()

    def _info(self, name):
        info = self.entries.get(name)
        if info is None or info.flag_bits & 0x1:
            return None
        return info

    def read_small(self, name, limit):
        info = self._info(name)
        if info is None:
            return None
        if info.file_size > limit:
            raise BundleProblem("%s is larger than the limit" % name)
        try:
            with self.zip.open(info) as handle:
                data = handle.read(limit + 1)
        except (OSError, EOFError, zipfile.BadZipFile, zlib.error, NotImplementedError):
            raise BundleProblem("%s cannot be read from the zip file" % name)
        if len(data) > limit:
            raise BundleProblem("%s is larger than the limit" % name)
        return data

    def open_stream(self, name):
        info = self._info(name)
        if info is None:
            return None
        try:
            return self.zip.open(info)
        except (OSError, zipfile.BadZipFile, NotImplementedError):
            return None

    def paths(self):
        return self._raw

    def hash_raw(self, path):
        info = self._info(path)
        if info is None:
            return None
        try:
            with self.zip.open(info) as handle:
                result, size = _hash_stream(handle, MAX_RAW_TOTAL_BYTES - self._raw_bytes)
        except (OSError, EOFError, zipfile.BadZipFile, zlib.error, NotImplementedError):
            # A damaged entry cannot give the bytes that were signed. It gives the same reason
            # as a file that cannot be read in a folder bundle.
            return None
        self._raw_bytes += size
        return result


def open_bundle(path):
    if path.is_dir():
        return FolderBundle(path)
    if path.is_file():
        return ZipBundle(path)
    raise BundleError("%s is not a file or a folder" % path)


# ---------------------------------------------------------------------------------------------
# Manifest and report.


class Report:
    def __init__(self):
        self.problems = []
        self.chain = None
        self.signature_ok = False
        self.key_fingerprint = None
        self.record_count = None
        self.chain_head = None

    @property
    def ok(self):
        return not self.problems and self.signature_ok and self.chain is not None and self.chain.ok


def _manifest_fields(manifest, report):
    """Checks the manifest fields. Returns (nonce, head, count, key point, signature) or None."""
    if type(manifest) is not dict:
        report.problems.append("manifest.json is not a JSON object")
        return None
    wanted = {
        "format": str, "nonce": str, "chain_head": str, "record_count": int,
        "public_key": str, "signature": str,
    }
    for name, kind in wanted.items():
        if type(manifest.get(name)) is not kind:
            report.problems.append("manifest field %r is missing or has the wrong type" % name)
    if report.problems:
        return None
    if manifest["format"] != FORMAT:
        report.problems.append("manifest format is not %s" % FORMAT)
    nonce = manifest["nonce"]
    if not nonce or len(nonce) > MAX_NONCE_CHARS:
        report.problems.append("manifest nonce is empty or too long")
    head = manifest["chain_head"]
    if not HEX64.fullmatch(head):
        report.problems.append("manifest chain_head is not 64 lower-case hex digits")
    count = manifest["record_count"]
    if count < 0:
        report.problems.append("manifest record_count is negative")
    try:
        key_der = strict_base64(manifest["public_key"])
        point = parse_spki_p256(key_der)
        report.key_fingerprint = sha256(key_der).hex()
    except FormatError as err:
        report.problems.append("manifest public_key: %s" % err)
        point = None
    try:
        signature = parse_der_signature(strict_base64(manifest["signature"]))
    except FormatError as err:
        report.problems.append("manifest signature: %s" % err)
        signature = None
    if report.problems:
        return None
    return nonce, head, count, point, signature


def check_bundle(bundle):
    """Runs every check on an open bundle and returns a Report."""
    report = Report()
    try:
        manifest_bytes = bundle.read_small("manifest.json", MAX_MANIFEST_BYTES)
    except BundleProblem as problem:
        report.problems.append(str(problem))
        return report
    if manifest_bytes is None:
        report.problems.append("manifest.json is missing or is not a plain file")
        return report
    try:
        manifest = parse_json(manifest_bytes.decode("utf-8"))
    except (UnicodeDecodeError, JsonError) as err:
        report.problems.append("manifest.json is not valid JSON: %s" % err)
        return report
    fields = _manifest_fields(manifest, report)
    if fields is None:
        return report
    nonce, head, count, point, (r, s) = fields
    report.record_count = count
    report.chain_head = head

    unsigned = {key: value for key, value in manifest.items() if key != "signature"}
    report.signature_ok = ecdsa_p256_verify(point, canonical(unsigned).encode("utf-8"), r, s)
    if not report.signature_ok:
        report.problems.append("the manifest signature is not valid")

    try:
        bundle.paths()
    except BundleProblem as problem:
        report.problems.append(str(problem))
        return report
    stream = bundle.open_stream("records.jsonl")
    if stream is None:
        report.problems.append("records.jsonl is missing or is not a plain file")
        return report
    with stream:
        report.chain = verify_records(iter_lines(stream), nonce, head, count, bundle)
    return report


def print_report(target, report, out):
    out.write("NightJar export check\n")
    out.write("Bundle: %s\n" % target)
    if report.key_fingerprint:
        out.write("Signing key SHA-256: %s\n" % report.key_fingerprint)
    if report.record_count is not None:
        out.write("Records in manifest: %d\n" % report.record_count)
    for problem in report.problems:
        out.write("Problem: %s\n" % problem)
    chain = report.chain
    if chain is not None:
        if chain.ok:
            out.write("Records checked: %d\n" % chain.count)
            out.write("Chain head: %s\n" % chain.head)
        else:
            out.write(
                "First broken record: %d (%s: %s)\n"
                % (chain.index, chain.reason, REASONS.get(chain.reason, chain.reason))
            )
    out.write("Result: %s\n" % ("OK" if report.ok else "FAILED"))


USAGE = "Usage: python3 verify_chain.py [BUNDLE]\n"


def main(argv=None):
    try:
        return _main(argv)
    except Exception as err:
        # Last resort: a failure that no check expects still gives a clear message and exit
        # status 2, never a traceback.
        sys.stderr.write("Error: %s\n" % (str(err) or type(err).__name__))
        return 2


def _main(argv):
    args = sys.argv[1:] if argv is None else list(argv)
    if args and args[0] in ("-h", "--help"):
        sys.stdout.write(USAGE)
        return 0
    if len(args) > 1:
        sys.stderr.write(USAGE)
        return 2
    if args:
        target = Path(args[0])
    else:
        target = Path(__file__).resolve().parent.parent
    try:
        bundle = open_bundle(target)
    except BundleError as err:
        sys.stderr.write("Error: %s\n" % err)
        return 2
    except BundleProblem as problem:
        report = Report()
        report.problems.append(str(problem))
        print_report(target, report, sys.stdout)
        return 1
    try:
        report = check_bundle(bundle)
    except BundleError as err:
        sys.stderr.write("Error: %s\n" % err)
        return 2
    finally:
        bundle.close()
    print_report(target, report, sys.stdout)
    return 0 if report.ok else 1


if __name__ == "__main__":
    sys.exit(main())
