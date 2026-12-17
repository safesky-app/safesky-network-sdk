// The shared test vectors (API specification 4.7): every library and the server pass the same file.

import 'dart:convert';
import 'dart:io';

import 'package:safesky_network/safesky_network.dart';
import 'package:safesky_network/src/codec.dart' as codec;
import 'package:safesky_network/src/crypto.dart';
import 'package:safesky_network/src/signing.dart' as signing;
import 'package:test/test.dart';

/// Read from the shared folder next to this library, never copied.
final Map<String, Object?> v =
    jsonDecode(File('../test-vectors/network-api-vectors.json').readAsStringSync()) as Map<String, Object?>;

Position positionOf(Map<String, Object?> d) => Position(
      id: d['id'] as String,
      latitude: (d['latitude'] as num).toDouble(),
      longitude: (d['longitude'] as num).toDouble(),
      altitude: (d['altitude'] as num).toDouble(),
      groundSpeed: (d['ground_speed'] as num).toDouble(),
      course: (d['course'] as num).toDouble(),
      aircraftType: d['aircraft_type'] as String,
      status: d['status'] as String? ?? airborne,
      lastUpdate: (d['last_update'] as num?)?.toInt(),
      verticalRate: (d['vertical_rate'] as num?)?.toDouble(),
      callSign: d['call_sign'] as String?,
      rfIds: (d['rf_ids'] as List<Object?>?)?.cast<String>(),
      accuracy: (d['accuracy'] as num?)?.toDouble(),
      altitudeAccuracy: (d['altitude_accuracy'] as num?)?.toDouble(),
    );

/// Every field of the expected item, and nothing more in the decoded one.
void expectItem(Map<String, Object?> expected, TrafficItem got) {
  final actual = got.toJson();
  expect(actual.keys.toSet(), expected.keys.toSet());
  for (final name in expected.keys) {
    expect(actual[name], expected[name], reason: name);
  }
}

