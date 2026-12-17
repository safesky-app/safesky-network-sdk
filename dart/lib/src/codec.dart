/// The two UDP layouts (API specification 5.2).
///
/// Text, `SSN1`: one ASCII header line `SSN1 <kid> <signature>`, then the position as a positional JSON array.
/// Binary, `SSN2`: `"SSN2" | kid (16 bytes) | signature (16 bytes) | payload`, big endian, one byte lengths.
/// The reference implementation is `BinaryUdpCodec` and `TextUdpCodec` in the `safesky-network-api` module;
/// the shared test vectors (`sdk/test-vectors`) keep the two in agreement.
library;

import 'dart:convert';
import 'dart:typed_data';

import 'models.dart';
import 'signing.dart' as signing;

final Uint8List textPrefix = Uint8List.fromList(ascii.encode('SSN1'));
final Uint8List binaryPrefix = Uint8List.fromList(ascii.encode('SSN2'));
const int replyTraffic = 0x01;
const int replyRefusal = 0x02;

const int flagCallSign = 0x01;
const int flagVerticalRate = 0x02;
const int flagAccuracy = 0x04;
const int flagAltitudeAccuracy = 0x08;
const int replyFlagDistance = 0x04;
const int replyFlagTransponder = 0x08;
const int replyFlagAdvisoryRadius = 0x10;
const int rfIdsShift = 4;

/// Rounds half up, as Java's Math.round does: floor(x + 0.5).
int roundHalfUp(double x) => (x + 0.5).floor();

/// The frozen code of an aircraft type.
int typeCode(String aircraftType) {
  final code = typeCodes.indexOf(aircraftType);
  if (code < 0) throw ArgumentError('aircraft_type: unknown type $aircraftType');
  return code;
}

/// The aircraft type of a code, `UNKNOWN` for a code this version does not know.
String typeName(int code) => code >= 0 && code < typeCodes.length ? typeCodes[code] : 'UNKNOWN';

/// JSON as Python's `json.dumps(..., separators=(",", ":"), ensure_ascii=True)` writes it: compact, and every
/// character above 0x7F escaped as `\uXXXX`.
String asciiJson(Object? value) {
  final text = jsonEncode(value);
  final out = StringBuffer();
  for (final c in text.codeUnits) {
    if (c > 0x7f) {
      out.write('\\u${c.toRadixString(16).padLeft(4, '0')}');
    } else {
      out.writeCharCode(c);
    }
  }
  return out.toString();
}

// ---------------------------------------------------------------- positions

/// The text payload: the position as a positional JSON array.
Uint8List textPayload(Position p) {
  final row = <Object?>[
    p.id,
    jsonNumber(p.latitude),
    jsonNumber(p.longitude),
    jsonNumber(p.altitude),
    p.lastUpdate,
    jsonNumber(p.groundSpeed),
    jsonNumber(p.course),
    typeCode(p.aircraftType),
    p.status == grounded ? 'G' : 'A',
    jsonNumber(p.verticalRate),
    p.callSign,
    p.rfIds,
  ];
  // Trailing optional elements may be left out (elements 9 to 11).
  while (row.length > 9 && row.last == null) {
    row.removeLast();
  }
  return Uint8List.fromList(ascii.encode(asciiJson(row)));
}

class _Writer {
  final BytesBuilder _out = BytesBuilder();
  final ByteData _scratch = ByteData(8);

  void byte(int v) => _out.addByte(v);

  void bytes(List<int> v) => _out.add(v);

  void _checked(String field, int v, int min, int max) {
    if (v < min || v > max) {
      throw ArgumentError('$field: $v does not fit the binary layout ($min to $max)');
    }
  }

  void int32(String field, int v) {
    _checked(field, v, -0x80000000, 0x7fffffff);
    _scratch.setInt32(0, v);
    _out.add(_scratch.buffer.asUint8List(0, 4));
  }

  void uint32(int v) {
    _scratch.setUint32(0, v & 0xffffffff);
    _out.add(_scratch.buffer.asUint8List(0, 4));
  }

