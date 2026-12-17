"""The two UDP layouts (API specification 5.2).

Text, ``SSN1``: one ASCII header line ``SSN1 <kid> <signature>``, then the position as a positional JSON array.
Binary, ``SSN2``: ``"SSN2" | kid (16 bytes) | signature (16 bytes) | payload``, big endian, one byte lengths.
The reference implementation is ``BinaryUdpCodec`` and ``TextUdpCodec`` in the ``safesky-network-api`` module;
the shared test vectors (``sdk/test-vectors``) keep the two in agreement.
"""

from __future__ import annotations

import json
import math
import struct
from typing import Any, List, Optional, Tuple

from . import _signing
from .models import GROUNDED, TYPE_CODES, Advisory, Position, Refusal, TrafficItem

TEXT_PREFIX = b"SSN1"
BINARY_PREFIX = b"SSN2"
REPLY_TRAFFIC = 0x01
REPLY_REFUSAL = 0x02

FLAG_CALL_SIGN = 0x01
FLAG_VERTICAL_RATE = 0x02
FLAG_ACCURACY = 0x04
FLAG_ALTITUDE_ACCURACY = 0x08
REPLY_FLAG_DISTANCE = 0x04
REPLY_FLAG_TRANSPONDER = 0x08
REPLY_FLAG_ADVISORY_RADIUS = 0x10
RF_IDS_SHIFT = 4


def _round(x: float) -> int:
    """Rounds half up, as Java's Math.round does (Python's round() rounds half to even)."""
    return int(math.floor(x + 0.5))


def _number(x: Optional[float]) -> Any:
    """A number for the text layout: integral values are written without a decimal part."""
    if x is None:
        return None
    if isinstance(x, float) and x.is_integer():
        return int(x)
    return x


def type_code(aircraft_type: str) -> int:
    return TYPE_CODES.index(aircraft_type)


def type_name(code: int) -> str:
    return TYPE_CODES[code] if 0 <= code < len(TYPE_CODES) else "UNKNOWN"


# ---------------------------------------------------------------- positions

def text_payload(p: Position) -> bytes:
    row = [p.id, _number(p.latitude), _number(p.longitude), _number(p.altitude), p.last_update,
           _number(p.ground_speed), _number(p.course), type_code(p.aircraft_type),
           "G" if p.status == GROUNDED else "A", _number(p.vertical_rate), p.call_sign, p.rf_ids]
    # Trailing optional elements may be left out (elements 9 to 11).
    while len(row) > 9 and row[-1] is None:
        row.pop()
    return json.dumps(row, separators=(",", ":"), ensure_ascii=True).encode("ascii")


def binary_payload(p: Position) -> bytes:
    ident = p.id.encode("ascii")
    call_sign = p.call_sign.encode("ascii") if p.call_sign is not None else None
    rf_ids = list(p.rf_ids or [])[:3]
    flags = ((FLAG_CALL_SIGN if call_sign is not None else 0)
             | (FLAG_VERTICAL_RATE if p.vertical_rate is not None else 0)
             | (FLAG_ACCURACY if p.accuracy is not None else 0)
             | (FLAG_ALTITUDE_ACCURACY if p.altitude_accuracy is not None else 0)
             | (len(rf_ids) << RF_IDS_SHIFT))
    out = bytearray([flags, len(ident)]) + ident
    out += struct.pack(">iihIHHBB",
                       _round(p.latitude * 1e7), _round(p.longitude * 1e7), _round(p.altitude),
                       p.last_update & 0xFFFFFFFF, _round(p.ground_speed * 10), _round(p.course * 10),
                       type_code(p.aircraft_type), 0 if p.status == GROUNDED else 1)
    if p.vertical_rate is not None:
        out += struct.pack(">h", _round(p.vertical_rate * 10))
    if p.accuracy is not None:
        out += struct.pack(">H", _round(p.accuracy))
    if p.altitude_accuracy is not None:
        out += struct.pack(">H", _round(p.altitude_accuracy))
    if call_sign is not None:
        out += bytes([len(call_sign)]) + call_sign
    for rf in rf_ids:
        raw = rf.encode("ascii")
        out += bytes([len(raw)]) + raw
    return bytes(out)


