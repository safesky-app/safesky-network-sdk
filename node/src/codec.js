// The two UDP layouts (API specification 5.2).
//
// Text, `SSN1`: one ASCII header line `SSN1 <kid> <signature>`, then the position as a positional JSON array.
// Binary, `SSN2`: "SSN2" | kid (16 bytes) | signature (16 bytes) | payload, big endian, one byte lengths.
// The reference implementation is BinaryUdpCodec and TextUdpCodec in the safesky-network-api module; the
// shared test vectors (../test-vectors) keep the two in agreement.

import { b64url, deriveKey, deriveKid, INFO_UDP, kidBytes, signUdp } from './signing.js';
import { GROUNDED, isAdvisory, TYPE_CODES } from './models.js';

export const TEXT_PREFIX = Buffer.from('SSN1', 'ascii');
export const BINARY_PREFIX = Buffer.from('SSN2', 'ascii');
export const REPLY_TRAFFIC = 0x01;
export const REPLY_REFUSAL = 0x02;

const FLAG_CALL_SIGN = 0x01;
const FLAG_VERTICAL_RATE = 0x02;
const FLAG_ACCURACY = 0x04;
const FLAG_ALTITUDE_ACCURACY = 0x08;
const REPLY_FLAG_DISTANCE = 0x04;
const REPLY_FLAG_TRANSPONDER = 0x08;
const REPLY_FLAG_ADVISORY_RADIUS = 0x10;
const RF_IDS_SHIFT = 4;

const given = (x) => x !== undefined && x !== null;

/** Rounds half up, as Java's Math.round does: floor(x + 0.5). */
export function round(x) {
  return Math.floor(x + 0.5);
}

export function typeCode(aircraftType) {
  const code = TYPE_CODES.indexOf(aircraftType);
  if (code < 0) throw new TypeError(`aircraftType: unknown type ${aircraftType}`);
  return code;
}

export function typeName(code) {
  return Number.isInteger(code) && code >= 0 && code < TYPE_CODES.length ? TYPE_CODES[code] : 'UNKNOWN';
}

/** Compact JSON in ASCII: every character outside space to tilde is written as \uXXXX, as Python's json does. */
function asciiJson(value) {
  return JSON.stringify(value).replace(/[\u007f-￿]/g,
    (c) => '\\u' + c.charCodeAt(0).toString(16).padStart(4, '0'));
}

function ascii(text, name) {
  if (!/^[\x00-\x7f]*$/.test(text)) throw new TypeError(`${name}: ASCII characters only`);
  return Buffer.from(text, 'ascii');
}

/** Writes big endian integers, refusing values outside the range of the field. */
class Writer {
  constructor() { this.parts = []; }

  byte(value) { this.parts.push(Buffer.from([value & 0xff])); }

  bytes(buffer) { this.parts.push(buffer); }

  string(buffer) {
    if (buffer.length > 255) throw new RangeError('a string of the binary layout is at most 255 bytes');
    this.byte(buffer.length);
    this.bytes(buffer);
  }

  int(name, value, size, signed) {
    const bits = size * 8;
    const min = signed ? -(2 ** (bits - 1)) : 0;
    const max = signed ? 2 ** (bits - 1) - 1 : 2 ** bits - 1;
    if (!Number.isInteger(value) || value < min || value > max) {
      throw new RangeError(`${name}: ${value} is out of the range of the binary layout`);
    }
    const b = Buffer.alloc(size);
    if (signed) b.writeIntBE(value, 0, size); else b.writeUIntBE(value, 0, size);
    this.parts.push(b);
  }

  done() { return Buffer.concat(this.parts); }
}

// ---------------------------------------------------------------- positions

