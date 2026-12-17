// The shared test vectors (API specification 4.7): every library and the server pass the same file.

import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { describe, it } from 'node:test';

import {
  binaryDatagram, binaryPayload, decodeReply, encodeBinaryReply, round, textDatagram, textPayload, textReplyRows,
  typeCode, typeName,
} from '../src/codec.js';
import {
  b64url, canonicalQuery, canonicalRequest, deriveKey, deriveKid, INFO_HTTP, INFO_UDP, signHttp, signUdp,
} from '../src/signing.js';

const v = JSON.parse(readFileSync(new URL('../../test-vectors/network-api-vectors.json', import.meta.url), 'utf8'));

const CAMEL = {
  ground_speed: 'groundSpeed', aircraft_type: 'aircraftType', last_update: 'lastUpdate',
  vertical_rate: 'verticalRate', call_sign: 'callSign', rf_ids: 'rfIds', altitude_accuracy: 'altitudeAccuracy',
  transponder_type: 'transponderType',
};

/** A vector object (the API's snake_case names) with this library's camelCase names. */
function camel(d) {
  return Object.fromEntries(Object.entries(d).map(([k, value]) => [CAMEL[k] ?? k, value]));
}

const ITEM_FIELDS = ['id', 'latitude', 'longitude', 'altitude', 'lastUpdate', 'groundSpeed', 'course',
  'aircraftType', 'status', 'verticalRate', 'callSign', 'transponderType', 'distance', 'advisory'];

/** A traffic item as the library decodes it: every field present, absent ones null. Over UDP an advisory carries
 * its radius only. */
function item(d) {
  const c = camel(d);
  const decoded = Object.fromEntries(ITEM_FIELDS.map((k) => [k, c[k] ?? null]));
  if (decoded.advisory !== null) decoded.advisory = { radius: null, remarks: null, area: null, ...decoded.advisory };
  return decoded;
}

describe('signing vectors', () => {
  it('derives the kid and both signing keys', () => {
    assert.equal(deriveKid(v.key), v.kid);
    assert.equal(deriveKey(v.key, INFO_HTTP).toString('hex'), v.http_key_hex);
    assert.equal(deriveKey(v.key, INFO_UDP).toString('hex'), v.udp_key_hex);
  });

  it('builds the canonical request and the HTTPS signature', () => {
    const canonical = canonicalRequest(v.method, v.path, v.query, v.host, v.date, v.nonce,
      Buffer.from(v.body, 'utf8'));
    assert.equal(canonical, v.canonical_request);
    assert.equal(signHttp(deriveKey(v.key, INFO_HTTP), canonical), v.http_signature);
  });

  it('signs a UDP payload', () => {
    assert.equal(b64url(signUdp(deriveKey(v.key, INFO_UDP), Buffer.from(v.body, 'utf8'))), v.udp_signature);
  });

  it('sorts the query as raw strings', () => {
    assert.equal(canonicalQuery('lat=50&b=1&a=2'), 'a=2&b=1&lat=50');
    assert.equal(canonicalQuery(''), '');
  });
});