def text_datagram(api_key: str, p: Position) -> bytes:
    payload = text_payload(p)
    signature = _signing.sign_udp(_signing.derive_key(api_key, _signing.INFO_UDP), payload)
    header = f"SSN1 {_signing.derive_kid(api_key)} {_signing.b64url(signature)}\n".encode("ascii")
    return header + payload


def binary_datagram(api_key: str, p: Position) -> bytes:
    payload = binary_payload(p)
    signature = _signing.sign_udp(_signing.derive_key(api_key, _signing.INFO_UDP), payload)
    return BINARY_PREFIX + _signing.kid_bytes(api_key) + signature + payload


# ---------------------------------------------------------------- replies

class Reply:
    """One reply datagram: part ``index`` of ``total`` with its aircraft, or a refusal."""

    def __init__(self, index: int = 1, total: int = 1, items: Optional[List[TrafficItem]] = None,
                 refusal: Optional[Refusal] = None):
        self.index = index
        self.total = total
        self.items = items or []
        self.refusal = refusal


def _item_from_row(row: List[Any]) -> TrafficItem:
    row = list(row) + [None] * (14 - len(row))
    # A fourteenth element is an advisory's radius in metres (specification 4.9, 5.2).
    radius = row[13]
    return TrafficItem(id=row[0], latitude=row[1], longitude=row[2], altitude=row[3], last_update=row[4],
                       ground_speed=row[5], course=row[6], aircraft_type=type_name(int(row[7] or 0)),
                       status=GROUNDED if row[8] == "G" else "AIRBORNE", vertical_rate=row[9], call_sign=row[10],
                       transponder_type=row[11], distance=row[12],
                       advisory=Advisory(radius=int(radius)) if isinstance(radius, (int, float)) else None)


def decode_text_reply(data: bytes) -> Reply:
    head, _, body = data.partition(b"\n")
    parts = head.decode("ascii", "replace").split()
    if len(parts) >= 2 and parts[1] == "ERR":
        d = json.loads(body.decode("utf-8"))
        return Reply(refusal=Refusal(status=int(d.get("status", 400)), reason=d.get("reason", ""),
                                     field=d.get("field"), message=d.get("message", "")))
    if len(parts) < 3 or parts[1] != "OK":
        raise ValueError("not a text reply")
    index, total = (int(x) for x in parts[2].split("/"))
    rows = json.loads(body.decode("utf-8")) if body.strip() else []
    return Reply(index=index, total=total, items=[_item_from_row(r) for r in rows])


def _string(b: bytes, o: int) -> Tuple[str, int]:
    n = b[o]
    return b[o + 1:o + 1 + n].decode("ascii"), o + 1 + n


def decode_binary_reply(data: bytes) -> Reply:
    if data[:4] != BINARY_PREFIX:
        raise ValueError("not a binary reply")
    kind = data[4]
    if kind == REPLY_REFUSAL:
        status = struct.unpack_from(">H", data, 5)[0]
        reason, o = _string(data, 7)
        field_name, o = _string(data, o)
        length = struct.unpack_from(">H", data, o)[0]
        message = data[o + 2:o + 2 + length].decode("utf-8", "replace")
        return Reply(refusal=Refusal(status=status, reason=reason, field=field_name or None, message=message))
    if kind != REPLY_TRAFFIC:
        raise ValueError(f"unknown binary reply type {kind}")
    index, total, count = data[5], data[6], data[7]
    o, items = 8, []
    for _ in range(count):
        ident, o = _string(data, o)
        lat, lng, alt, ts, gs, course, code, status, flags = struct.unpack_from(">iihIHHBBB", data, o)
        o += struct.calcsize(">iihIHHBBB")
        item = TrafficItem(id=ident, latitude=lat / 1e7, longitude=lng / 1e7, altitude=alt, last_update=ts,
                           ground_speed=gs / 10, course=course / 10, aircraft_type=type_name(code),
                           status=GROUNDED if status == 0 else "AIRBORNE")
        if flags & FLAG_VERTICAL_RATE:
            item.vertical_rate = struct.unpack_from(">h", data, o)[0] / 10
            o += 2
        if flags & REPLY_FLAG_DISTANCE:
            item.distance = struct.unpack_from(">I", data, o)[0]
            o += 4
        if flags & FLAG_CALL_SIGN:
            item.call_sign, o = _string(data, o)
        if flags & REPLY_FLAG_TRANSPONDER:
            item.transponder_type, o = _string(data, o)
        if flags & REPLY_FLAG_ADVISORY_RADIUS:
            # An advisory's radius in metres (specification 4.9, 5.2); a reader that skipped it would misread
            # every item after the advisory.
            item.advisory = Advisory(radius=struct.unpack_from(">H", data, o)[0])
            o += 2
        items.append(item)
    return Reply(index=index, total=total, items=items)


