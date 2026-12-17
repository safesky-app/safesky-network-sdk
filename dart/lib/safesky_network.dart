/// SafeSky Network API client for Dart and Flutter.
///
/// ```dart
/// import 'package:safesky_network/safesky_network.dart';
///
/// final client = SafeSkyNetworkClient('ssn_test_...');
/// final result = await client.sendPosition(const Position(id: 'my-aircraft-1', latitude: 50.69,
///     longitude: 4.39, altitude: 450, groundSpeed: 42, course: 270, aircraftType: 'MOTORPLANE'));
/// for (final aircraft in result.traffic) {
///   print('${aircraft.id} ${aircraft.distance}');
/// }
/// client.close();
/// ```
library;

export 'src/client.dart' show SafeSkyNetworkClient, version, userAgent, maxTrafficIds;
export 'src/errors.dart';
export 'src/link.dart' show LinkState, LinkStatus, LinkSupervisionOptions, LinkObserver;
export 'src/units.dart' show Units;
export 'src/models.dart'
    show
        airborne,
        grounded,
        advisoryType,
        sendableTypes,
        typeCodes,
        Transport,
        UdpLayout,
        UdpAddress,
        NetworkAddresses,
        sandbox,
        production,
        Position,
        TrafficItem,
        Advisory,
        splitAdvisories,
        Refusal,
        SendResult,
        RefusedPosition,
        BatchResult,
        TrafficResult;
