// Type declarations of the @safesky/network package (SafeSky Network API, specification 4.7).

/** Aircraft types a client may send. A drone sends its position with `UAV` like any other aircraft. */
export type SendableType =
  | 'UNKNOWN' | 'GLIDER' | 'PARA_GLIDER' | 'HAND_GLIDER' | 'HELICOPTER' | 'UAV' | 'PARACHUTE' | 'MOTORPLANE' | 'JET'
  | 'AIRSHIP' | 'BALLOON' | 'GYROCOPTER' | 'FLEX_WING_TRIKES' | 'PARA_MOTOR' | 'THREE_AXES_LIGHT_PLANE' | 'PAV';

/** Every type the Network may show, including those a client may not send (MILITARY, STATIC_OBJECT, SLACKLINE). */
export type AircraftType = SendableType | 'MILITARY' | 'STATIC_OBJECT' | 'SLACKLINE';

export type Status = 'AIRBORNE' | 'GROUNDED';
export type Transport = 'udp' | 'https';
export type UdpLayout = 'binary' | 'text';

/**
 * One position of one aircraft.
 *
 * Units: degrees for `latitude`, `longitude` and `course` (true), metres above mean sea level for `altitude`,
 * metres per second for `groundSpeed` and `verticalRate`, metres for the accuracies.
 */
export interface Position {
  /** Your own stable identifier for the aircraft, 1 to 20 printable ASCII characters, never personal data. */
  id: string;
  latitude: number;
  longitude: number;
  /** Metres above mean sea level, not above the WGS 84 ellipsoid. */
  altitude: number;
  groundSpeed: number;
  course: number;
  aircraftType: SendableType;
  /** Defaults to AIRBORNE. */
  status?: Status;
  /** Time of the fix in whole seconds since the epoch (UTC). Left empty, it is set when the position is sent. */
  lastUpdate?: number | null;
  verticalRate?: number | null;
  /** Text shown to others, ASCII. */
  callSign?: string | null;
  /** At most 3 identifiers the aircraft also transmits (ICAO address, FLARM ID, Remote ID). */
  rfIds?: string[] | null;
  accuracy?: number | null;
  altitudeAccuracy?: number | null;
}

/**
 * The area of an advisory. Over HTTPS it carries the radius, the remarks and the outline; over UDP, the radius
 * only, when the reply carries it (`remarks` and `area` are then null). `radius` is in metres from the centre of
 * the item: a circle of this radius always holds the whole area, so it is the safe side when you draw a circle
 * only. `remarks` is free text from the operator, when given. `area` is the outline as a GeoJSON geometry object
 * (a `Polygon` or a `MultiPolygon`, as the API sent it), when the operator declared one; null for an area around a
 * point.
 */
export interface Advisory {
  radius: number | null;
  remarks: string | null;
  area: Record<string, unknown> | null;
}

/**
 * One aircraft around you, or one advisory. `id` is the identifier the Network shows, never the sender's own
 * `id`. `distance` is in metres from the point you asked about (null for an area query). Absent optional fields
 * are null.
 *
 * An advisory announces an activity in an area (most often a drone operation) rather than an aircraft in flight:
 * its `transponderType` is `ADVISORY`, its position is the centre of the area, and over HTTPS it carries its
 * `advisory` (the radius, the remarks and the outline); over UDP its `advisory` holds the radius only, when the
 * reply carries it, and is null otherwise. Aircraft have `advisory` null. The client lists advisories apart from
 * the aircraft, in `advisories`.
 */
export interface TrafficItem {
  id: string;
  latitude: number;
  longitude: number;
  altitude: number | null;
  lastUpdate: number | null;
  groundSpeed: number | null;
  course: number | null;
  aircraftType: AircraftType;
  status: Status;
  verticalRate: number | null;
  callSign: string | null;
  transponderType: string | null;
  distance: number | null;
  advisory: Advisory | null;
}

/** Why the API refused a message. `reason` is a stable key, `field` names the offending field when there is one. */
export interface Refusal {
  status: number;
  reason: string;
  field: string | null;
  message: string;
}

/** The state of the UDP link, as the client sees it from the replies of the API (specification 4.8). */
export type LinkStateValue = 'connecting' | 'connected' | 'degraded' | 'lost' | 'key_revoked';

export declare const LinkState: Readonly<{
  /** No reply yet since the client started. */
  CONNECTING: 'connecting';
  /** The last send was answered. */
  CONNECTED: 'connected';
  /** Sends went unanswered, under five seconds of silence since the last reply. */
  DEGRADED: 'degraded';
  /** Five seconds without a reply; the client rebinds the socket with a backoff. */
  LOST: 'lost';
  /** The API answered that the key is revoked or suspended: the link works, the key does not. */
  KEY_REVOKED: 'key_revoked';
}>;