void main() {
  final key = v['key'] as String;

  group('signing vectors', () {
    test('kid and keys', () {
      expect(signing.deriveKid(key), v['kid']);
      expect(hex(signing.deriveKey(key, signing.infoHttp)), v['http_key_hex']);
      expect(hex(signing.deriveKey(key, signing.infoUdp)), v['udp_key_hex']);
    });

    test('canonical request and HTTPS signature', () {
      final canonical = signing.canonicalRequest(v['method'] as String, v['path'] as String, v['query'] as String,
          v['host'] as String, v['date'] as String, v['nonce'] as String, utf8.encode(v['body'] as String));
      expect(canonical, v['canonical_request']);
      expect(signing.signHttp(signing.deriveKey(key, signing.infoHttp), canonical), v['http_signature']);
    });

    test('UDP signature', () {
      final signature = signing.signUdp(signing.deriveKey(key, signing.infoUdp), utf8.encode(v['body'] as String));
      expect(signing.b64url(signature), v['udp_signature']);
    });

    test('query is sorted as raw strings', () {
      expect(signing.canonicalQuery('lat=50&b=1&a=2'), 'a=2&b=1&lat=50');
      expect(signing.canonicalQuery(''), '');
      expect(signing.canonicalQuery(null), '');
    });

    test('SHA-256 and HMAC-SHA256 known answers', () {
      // FIPS 180-4 and RFC 4231 test case 2, around the 55, 56 and 64 byte padding edges as well.
      expect(hex(sha256(utf8.encode('abc'))), 'ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad');
      expect(hex(sha256([])), 'e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855');
      expect(hex(sha256(utf8.encode('abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq'))),
          '248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1');
      expect(
          hex(sha256(List.filled(1000000, 0x61))), 'cdc76e5c9914fb9281a1c7e284d73e67f1809a48a497200e046d39ccc7112cd0');
      expect(hex(hmacSha256(utf8.encode('Jefe'), utf8.encode('what do ya want for nothing?'))),
          '5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843');
      // RFC 4231 test case 6: a key longer than the block size.
      expect(
          hex(hmacSha256(
              List.filled(131, 0xaa), utf8.encode('Test Using Larger Than Block-Size Key - Hash Key First'))),
          '60e431591ee0b67f0d8a26aacbf5b77f8e0bc6213728c5140546040f0ee37f54');
    });

    test('HKDF-SHA256 known answer (RFC 5869 test case 1)', () {
      final okm =
          hkdfSha256(List.filled(22, 0x0b), fromHex('000102030405060708090a0b0c'), fromHex('f0f1f2f3f4f5f6f7f8f9'), 42);
      expect(hex(okm), '3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865');
    });
  });

  group('datagram vectors', () {
    for (final d in (v['udp_datagrams'] as List<Object?>).cast<Map<String, Object?>>()) {
      test('text and binary datagrams: ${d['name']}', () {
        final p = positionOf(d['position'] as Map<String, Object?>);
        final udpKey = signing.deriveKey(key, signing.infoUdp);
        final text = codec.textPayload(p);
        final binary = codec.binaryPayload(p);
        expect(ascii.decode(text), d['text_payload']);
        expect(signing.b64url(signing.signUdp(udpKey, text)), d['text_signature']);
        expect(ascii.decode(codec.textDatagram(key, p)), d['text_datagram']);
        expect(hex(binary), d['binary_payload_hex']);
        expect(hex(signing.signUdp(udpKey, binary)), d['binary_signature_hex']);
        expect(hex(codec.binaryDatagram(key, p)), d['binary_datagram_hex']);
      });
    }

    test('binary reply decodes', () {
      final r = v['binary_reply'] as Map<String, Object?>;
      final reply = codec.decodeReply(fromHex(r['hex'] as String));
      expect([reply.index, reply.total], [r['index'], r['total']]);
      final items = (r['items'] as List<Object?>).cast<Map<String, Object?>>();
      expect(reply.items.length, items.length);
      for (var i = 0; i < items.length; i++) {
        expectItem(items[i], reply.items[i]);
      }
    });

    test('binary reply encodes as the server does', () {
      final r = v['binary_reply'] as Map<String, Object?>;
      final items = [
        for (final d in (r['items'] as List<Object?>).cast<Map<String, Object?>>()) TrafficItem.fromJson(d)
      ];
      expect(hex(codec.encodeBinaryReply(r['index'] as int, r['total'] as int, items)), r['hex']);
    });

    test('binary refusal decodes and encodes', () {
      final r = v['binary_refusal'] as Map<String, Object?>;
      final refusal = codec.decodeReply(fromHex(r['hex'] as String)).refusal!;
      expect([refusal.status, refusal.reason, refusal.field, refusal.message],
          [r['status'], r['reason'], r['field'], r['message']]);
      expect(hex(codec.encodeBinaryRefusal(refusal)), r['hex']);
    });

    test('advisory radius decodes in both layouts', () {
      // An advisory between two aircraft carries its radius (flag 0x10 in SSN2, a fourteenth element in SSN1):
      // the advisory gets it, and the aircraft after it is read whole.
      for (final name in ['binary_advisory_reply', 'text_advisory_reply']) {
        final r = v[name] as Map<String, Object?>;
        final raw = r.containsKey('hex') ? fromHex(r['hex'] as String) : utf8.encode(r['datagram'] as String);
        final reply = codec.decodeReply(raw);
        expect(reply.refusal, isNull, reason: name);
        if (r.containsKey('index')) expect([reply.index, reply.total], [r['index'], r['total']], reason: name);
        final items = (r['items'] as List<Object?>).cast<Map<String, Object?>>();
        expect(reply.items.length, 3, reason: name);
        expect(items.length, 3, reason: name);
        for (var i = 0; i < items.length; i++) {
          expectItem(items[i], reply.items[i]);
        }
        expect(reply.items[1].isAdvisory, isTrue, reason: name);
        expect(reply.items[1].advisory, const Advisory(radius: 450), reason: name);
        expect(reply.items[0].advisory, isNull, reason: name);
        expect(reply.items[2].advisory, isNull, reason: name);
        expect(reply.items[2].callSign, 'OO-XYZ', reason: name);
      }
    });

    test('binary advisory reply encodes as the server does', () {
      final r = v['binary_advisory_reply'] as Map<String, Object?>;
      final items = [
        for (final d in (r['items'] as List<Object?>).cast<Map<String, Object?>>()) TrafficItem.fromJson(d)
      ];
      expect(hex(codec.encodeBinaryReply(r['index'] as int, r['total'] as int, items)), r['hex']);
    });

    test('text reply and refusal decode', () {
      final t = v['text_reply'] as Map<String, Object?>;
      final reply = codec.decodeReply(utf8.encode(t['datagram'] as String));
      expect([reply.index, reply.total], [1, 2]);
      final items = (t['items'] as List<Object?>).cast<Map<String, Object?>>();
      expect(reply.items.length, items.length);
      for (var i = 0; i < items.length; i++) {
        expectItem(items[i], reply.items[i]);
      }
      final refusal =
          codec.decodeReply(utf8.encode((v['text_refusal'] as Map<String, Object?>)['datagram'] as String)).refusal!;
      expect([refusal.status, refusal.reason, refusal.field], [400, 'units', 'altitude']);
    });
  });

  group('type codes', () {
    test('codes are frozen', () {
      expect(typeCodes.length, 19);
      expect(codec.typeCode('MOTORPLANE'), 7);
      expect(codec.typeCode('THREE_AXES_LIGHT_PLANE'), 14);
      expect(codec.typeCode('SLACKLINE'), 18);
      expect(codec.typeName(200), 'UNKNOWN');
      expect(sendableTypes.length, 16);
    });

    test('rounding is half up, as Java Math.round', () {
      expect(codec.roundHalfUp(2.5), 3);
      expect(codec.roundHalfUp(-2.5), -2);
      expect(codec.roundHalfUp(-12.4), -12);
    });
  });
}