/** The text payload: the positional JSON array, compact, ASCII. */
export function textPayload(p) {
  const row = [p.id, p.latitude, p.longitude, p.altitude, p.lastUpdate, p.groundSpeed, p.course,
    typeCode(p.aircraftType), p.status === GROUNDED ? 'G' : 'A', p.verticalRate ?? null, p.callSign ?? null,
    p.rfIds ?? null];
  // Trailing optional elements may be left out (elements 9 to 11).
  while (row.length > 9 && row[row.length - 1] === null) row.pop();
  return Buffer.from(asciiJson(row), 'ascii');
}

/** The binary payload, big endian, one byte lengths. */
export function binaryPayload(p) {
  const ident = ascii(p.id, 'id');
  const callSign = given(p.callSign) ? ascii(p.callSign, 'callSign') : null;
  const rfIds = (p.rfIds ?? []).slice(0, 3);
  const flags = (callSign !== null ? FLAG_CALL_SIGN : 0)
    | (given(p.verticalRate) ? FLAG_VERTICAL_RATE : 0)
    | (given(p.accuracy) ? FLAG_ACCURACY : 0)
    | (given(p.altitudeAccuracy) ? FLAG_ALTITUDE_ACCURACY : 0)
    | (rfIds.length << RF_IDS_SHIFT);
  const w = new Writer();
  w.byte(flags);
  w.string(ident);
  w.int('latitude', round(p.latitude * 1e7), 4, true);
  w.int('longitude', round(p.longitude * 1e7), 4, true);
  w.int('altitude', round(p.altitude), 2, true);
  w.int('lastUpdate', p.lastUpdate % 2 ** 32, 4, false);
  w.int('groundSpeed', round(p.groundSpeed * 10), 2, false);
  w.int('course', round(p.course * 10), 2, false);
  w.byte(typeCode(p.aircraftType));
  w.byte(p.status === GROUNDED ? 0 : 1);
  if (given(p.verticalRate)) w.int('verticalRate', round(p.verticalRate * 10), 2, true);
  if (given(p.accuracy)) w.int('accuracy', round(p.accuracy), 2, false);
  if (given(p.altitudeAccuracy)) w.int('altitudeAccuracy', round(p.altitudeAccuracy), 2, false);
  if (callSign !== null) w.string(callSign);
  for (const rf of rfIds) w.string(ascii(rf, 'rfIds'));
  return w.done();
}

/** The full text datagram: header line, then the signed payload. */
export function textDatagram(apiKey, p) {
  const payload = textPayload(p);
  const signature = signUdp(deriveKey(apiKey, INFO_UDP), payload);
  const header = Buffer.from(`SSN1 ${deriveKid(apiKey)} ${b64url(signature)}\n`, 'ascii');
  return Buffer.concat([header, payload]);
}

/** The full binary datagram: "SSN2", kid, signature, payload. */
export function binaryDatagram(apiKey, p) {
  const payload = binaryPayload(p);
  const signature = signUdp(deriveKey(apiKey, INFO_UDP), payload);
  return Buffer.concat([BINARY_PREFIX, kidBytes(apiKey), signature, payload]);
}

// ---------------------------------------------------------------- replies

// A decoded reply: `{ index, total, items, refusal }`. `refusal` is null for traffic.

/** The advisory of a UDP item: the radius only, the datagrams carry neither the remarks nor the area. */
function radiusOnly(radius) {
  return { radius, remarks: null, area: null };
}

function itemFromRow(row) {
  const r = [...row];
  while (r.length < 14) r.push(null);
  // A fourteenth element is an advisory's radius in metres (specification 4.9, 5.2).
  const radius = typeof r[13] === 'number' ? Math.trunc(r[13]) : null;
  return {
    id: r[0], latitude: r[1], longitude: r[2], altitude: r[3], lastUpdate: r[4], groundSpeed: r[5], course: r[6],
    aircraftType: typeName(Math.trunc(Number(r[7] || 0))), status: r[8] === 'G' ? GROUNDED : 'AIRBORNE',
    verticalRate: r[9], callSign: r[10], transponderType: r[11], distance: r[12],
    advisory: radius !== null ? radiusOnly(radius) : null,
  };
}