/** The link as the client sees it: the state and the counters behind it. */
export interface LinkStatus {
  state: LinkStateValue;
  /** Consecutive sends without a reply. */
  unansweredSends: number;
  /** Rebinds of the socket since the last reply. */
  rebinds: number;
  /** Seconds since the last reply, null before the first one. */
  secondsSinceLastReply: number | null;
}

/** The parameters of link supervision, in seconds. The defaults are those of the specification. */
export interface LinkSupervisionOptions {
  /**
   * Seconds without a reply (since the last reply or, before any reply, since the first send) after which an
   * unanswered send makes the link lost and rebinds the socket. Default 5.
   */
  silenceBeforeRebind?: number;
  /** Seconds between the first rebind and the next one; doubles up to maxRebindInterval. Default 5. */
  minRebindInterval?: number;
  /** Cap of the seconds between two rebinds. Default 30. */
  maxRebindInterval?: number;
  /** Random seconds added to each interval. Default 1. */
  rebindJitter?: number;
  /** Seconds a rebind (resolving the host and binding) may take before it counts as failed. Default 10. */
  rebindTimeout?: number;
  /** Seconds after the first send during which notifyNetworkChanged() is ignored. Default 3. */
  startupGrace?: number;
  /** Seconds between two offline warnings. Default 30. */
  offlineWarningInterval?: number;
}

export declare const LINK_SUPERVISION_DEFAULTS: Readonly<Required<LinkSupervisionOptions>>;

/** What the app wants to hear from the link: every state change, and the rate limited offline warnings. */
export interface LinkObserver {
  stateChanged?: (state: LinkStateValue) => void;
  warning?: (message: string) => void;
}

/**
 * The outcome of sendPosition. `accepted` is true when the API took the position, null when no answer came back
 * over UDP. `traffic` holds the aircraft around the position and `advisories` the advisories, over both
 * transports. `skipped` is true when the library did not send because the same aircraft was sent less than
 * `minInterval` ago, or a newer position of the same aircraft replaced this one while it waited; `traffic` and
 * `advisories` then repeat the last ones received for it. `link` is the UDP link after this send, null over HTTPS.
 */
export interface SendResult {
  accepted: boolean | null;
  traffic: TrafficItem[];
  advisories: TrafficItem[];
  transport: Transport;
  skipped: boolean;
  link: LinkStatus | null;
}

/** One refused position of a batch, with its index in the list you sent. */
export interface RefusedPosition {
  index: number;
  id?: string;
  reason: string;
  field: string | null;
  message: string;
  [name: string]: unknown;
}

export interface BatchResult {
  acceptedCount: number;
  refused: RefusedPosition[];
}

/**
 * The aircraft in `traffic`, the advisories in `advisories`, and the limits the API applied, as it sent them (for
 * example `max_radius`).
 */
export interface TrafficResult {
  traffic: TrafficItem[];
  advisories: TrafficItem[];
  limits: Record<string, unknown>;
}

export interface UdpAddress {
  host: string;
  port: number;
}

export interface ClientOptions {
  /** Used by sendPosition unless a call says otherwise. Default 'udp'. */
  transport?: Transport;
  /** Default 'binary' (the smallest datagram); 'text' is readable, for debugging. */
  udpLayout?: UdpLayout;
  /** Overrides the HTTPS address, for example http://localhost:8090 for a local API. */
  baseUrl?: string;
  /** Overrides the UDP address. */
  udpAddress?: UdpAddress;
  /** Seconds to wait for an HTTPS answer. Default 10. */
  timeout?: number;
  /** Seconds to wait for the UDP replies. Default 1.5. */
  udpReplyTimeout?: number;
  /** Retries of an HTTPS call after a 429, a 502, 503 or 504, or a network error. Default 3. */
  maxRetries?: number;
  /** Seconds between two positions of the same aircraft. Faster positions are not sent. Default 1. */
  minInterval?: number;
  /** The parameters of link supervision (specification 4.8); the defaults are those of the specification. */
  linkSupervision?: LinkSupervisionOptions;
}

export interface SendOptions {
  transport?: Transport;
  /** Metres around the position for the traffic returned over HTTPS. */
  radius?: number;
  /** Metres above and below the position for the traffic returned over HTTPS. */
  altitudeDelta?: number;
}

export interface AltitudeOptions {
  altitudeMin?: number;
  altitudeMax?: number;
  /**
   * The ids you publish your own aircraft under (one for an app, several for a batch, 50 at most): they stay
   * out of the answer, as in the reply to a position. Sent as the `id` query parameter.
   */
  ids?: string[];
}

/**
 * Unit conversions between the units of the API (metres, metres per second) and the units pilots read (feet, knots,
 * feet per minute, nautical miles). Exact, with no rounding: round only when you display.
 */