  void int16(String field, int v) {
    _checked(field, v, -0x8000, 0x7fff);
    _scratch.setInt16(0, v);
    _out.add(_scratch.buffer.asUint8List(0, 2));
  }

  void uint16(String field, int v) {
    _checked(field, v, 0, 0xffff);
    _scratch.setUint16(0, v);
    _out.add(_scratch.buffer.asUint8List(0, 2));
  }

  void string(String field, List<int> raw) {
    _checked('$field length', raw.length, 0, 255);
    _out.addByte(raw.length);
    _out.add(raw);
  }

  Uint8List done() => _out.takeBytes();
}

List<int> _ascii(String field, String value) {
  if (value.codeUnits.any((c) => c > 0x7f)) throw ArgumentError('$field: ASCII characters only');
  return ascii.encode(value);
}

/// The binary payload.
Uint8List binaryPayload(Position p) {
  final ident = _ascii('id', p.id);
  final callSign = p.callSign != null ? _ascii('call_sign', p.callSign!) : null;
  final rfIds = (p.rfIds ?? const <String>[]).take(3).toList();
  final flags = (callSign != null ? flagCallSign : 0) |
      (p.verticalRate != null ? flagVerticalRate : 0) |
      (p.accuracy != null ? flagAccuracy : 0) |
      (p.altitudeAccuracy != null ? flagAltitudeAccuracy : 0) |
      (rfIds.length << rfIdsShift);
  final w = _Writer()
    ..byte(flags)
    ..string('id', ident)
    ..int32('latitude', roundHalfUp(p.latitude * 1e7))
    ..int32('longitude', roundHalfUp(p.longitude * 1e7))
    ..int16('altitude', roundHalfUp(p.altitude))
    ..uint32(p.lastUpdate ?? 0)
    ..uint16('ground_speed', roundHalfUp(p.groundSpeed * 10))
    ..uint16('course', roundHalfUp(p.course * 10))
    ..byte(typeCode(p.aircraftType))
    ..byte(p.status == grounded ? 0 : 1);
  if (p.verticalRate != null) w.int16('vertical_rate', roundHalfUp(p.verticalRate! * 10));
  if (p.accuracy != null) w.uint16('accuracy', roundHalfUp(p.accuracy!));
  if (p.altitudeAccuracy != null) w.uint16('altitude_accuracy', roundHalfUp(p.altitudeAccuracy!));
  if (callSign != null) w.string('call_sign', callSign);
  for (final rf in rfIds) {
    w.string('rf_ids', _ascii('rf_ids', rf));
  }
  return w.done();
}

/// The text datagram: `SSN1 <kid> <signature>\n<payload>`.
Uint8List textDatagram(String apiKey, Position p) {
  final payload = textPayload(p);
  final signature = signing.signUdp(signing.deriveKey(apiKey, signing.infoUdp), payload);
  final header = ascii.encode('SSN1 ${signing.deriveKid(apiKey)} ${signing.b64url(signature)}\n');
  return Uint8List.fromList([...header, ...payload]);
}

/// The binary datagram: `SSN2 | kid | signature | payload`.
Uint8List binaryDatagram(String apiKey, Position p) {
  final payload = binaryPayload(p);
  final signature = signing.signUdp(signing.deriveKey(apiKey, signing.infoUdp), payload);
  return Uint8List.fromList([...binaryPrefix, ...signing.kidBytes(apiKey), ...signature, ...payload]);
}

// ---------------------------------------------------------------- replies

/// One reply datagram: part [index] of [total] with its aircraft, or a [refusal].
class Reply {
  final int index;
  final int total;
  final List<TrafficItem> items;
  final Refusal? refusal;

  const Reply({this.index = 1, this.total = 1, this.items = const [], this.refusal});
}

bool _startsWith(List<int> data, List<int> prefix) {
  if (data.length < prefix.length) return false;
  for (var i = 0; i < prefix.length; i++) {
    if (data[i] != prefix[i]) return false;
  }
  return true;
}

