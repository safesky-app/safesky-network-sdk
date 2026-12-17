/// The messages of the SafeSky Network API (API specification 4.2, 4.4 and 4.6).
library;

import 'link.dart' show LinkStatus;

/// The aircraft is in the air.
const String airborne = 'AIRBORNE';

/// The aircraft is on the ground.
const String grounded = 'GROUNDED';

/// The transponder type of an advisory item (specification 4.9).
const String advisoryType = 'ADVISORY';

/// Aircraft types a client may send (specification 4.4): every type but `MILITARY`, `STATIC_OBJECT` and
/// `SLACKLINE`. A drone sends its position with `UAV` like any other aircraft.
const List<String> sendableTypes = [
  'UNKNOWN', 'GLIDER', 'PARA_GLIDER', 'HAND_GLIDER', 'HELICOPTER', 'UAV', 'PARACHUTE', 'MOTORPLANE', 'JET', //
  'AIRSHIP', 'BALLOON', 'GYROCOPTER', 'FLEX_WING_TRIKES', 'PARA_MOTOR', 'THREE_AXES_LIGHT_PLANE', 'PAV',
];

/// The frozen type codes of the UDP layouts (specification 5.2). A code never changes meaning.
const List<String> typeCodes = [
  'UNKNOWN', 'GLIDER', 'PARA_GLIDER', 'HAND_GLIDER', 'HELICOPTER', 'UAV', 'PARACHUTE', 'MOTORPLANE', 'JET', //
  'AIRSHIP', 'BALLOON', 'GYROCOPTER', 'FLEX_WING_TRIKES', 'PARA_MOTOR', 'THREE_AXES_LIGHT_PLANE', 'PAV',
  'MILITARY', 'STATIC_OBJECT', 'SLACKLINE',
];

/// The transport of a call.
enum Transport {
  /// UDP, for devices in the air.
  udp,

  /// HTTPS, for servers.
  https,
}

/// The layout of a UDP datagram.
enum UdpLayout {
  /// `SSN2`, the smallest datagram (default).
  binary,

  /// `SSN1`, readable, for debugging.
  text,
}

/// A UDP address.
class UdpAddress {
  final String host;
  final int port;

  const UdpAddress(this.host, this.port);

  @override
  bool operator ==(Object other) => other is UdpAddress && other.host == host && other.port == port;

  @override
  int get hashCode => Object.hash(host, port);

  @override
  String toString() => '$host:$port';
}

/// The addresses of one environment of the API.
class NetworkAddresses {
  final String baseUrl;
  final UdpAddress udp;

  const NetworkAddresses(this.baseUrl, this.udp);
}

/// The sandbox, reached with a key that starts with `ssn_test_`.
const NetworkAddresses sandbox =
    NetworkAddresses('https://sandbox-api.safesky-network.com', UdpAddress('sandbox-udp.safesky-network.com', 52100));

/// The live Network, reached with a key that starts with `ssn_live_`.
const NetworkAddresses production =
    NetworkAddresses('https://api.safesky-network.com', UdpAddress('udp.safesky-network.com', 52100));

/// One position of one aircraft.
///
/// Units: degrees for [latitude], [longitude] and [course] (true), metres above mean sea level for [altitude],
/// metres per second for [groundSpeed] and [verticalRate], metres for the accuracies. [lastUpdate] is the time
/// of the fix in seconds since the epoch (UTC); left empty, it is set when the position is sent. [id] is your
/// own stable identifier for the aircraft, at most 20 characters, never personal data. [rfIds] lists at most 3
/// identifiers the aircraft also transmits (ICAO address, FLARM ID, Remote ID).
class Position {
  final String id;
  final double latitude;
  final double longitude;
  final double altitude;
  final double groundSpeed;
  final double course;
  final String aircraftType;
  final String status;
  final int? lastUpdate;
  final double? verticalRate;
  final String? callSign;
  final List<String>? rfIds;
  final double? accuracy;
  final double? altitudeAccuracy;

  const Position({
    required this.id,
    required this.latitude,
    required this.longitude,
    required this.altitude,
    required this.groundSpeed,
    required this.course,
    required this.aircraftType,
    this.status = airborne,
    this.lastUpdate,
    this.verticalRate,
    this.callSign,
    this.rfIds,
    this.accuracy,
    this.altitudeAccuracy,
  });