def decode_reply(data: bytes) -> Reply:
    if data[:4] == BINARY_PREFIX:
        return decode_binary_reply(data)
    if data[:4] == TEXT_PREFIX:
        return decode_text_reply(data)
    raise ValueError("not a SafeSky Network API reply")


# ---------------------------------------------------------------- reply encoding, for tests and vectors

def encode_binary_reply(index: int, total: int, items: List[TrafficItem]) -> bytes:
    """Mirrors ``BinaryUdpCodec.encodeReply`` (the server): integer speeds, course and vertical rate."""
    out = bytearray(BINARY_PREFIX) + bytes([REPLY_TRAFFIC, index, total, len(items)])
    for t in items:
        ident = t.id.encode("ascii")[:20]
        call_sign = t.call_sign.encode("ascii")[:16] if t.call_sign is not None else None
        transponder = t.transponder_type.encode("ascii")[:12] if t.transponder_type is not None else None
        radius = t.advisory.radius if t.is_advisory and t.advisory is not None else None
        flags = ((FLAG_CALL_SIGN if call_sign is not None else 0)
                 | (FLAG_VERTICAL_RATE if t.vertical_rate is not None else 0)
                 | (REPLY_FLAG_DISTANCE if t.distance is not None else 0)
                 | (REPLY_FLAG_TRANSPONDER if transponder is not None else 0)
                 | (REPLY_FLAG_ADVISORY_RADIUS if radius is not None else 0))
        out += bytes([len(ident)]) + ident
        out += struct.pack(">iihIHHBBB", _round(t.latitude * 1e7), _round(t.longitude * 1e7), int(t.altitude or 0),
                           t.last_update & 0xFFFFFFFF, int(t.ground_speed or 0) * 10, int(t.course or 0) * 10,
                           type_code(t.aircraft_type), 0 if t.status == GROUNDED else 1, flags)
        if t.vertical_rate is not None:
            out += struct.pack(">h", int(t.vertical_rate) * 10)
        if t.distance is not None:
            out += struct.pack(">I", t.distance)
        if call_sign is not None:
            out += bytes([len(call_sign)]) + call_sign
        if transponder is not None:
            out += bytes([len(transponder)]) + transponder
        if radius is not None:
            out += struct.pack(">H", min(int(radius), 0xFFFF))
    return bytes(out)


def text_reply_rows(items: List[TrafficItem]) -> List[List[Any]]:
    """Mirrors ``TextUdpCodec.encodeReply`` (the server): thirteen elements, fourteen for an advisory's radius."""
    rows = []
    for t in items:
        row = [t.id, t.latitude, t.longitude, t.altitude, t.last_update, t.ground_speed, t.course,
               type_code(t.aircraft_type), "G" if t.status == GROUNDED else "A", t.vertical_rate, t.call_sign,
               t.transponder_type, t.distance]
        if t.is_advisory and t.advisory is not None and t.advisory.radius is not None:
            row.append(t.advisory.radius)
        rows.append(row)
    return rows


def encode_binary_refusal(r: Refusal) -> bytes:
    reason = r.reason.encode("ascii")
    field_name = (r.field or "").encode("ascii")
    message = r.message.encode("utf-8")[:300]
    return (BINARY_PREFIX + bytes([REPLY_REFUSAL]) + struct.pack(">H", r.status) + bytes([len(reason)]) + reason
            + bytes([len(field_name)]) + field_name + struct.pack(">H", len(message)) + message)