/// Decodes a text reply: `SSN1 OK i/n` then a JSON array of rows, or `SSN1 ERR` then a JSON refusal.
Reply decodeTextReply(List<int> data) {
  final newline = data.indexOf(0x0a);
  final head = ascii.decode(newline < 0 ? data : data.sublist(0, newline), allowInvalid: true);
  final body = newline < 0 ? '' : utf8.decode(data.sublist(newline + 1), allowMalformed: true);
  final parts = head.trim().split(RegExp(r'\s+'));
  if (parts.length >= 2 && parts[1] == 'ERR') {
    final d = jsonDecode(body) as Map<String, Object?>;
    // The text layout carries no status code: a refusal is a 400.
    return Reply(
        refusal: Refusal(
      status: (d['status'] as num?)?.toInt() ?? 400,
      reason: d['reason'] as String? ?? '',
      field: d['field'] as String?,
      message: d['message'] as String? ?? '',
    ));
  }
  if (parts.length < 3 || parts[1] != 'OK') throw const FormatException('not a text reply');
  final counts = parts[2].split('/');
  if (counts.length != 2) throw const FormatException('not a text reply');
  final rows = body.trim().isEmpty ? const <Object?>[] : jsonDecode(body) as List<Object?>;
  return Reply(
    index: int.parse(counts[0]),
    total: int.parse(counts[1]),
    items: [for (final r in rows) TrafficItem.fromRow(r as List<Object?>, typeName)],
  );
}

class _Reader {
  final Uint8List data;
  final ByteData view;
  int o;

  _Reader(this.data, this.o) : view = ByteData.sublistView(data);

  int u8() => data[o++];

  int u16() {
    final v = view.getUint16(o);
    o += 2;
    return v;
  }

  int i16() {
    final v = view.getInt16(o);
    o += 2;
    return v;
  }

  int u32() {
    final v = view.getUint32(o);
    o += 4;
    return v;
  }

  int i32() {
    final v = view.getInt32(o);
    o += 4;
    return v;
  }

  Uint8List take(int n) {
    if (o + n > data.length) throw RangeError('truncated datagram');
    final v = Uint8List.sublistView(data, o, o + n);
    o += n;
    return v;
  }

  String string() => ascii.decode(take(u8()));
}

/// Decodes a binary reply: traffic (type 0x01) or a refusal (type 0x02).
Reply decodeBinaryReply(List<int> bytes) {
  final data = bytes is Uint8List ? bytes : Uint8List.fromList(bytes);
  if (!_startsWith(data, binaryPrefix)) throw const FormatException('not a binary reply');
  final r = _Reader(data, 4);
  final kind = r.u8();
  if (kind == replyRefusal) {
    final status = r.u16();
    final reason = r.string();
    final field = r.string();
    final length = r.u16();
    final message = utf8.decode(r.take(length), allowMalformed: true);
    return Reply(
        refusal: Refusal(status: status, reason: reason, field: field.isEmpty ? null : field, message: message));
  }
  if (kind != replyTraffic) throw FormatException('unknown binary reply type $kind');
  final index = r.u8(), total = r.u8(), count = r.u8();
  final items = <TrafficItem>[];
  for (var i = 0; i < count; i++) {
    final ident = r.string();
    final lat = r.i32(), lng = r.i32(), alt = r.i16(), ts = r.u32(), gs = r.u16(), course = r.u16();
    final code = r.u8(), status = r.u8(), flags = r.u8();
    final verticalRate = flags & flagVerticalRate != 0 ? r.i16() / 10 : null;
    final distance = flags & replyFlagDistance != 0 ? r.u32() : null;
    final callSign = flags & flagCallSign != 0 ? r.string() : null;
    final transponder = flags & replyFlagTransponder != 0 ? r.string() : null;
    // An advisory's radius in metres (specification 4.9, 5.2): a reader that skipped it would misread every item
    // after the advisory.
    final radius = flags & replyFlagAdvisoryRadius != 0 ? r.u16() : null;
    items.add(TrafficItem(
      id: ident,
      latitude: lat / 1e7,
      longitude: lng / 1e7,
      altitude: alt,
      lastUpdate: ts,
      groundSpeed: gs / 10,
      course: course / 10,
      aircraftType: typeName(code),
      status: status == 0 ? grounded : airborne,
      verticalRate: verticalRate,
      callSign: callSign,
      transponderType: transponder,
      distance: distance,
      advisory: radius != null ? Advisory(radius: radius) : null,
    ));
  }
  return Reply(index: index, total: total, items: items);
}