  /// This position with [lastUpdate] replaced.
  Position withLastUpdate(int lastUpdate) => Position(
        id: id,
        latitude: latitude,
        longitude: longitude,
        altitude: altitude,
        groundSpeed: groundSpeed,
        course: course,
        aircraftType: aircraftType,
        status: status,
        lastUpdate: lastUpdate,
        verticalRate: verticalRate,
        callSign: callSign,
        rfIds: rfIds,
        accuracy: accuracy,
        altitudeAccuracy: altitudeAccuracy,
      );

  /// This position with [lastUpdate] set to now (whole seconds) when it was left empty.
  Position stamped() => lastUpdate != null ? this : withLastUpdate(DateTime.now().millisecondsSinceEpoch ~/ 1000);

  /// Checks what the library can check before sending, and throws an [ArgumentError] naming the field.
  /// The API checks everything again.
  void validate() {
    if (id.isEmpty || id.length > 20 || id.codeUnits.any((c) => c < 0x21 || c > 0x7e)) {
      throw ArgumentError('id: 1 to 20 printable ASCII characters without spaces');
    }
    if (!(latitude >= -90 && latitude <= 90) || !(longitude >= -180 && longitude <= 180)) {
      throw ArgumentError('latitude or longitude out of range');
    }
    if (!altitude.isFinite || !groundSpeed.isFinite || !course.isFinite) {
      throw ArgumentError('altitude, ground_speed and course: finite numbers');
    }
    if (!sendableTypes.contains(aircraftType)) {
      throw ArgumentError('aircraft_type: one of ${sendableTypes.join(', ')}');
    }
    if (status != airborne && status != grounded) {
      throw ArgumentError('status: AIRBORNE or GROUNDED');
    }
    if (rfIds != null && rfIds!.length > 3) {
      throw ArgumentError('rf_ids: at most 3');
    }
    if (callSign != null && callSign!.codeUnits.any((c) => c > 0x7f)) {
      throw ArgumentError('call_sign: ASCII characters only');
    }
  }

  /// The JSON object sent over HTTPS (API specification 4.2).
  Map<String, Object?> toJson() {
    final out = <String, Object?>{
      'id': id,
      'latitude': jsonNumber(latitude),
      'longitude': jsonNumber(longitude),
      'altitude': jsonNumber(altitude),
      'last_update': lastUpdate,
      'ground_speed': jsonNumber(groundSpeed),
      'course': jsonNumber(course),
      'aircraft_type': aircraftType,
      'status': status,
    };
    if (verticalRate != null) out['vertical_rate'] = jsonNumber(verticalRate);
    if (callSign != null) out['call_sign'] = callSign;
    if (rfIds != null) out['rf_ids'] = rfIds;
    if (accuracy != null) out['accuracy'] = jsonNumber(accuracy);
    if (altitudeAccuracy != null) out['altitude_accuracy'] = jsonNumber(altitudeAccuracy);
    return out;
  }

  @override
  String toString() => 'Position(${toJson()})';
}

/// A number for JSON: an integral value is written without a decimal part (450, not 450.0).
num? jsonNumber(num? x) {
  if (x == null) return null;
  if (x is double && x.isFinite && x == x.truncateToDouble()) return x.toInt();
  return x;
}

double? _double(Object? x) => x == null ? null : (x as num).toDouble();

int? _int(Object? x) => x == null ? null : (x as num).toInt();

/// The area of an advisory (specification 4.9). Over HTTPS it carries the radius, the remarks and the outline;
/// over UDP, the radius only, when the reply carries it.
///
/// [radius] is in metres from the centre of the item: a circle of this radius always holds the whole area, so it
/// is the safe side when you draw a circle only. [remarks] is free text from the operator, when given. [area] is
/// the outline as a GeoJSON geometry object (a `Polygon` or a `MultiPolygon`, left as the API sent it), when the
/// operator declared one; null for an area around a point.
class Advisory {
  final int? radius;
  final String? remarks;
  final Map<String, Object?>? area;

  const Advisory({this.radius, this.remarks, this.area});

  /// The `advisory` object of an HTTPS item.
  factory Advisory.fromJson(Map<String, Object?> d) {
    final area = d['area'];
    return Advisory(
      radius: _int(d['radius']),
      remarks: d['remarks'] as String?,
      area: area is Map<String, Object?> ? area : null,
    );
  }

  /// The object as JSON, with the field names of the API; empty fields are left out.
  Map<String, Object?> toJson() {
    final out = <String, Object?>{'radius': radius, 'remarks': remarks, 'area': area};
    out.removeWhere((_, v) => v == null);
    return out;
  }

  @override
  bool operator ==(Object other) =>
      other is Advisory && other.radius == radius && other.remarks == remarks && _deepEquals(other.area, area);