describe('datagram vectors', () => {
  for (const d of v.udp_datagrams) {
    it(`writes the ${d.name} position in both layouts`, () => {
      const p = camel(d.position);
      assert.equal(textPayload(p).toString('ascii'), d.text_payload);
      assert.equal(textDatagram(v.key, p).toString('ascii'), d.text_datagram);
      assert.equal(b64url(signUdp(deriveKey(v.key, INFO_UDP), textPayload(p))), d.text_signature);
      assert.equal(binaryPayload(p).toString('hex'), d.binary_payload_hex);
      assert.equal(signUdp(deriveKey(v.key, INFO_UDP), binaryPayload(p)).toString('hex'), d.binary_signature_hex);
      assert.equal(binaryDatagram(v.key, p).toString('hex'), d.binary_datagram_hex);
    });
  }

  it('decodes the binary reply', () => {
    const r = v.binary_reply;
    const reply = decodeReply(Buffer.from(r.hex, 'hex'));
    assert.deepEqual([reply.index, reply.total], [r.index, r.total]);
    assert.equal(reply.items.length, r.items.length);
    r.items.forEach((expected, i) => assert.deepEqual(reply.items[i], item(expected)));
  });

  it('decodes the binary refusal', () => {
    const r = v.binary_refusal;
    const { refusal } = decodeReply(Buffer.from(r.hex, 'hex'));
    assert.deepEqual(refusal, { status: r.status, reason: r.reason, field: r.field, message: r.message });
  });

  it('decodes the text reply and the text refusal', () => {
    const reply = decodeReply(Buffer.from(v.text_reply.datagram, 'utf8'));
    assert.deepEqual([reply.index, reply.total], [1, 2]);
    assert.equal(reply.items.length, v.text_reply.items.length);
    v.text_reply.items.forEach((expected, i) => assert.deepEqual(reply.items[i], item(expected)));
    const { refusal } = decodeReply(Buffer.from(v.text_refusal.datagram, 'utf8'));
    assert.equal(refusal.reason, 'units');
    assert.equal(refusal.field, 'altitude');
    assert.equal(refusal.status, 400); // the text layout carries no status code
  });

  it('decodes an advisory radius in both layouts', () => {
    // An advisory between two aircraft carries its radius (flag 0x10 in SSN2, a fourteenth element in SSN1): the
    // advisory gets it, and the aircraft after it is read whole.
    for (const name of ['binary_advisory_reply', 'text_advisory_reply']) {
      const r = v[name];
      const raw = r.hex !== undefined ? Buffer.from(r.hex, 'hex') : Buffer.from(r.datagram, 'utf8');
      const reply = decodeReply(raw);
      assert.equal(reply.refusal, null, name);
      assert.equal(reply.items.length, r.items.length, name);
      r.items.forEach((expected, i) => assert.deepEqual(reply.items[i], item(expected), `${name} item ${i}`));
      assert.deepEqual(reply.items[1].advisory, { radius: 450, remarks: null, area: null }, name);
      assert.equal(reply.items[0].advisory, null, name);
      assert.equal(reply.items[2].advisory, null, name);
      assert.equal(reply.items[2].callSign, 'OO-XYZ', name);
      assert.equal(reply.items[2].transponderType, 'ADSB', name);
    }
  });

  it('writes an advisory radius in both layouts, as the server does', () => {
    const b = v.binary_advisory_reply;
    const items = b.items.map(item);
    assert.equal(encodeBinaryReply(b.index, b.total, items).toString('hex'), b.hex);
    const t = v.text_advisory_reply;
    const body = t.datagram.slice(t.datagram.indexOf('\n') + 1);
    assert.equal(JSON.stringify(textReplyRows(t.items.map(item))), body);
    // Only an advisory carries the radius: an aircraft with an advisory object keeps thirteen elements.
    const aircraft = { ...items[0], advisory: { radius: 10, remarks: null, area: null } };
    assert.equal(textReplyRows([aircraft])[0].length, 13);
    assert.deepEqual(encodeBinaryReply(1, 1, [aircraft]), encodeBinaryReply(1, 1, [items[0]]));
    // The radius is capped at 65535 metres.
    const wide = { ...items[1], advisory: { radius: 70000, remarks: null, area: null } };
    assert.equal(decodeReply(encodeBinaryReply(1, 1, [wide])).items[0].advisory.radius, 65535);
  });
});

describe('type codes and rounding', () => {
  it('keeps the codes frozen', () => {
    assert.equal(typeCode('MOTORPLANE'), 7);
    assert.equal(typeCode('THREE_AXES_LIGHT_PLANE'), 14);
    assert.equal(typeCode('SLACKLINE'), 18);
    assert.equal(typeName(200), 'UNKNOWN');
  });

  it('rounds half up, as Java does', () => {
    assert.deepEqual([2.5, -2.5, 0.5, -0.5, -12.4, 1.4999].map(round), [3, -2, 1, 0, -12, 1]);
  });

  it('writes the text layout in ASCII, as Python json does', () => {
    const p = { id: 'a', latitude: 1, longitude: 2, altitude: 3, lastUpdate: 4, groundSpeed: 5, course: 6,
      aircraftType: 'GLIDER', status: 'AIRBORNE', verticalRate: null, callSign: 'é\u007f' };
    assert.equal(textPayload(p).toString('ascii'), '["a",1,2,3,4,5,6,1,"A",null,"\\u00e9\\u007f"]');
  });
});