/// Decodes a reply in either layout. Throws a [FormatException] or a [RangeError] for anything else.
Reply decodeReply(List<int> data) {
  if (_startsWith(data, binaryPrefix)) return decodeBinaryReply(data);
  if (_startsWith(data, textPrefix)) return decodeTextReply(data);
  throw const FormatException('not a SafeSky Network API reply');
}

// ---------------------------------------------------------------- reply encoding, for tests and vectors

List<int> _truncatedAscii(String value, int max) {
  final raw = ascii.encode(value);
  return raw.length > max ? raw.sublist(0, max) : raw;
}

/// Mirrors `BinaryUdpCodec.encodeReply` (the server): integer speeds, course and vertical rate, and the radius of
/// an advisory that has one (flag 0x10, capped at 65535 metres).
Uint8List encodeBinaryReply(int index, int total, List<TrafficItem> items) {
  final w = _Writer()
    ..bytes(binaryPrefix)
    ..byte(replyTraffic)
    ..byte(index)
    ..byte(total)
    ..byte(items.length);
  for (final t in items) {
    final ident = _truncatedAscii(t.id, 20);
    final callSign = t.callSign != null ? _truncatedAscii(t.callSign!, 16) : null;
    final transponder = t.transponderType != null ? _truncatedAscii(t.transponderType!, 12) : null;
    final radius = t.isAdvisory ? t.advisory?.radius : null;
    final flags = (callSign != null ? flagCallSign : 0) |
        (t.verticalRate != null ? flagVerticalRate : 0) |
        (t.distance != null ? replyFlagDistance : 0) |
        (transponder != null ? replyFlagTransponder : 0) |
        (radius != null ? replyFlagAdvisoryRadius : 0);
    w
      ..string('id', ident)
      ..int32('latitude', roundHalfUp(t.latitude * 1e7))
      ..int32('longitude', roundHalfUp(t.longitude * 1e7))
      ..int16('altitude', t.altitude ?? 0)
      ..uint32(t.lastUpdate ?? 0)
      ..uint16('ground_speed', (t.groundSpeed ?? 0).toInt() * 10)
      ..uint16('course', (t.course ?? 0).toInt() * 10)
      ..byte(typeCode(t.aircraftType))
      ..byte(t.status == grounded ? 0 : 1)
      ..byte(flags);
    if (t.verticalRate != null) w.int16('vertical_rate', t.verticalRate!.toInt() * 10);
    if (t.distance != null) w.uint32(t.distance!);
    if (callSign != null) w.string('call_sign', callSign);
    if (transponder != null) w.string('transponder_type', transponder);
    if (radius != null) w.uint16('radius', radius.clamp(0, 0xFFFF));
  }
  return w.done();
}

/// Mirrors `BinaryUdpCodec.encodeRefusal` (the server).
Uint8List encodeBinaryRefusal(Refusal r) {
  var message = utf8.encode(r.message);
  if (message.length > 300) message = message.sublist(0, 300);
  final w = _Writer()
    ..bytes(binaryPrefix)
    ..byte(replyRefusal)
    ..uint16('status', r.status)
    ..string('reason', ascii.encode(r.reason))
    ..string('field', ascii.encode(r.field ?? ''))
    ..uint16('message length', message.length)
    ..bytes(message);
  return w.done();
}