export function decodeTextReply(data) {
  const cut = data.indexOf(0x0a);
  const head = (cut < 0 ? data : data.subarray(0, cut)).toString('ascii');
  const body = cut < 0 ? '' : data.subarray(cut + 1).toString('utf8');
  const parts = head.trim().split(/\s+/);
  if (parts.length >= 2 && parts[1] === 'ERR') {
    const d = JSON.parse(body);
    return {
      index: 1, total: 1, items: [],
      refusal: { status: Number.parseInt(d.status ?? 400, 10), reason: d.reason ?? '', field: d.field ?? null,
        message: d.message ?? '' },
    };
  }
  if (parts.length < 3 || parts[1] !== 'OK') throw new Error('not a text reply');
  const [index, total] = parts[2].split('/').map((x) => {
    const n = Number.parseInt(x, 10);
    if (!Number.isInteger(n)) throw new Error('not a text reply');
    return n;
  });
  const rows = body.trim() ? JSON.parse(body) : [];
  return { index, total, items: rows.map(itemFromRow), refusal: null };
}

function readString(b, o) {
  const n = b[o];
  if (n === undefined || o + 1 + n > b.length) throw new RangeError('truncated reply');
  return [b.subarray(o + 1, o + 1 + n).toString('ascii'), o + 1 + n];
}

export function decodeBinaryReply(data) {
  if (data.length < 5 || !data.subarray(0, 4).equals(BINARY_PREFIX)) throw new Error('not a binary reply');
  const kind = data[4];
  if (kind === REPLY_REFUSAL) {
    const status = data.readUInt16BE(5);
    let o;
    let reason;
    let field;
    [reason, o] = readString(data, 7);
    [field, o] = readString(data, o);
    const length = data.readUInt16BE(o);
    const message = data.subarray(o + 2, o + 2 + length).toString('utf8');
    return { index: 1, total: 1, items: [], refusal: { status, reason, field: field || null, message } };
  }
  if (kind !== REPLY_TRAFFIC) throw new Error(`unknown binary reply type ${kind}`);
  const index = data[5];
  const total = data[6];
  const count = data[7];
  if (count === undefined) throw new RangeError('truncated reply');
  let o = 8;
  const items = [];
  for (let i = 0; i < count; i++) {
    let id;
    [id, o] = readString(data, o);
    const item = {
      id,
      latitude: data.readInt32BE(o) / 1e7,
      longitude: data.readInt32BE(o + 4) / 1e7,
      altitude: data.readInt16BE(o + 8),
      lastUpdate: data.readUInt32BE(o + 10),
      groundSpeed: data.readUInt16BE(o + 14) / 10,
      course: data.readUInt16BE(o + 16) / 10,
      aircraftType: typeName(data.readUInt8(o + 18)),
      status: data.readUInt8(o + 19) === 0 ? GROUNDED : 'AIRBORNE',
      verticalRate: null, callSign: null, transponderType: null, distance: null, advisory: null,
    };
    const flags = data.readUInt8(o + 20);
    o += 21;
    if (flags & FLAG_VERTICAL_RATE) { item.verticalRate = data.readInt16BE(o) / 10; o += 2; }
    if (flags & REPLY_FLAG_DISTANCE) { item.distance = data.readUInt32BE(o); o += 4; }
    if (flags & FLAG_CALL_SIGN) [item.callSign, o] = readString(data, o);
    if (flags & REPLY_FLAG_TRANSPONDER) [item.transponderType, o] = readString(data, o);
    if (flags & REPLY_FLAG_ADVISORY_RADIUS) {
      // An advisory's radius in metres (specification 4.9, 5.2); a reader that skipped it would misread every
      // item after the advisory.
      if (o + 2 > data.length) throw new RangeError('truncated reply');
      item.advisory = radiusOnly(data.readUInt16BE(o));
      o += 2;
    }
    items.push(item);
  }
  return { index, total, items, refusal: null };
}