  @override
  int get hashCode => Object.hash(radius, remarks, area?.length);

  @override
  String toString() => 'Advisory(${toJson()})';
}

/// Structural equality of decoded JSON (maps, lists and scalars), for the area of an advisory.
bool _deepEquals(Object? a, Object? b) {
  if (identical(a, b)) return true;
  if (a is Map && b is Map) {
    if (a.length != b.length) return false;
    for (final key in a.keys) {
      if (!b.containsKey(key) || !_deepEquals(a[key], b[key])) return false;
    }
    return true;
  }
  if (a is List && b is List) {
    if (a.length != b.length) return false;
    for (var i = 0; i < a.length; i++) {
      if (!_deepEquals(a[i], b[i])) return false;
    }
    return true;
  }
  return a == b;
}

/// The aircraft and the advisories of one answer, apart, each in the order received. An older server and the
/// UDP layouts put the advisories among the aircraft, told apart by their transponder type.
({List<TrafficItem> traffic, List<TrafficItem> advisories}) splitAdvisories(Iterable<TrafficItem> items) {
  final traffic = <TrafficItem>[];
  final advisories = <TrafficItem>[];
  for (final item in items) {
    (item.isAdvisory ? advisories : traffic).add(item);
  }
  return (traffic: traffic, advisories: advisories);
}

/// One aircraft around you, or one advisory. [id] is the identifier the Network shows, never the sender's own
/// `id`. [distance] is in metres from the point you asked about (absent for an area query).
///
/// An advisory announces an activity in an area (most often a drone operation) rather than an aircraft in
/// flight: its [transponderType] is `ADVISORY`, its position is the centre of the area, and over HTTPS it
/// carries its [advisory] (the radius, the remarks and the outline); over UDP its [advisory] holds the radius
/// only, when the reply carries it. Aircraft have no [advisory]. The client lists advisories apart from the
/// aircraft, in `advisories`.
class TrafficItem {
  final String id;
  final double latitude;
  final double longitude;
  final int? altitude;
  final int? lastUpdate;
  final double? groundSpeed;
  final double? course;
  final String aircraftType;
  final String status;
  final double? verticalRate;
  final String? callSign;
  final String? transponderType;
  final int? distance;
  final Advisory? advisory;

  const TrafficItem({
    required this.id,
    required this.latitude,
    required this.longitude,
    required this.altitude,
    required this.lastUpdate,
    required this.groundSpeed,
    required this.course,
    required this.aircraftType,
    required this.status,
    this.verticalRate,
    this.callSign,
    this.transponderType,
    this.distance,
    this.advisory,
  });

  /// True for an advisory, told by its transponder type whatever the case.
  bool get isAdvisory => transponderType?.toUpperCase() == advisoryType;

  /// An item of the HTTPS answer (API specification 4.4 and 4.9).
  factory TrafficItem.fromJson(Map<String, Object?> d) => TrafficItem(
        id: d['id'] as String,
        latitude: _double(d['latitude'])!,
        longitude: _double(d['longitude'])!,
        altitude: _int(d['altitude']),
        lastUpdate: _int(d['last_update']),
        groundSpeed: _double(d['ground_speed']),
        course: _double(d['course']),
        aircraftType: d['aircraft_type'] as String? ?? 'UNKNOWN',
        status: d['status'] as String? ?? airborne,
        verticalRate: _double(d['vertical_rate']),
        callSign: d['call_sign'] as String?,
        transponderType: d['transponder_type'] as String?,
        distance: _int(d['distance']),
        advisory:
            d['advisory'] is Map<String, Object?> ? Advisory.fromJson(d['advisory'] as Map<String, Object?>) : null,
      );

  /// An item of a text UDP reply: a positional array of 13 elements, trailing ones may be left out, and a
  /// fourteenth for an advisory's radius in metres (specification 4.9, 5.2).
  factory TrafficItem.fromRow(List<Object?> row, String Function(int) typeName) {
    final r = [...row, ...List<Object?>.filled(row.length < 14 ? 14 - row.length : 0, null)];
    final radius = r[13] is num ? (r[13] as num).toInt() : null;
    return TrafficItem(
      id: r[0] as String,
      latitude: _double(r[1])!,
      longitude: _double(r[2])!,
      altitude: _int(r[3]),
      lastUpdate: _int(r[4]),
      groundSpeed: _double(r[5]),
      course: _double(r[6]),
      aircraftType: typeName(_int(r[7]) ?? 0),
      status: r[8] == 'G' ? grounded : airborne,
      verticalRate: _double(r[9]),
      callSign: r[10] as String?,
      transponderType: r[11] as String?,
      distance: _int(r[12]),
      advisory: radius != null ? Advisory(radius: radius) : null,
    );
  }