export declare const units: Readonly<{
  /** Feet to metres, for an altitude. */
  feetToMetres(feet: number): number;
  /** Metres to feet, for an altitude. */
  metresToFeet(metres: number): number;
  /** Knots to metres per second, for a ground speed. */
  knotsToMetresPerSecond(knots: number): number;
  /** Metres per second to knots, for a ground speed. */
  metresPerSecondToKnots(metresPerSecond: number): number;
  /** Feet per minute to metres per second, for a vertical rate. */
  feetPerMinuteToMetresPerSecond(feetPerMinute: number): number;
  /** Metres per second to feet per minute, for a vertical rate. */
  metresPerSecondToFeetPerMinute(metresPerSecond: number): number;
  /** Kilometres to nautical miles, for a distance. */
  kilometresToNauticalMiles(kilometres: number): number;
  /** Nautical miles to kilometres, for a distance. */
  nauticalMilesToKilometres(nauticalMiles: number): number;
}>;

export declare const VERSION: string;
export declare const USER_AGENT: string;
export declare const MAX_BATCH: number;
/** The transponder type of an advisory item. */
export declare const ADVISORY: 'ADVISORY';
/** True for an advisory, told by its transponder type whatever the case. */
export declare function isAdvisory(item: TrafficItem): boolean;
/** Ids one traffic query may leave out (50). */
export declare const MAX_TRAFFIC_IDS: number;
export declare const SANDBOX: Readonly<{ baseUrl: string; udpAddress: Readonly<UdpAddress> }>;
export declare const PRODUCTION: Readonly<{ baseUrl: string; udpAddress: Readonly<UdpAddress> }>;
export declare const AIRBORNE: 'AIRBORNE';
export declare const GROUNDED: 'GROUNDED';
export declare const SENDABLE_TYPES: readonly SendableType[];
/** The frozen type codes of the UDP layouts: the index of a type is its code. */
export declare const TYPE_CODES: readonly AircraftType[];

/** Checks what the library can check before sending; throws a TypeError. `lastUpdate` and `status` must be set. */
export declare function validatePosition(position: Position): void;

/** A client for one API key. Call close() when done. */
export declare class SafeSkyNetworkClient {
  /** Throws a TypeError when the key does not start with ssn_test_ or ssn_live_. */
  constructor(apiKey: string, options?: ClientOptions);
  readonly kid: string;
  readonly baseUrl: string;
  readonly udpAddress: UdpAddress;
  transport: Transport;
  udpLayout: UdpLayout;
  timeout: number;
  udpReplyTimeout: number;
  maxRetries: number;
  minInterval: number;
  readonly linkSupervision: Readonly<Required<LinkSupervisionOptions>>;

  /** The UDP link as the client sees it from the replies of the API. */
  readonly linkStatus: LinkStatus;
  /** Registers the link observer (state changes and offline warnings). Replaces the previous one. */
  setLinkObserver(observer: LinkObserver): void;
  /**
   * Tells the client the network changed: the next send rebinds the socket first, whatever the backoff. `network`
   * identifies the network your platform reported (for example `'100:cellular'`): the same network reported again
   * is then ignored, so a platform that repeats its signal never rebinds a working socket. Without it every call
   * counts.
   */
  notifyNetworkChanged(network?: string | null): void;

  /** Sends one position and returns the traffic around it. */
  sendPosition(position: Position, options?: SendOptions): Promise<SendResult>;
  /** Sends the aircraft your app tracks over HTTPS, in batches of at most 500. */
  sendPositions(positions: Iterable<Position>): Promise<BatchResult>;
  /** The traffic around a point, `radius` in metres. */
  getTraffic(latitude: number, longitude: number, radius?: number, options?: AltitudeOptions): Promise<TrafficResult>;
  /** The traffic in a bounding box (of any size). */
  getTrafficInBox(minLatitude: number, minLongitude: number, maxLatitude: number, maxLongitude: number,
    options?: AltitudeOptions): Promise<TrafficResult>;
  /** The API's public health answer. Needs no signature. */
  health(): Promise<Record<string, unknown>>;
  /** Closes the UDP socket and the HTTPS connections. */
  close(): Promise<void>;
}

/** Base class of every error of this library. */
export declare class SafeSkyNetworkError extends Error {}

/** The API refused the request. */
export declare class RefusedError extends SafeSkyNetworkError {
  constructor(refusal: Refusal);
  readonly refusal: Refusal;
  readonly status: number;
  /** A stable key you can test in code: units, missing_field, aircraft_type, cadence, signature, key_revoked... */
  readonly reason: string;
  readonly field: string | null;
}

/** Still limited after waiting as asked. */
export declare class RateLimitedError extends RefusedError {
  constructor(refusal: Refusal, retryAfter: number | null);
  /** Seconds, or null when the API did not say. */
  readonly retryAfter: number | null;
}

/** The API could not be reached after the retries. */
export declare class TransportError extends SafeSkyNetworkError {
  constructor(message: string, options?: { cause?: unknown; status?: number });
  /** 502, 503 or 504 when the API kept answering one of them, otherwise null. */
  readonly status: number | null;
}