/** Decodes a reply datagram in either layout. Throws when the datagram is not a reply. */
export function decodeReply(data) {
  const prefix = data.subarray(0, 4);
  if (prefix.equals(BINARY_PREFIX)) return decodeBinaryReply(data);
  if (prefix.equals(TEXT_PREFIX)) return decodeTextReply(data);
  throw new Error('not a SafeSky Network API reply');
}

// ---------------------------------------------------------------- reply encoding, for tests and stand ins

/** Mirrors BinaryUdpCodec.encodeReply (the server): integer speeds, course and vertical rate. */
export function encodeBinaryReply(index, total, items) {
  const w = new Writer();
  w.bytes(BINARY_PREFIX);
  w.byte(REPLY_TRAFFIC);
  w.byte(index);
  w.byte(total);
  w.byte(items.length);
  for (const t of items) {
    const ident = Buffer.from(t.id, 'ascii').subarray(0, 20);
    const callSign = given(t.callSign) ? Buffer.from(t.callSign, 'ascii').subarray(0, 16) : null;
    const transponder = given(t.transponderType) ? Buffer.from(t.transponderType, 'ascii').subarray(0, 12) : null;
    const radius = isAdvisory(t) && given(t.advisory?.radius) ? t.advisory.radius : null;
    const flags = (callSign !== null ? FLAG_CALL_SIGN : 0)
      | (given(t.verticalRate) ? FLAG_VERTICAL_RATE : 0)
      | (given(t.distance) ? REPLY_FLAG_DISTANCE : 0)
      | (transponder !== null ? REPLY_FLAG_TRANSPONDER : 0)
      | (radius !== null ? REPLY_FLAG_ADVISORY_RADIUS : 0);
    w.string(ident);
    w.int('latitude', round(t.latitude * 1e7), 4, true);
    w.int('longitude', round(t.longitude * 1e7), 4, true);
    w.int('altitude', Math.trunc(t.altitude ?? 0), 2, true);
    w.int('lastUpdate', t.lastUpdate % 2 ** 32, 4, false);
    w.int('groundSpeed', Math.trunc(t.groundSpeed ?? 0) * 10, 2, false);
    w.int('course', Math.trunc(t.course ?? 0) * 10, 2, false);
    w.byte(typeCode(t.aircraftType));
    w.byte(t.status === GROUNDED ? 0 : 1);
    w.byte(flags);
    if (given(t.verticalRate)) w.int('verticalRate', Math.trunc(t.verticalRate) * 10, 2, true);
    if (given(t.distance)) w.int('distance', t.distance, 4, false);
    if (callSign !== null) w.string(callSign);
    if (transponder !== null) w.string(transponder);
    if (radius !== null) w.int('radius', Math.min(Math.trunc(radius), 0xffff), 2, false);
  }
  return w.done();
}

/** Mirrors TextUdpCodec.encodeReply (the server): thirteen elements, fourteen for an advisory's radius. */
export function textReplyRows(items) {
  return items.map((t) => {
    const row = [t.id, t.latitude, t.longitude, t.altitude ?? null, t.lastUpdate ?? null, t.groundSpeed ?? null,
      t.course ?? null, typeCode(t.aircraftType), t.status === GROUNDED ? 'G' : 'A', t.verticalRate ?? null,
      t.callSign ?? null, t.transponderType ?? null, t.distance ?? null];
    if (isAdvisory(t) && given(t.advisory?.radius)) row.push(t.advisory.radius);
    return row;
  });
}

/** A binary refusal datagram, as the server writes it. */
export function encodeBinaryRefusal(refusal) {
  const message = Buffer.from(refusal.message, 'utf8').subarray(0, 300);
  const w = new Writer();
  w.bytes(BINARY_PREFIX);
  w.byte(REPLY_REFUSAL);
  w.int('status', refusal.status, 2, false);
  w.string(Buffer.from(refusal.reason, 'ascii'));
  w.string(Buffer.from(refusal.field ?? '', 'ascii'));
  w.int('message', message.length, 2, false);
  w.bytes(message);
  return w.done();
}