  /// The item as JSON, with the field names of the API; empty fields are left out.
  Map<String, Object?> toJson() {
    final out = <String, Object?>{
      'id': id,
      'latitude': latitude,
      'longitude': longitude,
      'altitude': altitude,
      'last_update': lastUpdate,
      'ground_speed': groundSpeed,
      'course': course,
      'aircraft_type': aircraftType,
      'status': status,
      'vertical_rate': verticalRate,
      'call_sign': callSign,
      'transponder_type': transponderType,
      'distance': distance,
      'advisory': advisory?.toJson(),
    };
    out.removeWhere((_, v) => v == null);
    return out;
  }

  @override
  bool operator ==(Object other) =>
      other is TrafficItem &&
      other.id == id &&
      other.latitude == latitude &&
      other.longitude == longitude &&
      other.altitude == altitude &&
      other.lastUpdate == lastUpdate &&
      other.groundSpeed == groundSpeed &&
      other.course == course &&
      other.aircraftType == aircraftType &&
      other.status == status &&
      other.verticalRate == verticalRate &&
      other.callSign == callSign &&
      other.transponderType == transponderType &&
      other.distance == distance &&
      other.advisory == advisory;

  @override
  int get hashCode => Object.hash(id, latitude, longitude, altitude, lastUpdate, groundSpeed, course, aircraftType,
      status, verticalRate, callSign, transponderType, distance, advisory);

  @override
  String toString() => 'TrafficItem(${toJson()})';
}

/// Why the API refused a message: [reason] is a stable key (specification 4.6), [field] names the offending
/// field when there is one, [message] explains it in plain words.
class Refusal {
  final int status;
  final String reason;
  final String? field;
  final String message;

  const Refusal({required this.status, required this.reason, this.field, required this.message});

  @override
  String toString() => '$status $reason${field != null ? ' ($field)' : ''}: $message';
}

/// The outcome of [SafeSkyNetworkClient.sendPosition].
///
/// [accepted] is true when the API took the position, null when no answer came back over UDP (the datagram or
/// its reply was lost, or the API dropped a position sent too fast). [skipped] is true when the library did not
/// send at all because the same aircraft was sent less than `minInterval` ago, or a newer position of the same
/// aircraft replaced this one while it waited; [traffic] and [advisories] then repeat the last ones received for
/// it. [traffic] holds the aircraft around the position and [advisories] the advisories (activities announced in
/// an area, most often drone operations), over both transports. [link] is the UDP link as the client sees it
/// after this send (null over HTTPS).
class SendResult {
  final bool? accepted;
  final List<TrafficItem> traffic;
  final List<TrafficItem> advisories;
  final Transport transport;
  final bool skipped;
  final LinkStatus? link;

  const SendResult(
      {required this.accepted,
      this.traffic = const [],
      this.advisories = const [],
      this.transport = Transport.udp,
      this.skipped = false,
      this.link});
}

/// One position of a batch that the API refused, with its [index] in the list you sent.
class RefusedPosition {
  final int index;
  final String? id;
  final String reason;
  final String? field;
  final String message;

  const RefusedPosition({required this.index, this.id, required this.reason, this.field, required this.message});

  factory RefusedPosition.fromJson(Map<String, Object?> d, int offset) => RefusedPosition(
        index: offset + (_int(d['index']) ?? 0),
        id: d['id'] as String?,
        reason: d['reason'] as String? ?? '',
        field: d['field'] as String?,
        message: d['message'] as String? ?? '',
      );

  @override
  String toString() => 'RefusedPosition($index, $id, $reason, $field, $message)';
}

/// The outcome of [SafeSkyNetworkClient.sendPositions]: how many positions were kept, and the refused ones with
/// their index in the list you sent.
class BatchResult {
  final int acceptedCount;
  final List<RefusedPosition> refused;

  const BatchResult({required this.acceptedCount, this.refused = const []});
}

/// The outcome of [SafeSkyNetworkClient.getTraffic]: the aircraft in [traffic], the advisories in [advisories],
/// and the limits the API applied.
class TrafficResult {
  final List<TrafficItem> traffic;
  final List<TrafficItem> advisories;
  final Map<String, Object?> limits;

  const TrafficResult({required this.traffic, this.advisories = const [], this.limits = const {}});
}
