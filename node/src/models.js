// The messages of the SafeSky Network API (API specification 4.2, 4.4 and 4.6).
//
// A position is a plain object with camelCase fields (`groundSpeed`, `aircraftType`, `lastUpdate` and so on).
// The library writes the API's own field names (`ground_speed`, `aircraft_type`, `last_update`) on the wire.

/**
 * Aircraft types a client may send (specification 4.4): every type but MILITARY, STATIC_OBJECT and SLACKLINE.
 * A drone sends its position with UAV like any other aircraft.
 */
export const SENDABLE_TYPES = Object.freeze([
  'UNKNOWN', 'GLIDER', 'PARA_GLIDER', 'HAND_GLIDER', 'HELICOPTER', 'UAV', 'PARACHUTE', 'MOTORPLANE', 'JET',
  'AIRSHIP', 'BALLOON', 'GYROCOPTER', 'FLEX_WING_TRIKES', 'PARA_MOTOR', 'THREE_AXES_LIGHT_PLANE', 'PAV',
]);

/** The frozen type codes of the UDP layouts (specification 5.2). A code never changes meaning. */
export const TYPE_CODES = Object.freeze([
  'UNKNOWN', 'GLIDER', 'PARA_GLIDER', 'HAND_GLIDER', 'HELICOPTER', 'UAV', 'PARACHUTE', 'MOTORPLANE', 'JET',
  'AIRSHIP', 'BALLOON', 'GYROCOPTER', 'FLEX_WING_TRIKES', 'PARA_MOTOR', 'THREE_AXES_LIGHT_PLANE', 'PAV', 'MILITARY',
  'STATIC_OBJECT', 'SLACKLINE',
]);

export const AIRBORNE = 'AIRBORNE';
export const GROUNDED = 'GROUNDED';

/** The transponder type of an advisory item (specification 4.9). */
export const ADVISORY = 'ADVISORY';

const ID = /^[\x21-\x7e]{1,20}$/; // printable ASCII, no spaces
const ASCII = /^[\x00-\x7f]*$/;

const isNumber = (x) => typeof x === 'number' && Number.isFinite(x);
const given = (x) => x !== undefined && x !== null;

/** A copy of the position with `status` defaulted and `lastUpdate` set to now (whole seconds) when left empty. */
export function stamp(position) {
  if (position === null || typeof position !== 'object') throw new TypeError('position: an object');
  const copy = { ...position };
  if (!given(copy.status)) copy.status = AIRBORNE;
  if (!given(copy.lastUpdate)) copy.lastUpdate = Math.floor(Date.now() / 1000);
  return copy;
}

/** Checks what the library can check before sending. The API checks everything again. */
export function validatePosition(p) {
  if (typeof p.id !== 'string' || !ID.test(p.id)) {
    throw new TypeError('id: 1 to 20 printable ASCII characters without spaces');
  }
  if (!isNumber(p.latitude) || !isNumber(p.longitude) || p.latitude < -90 || p.latitude > 90
      || p.longitude < -180 || p.longitude > 180) {
    throw new TypeError('latitude or longitude out of range');
  }
  for (const name of ['altitude', 'groundSpeed', 'course']) {
    if (!isNumber(p[name])) throw new TypeError(`${name}: a number`);
  }
  for (const name of ['verticalRate', 'accuracy', 'altitudeAccuracy']) {
    if (given(p[name]) && !isNumber(p[name])) throw new TypeError(`${name}: a number`);
  }
  if (!Number.isInteger(p.lastUpdate) || p.lastUpdate < 0) {
    throw new TypeError('lastUpdate: whole seconds since the epoch');
  }
  if (!SENDABLE_TYPES.includes(p.aircraftType)) {
    throw new TypeError(`aircraftType: one of ${SENDABLE_TYPES.join(', ')}`);
  }
  if (p.status !== AIRBORNE && p.status !== GROUNDED) throw new TypeError('status: AIRBORNE or GROUNDED');
  if (given(p.rfIds)) {
    if (!Array.isArray(p.rfIds) || p.rfIds.length > 3) throw new TypeError('rfIds: at most 3');
    if (!p.rfIds.every((rf) => typeof rf === 'string' && ASCII.test(rf))) {
      throw new TypeError('rfIds: ASCII characters only');
    }
  }
  if (given(p.callSign) && (typeof p.callSign !== 'string' || !ASCII.test(p.callSign))) {
    throw new TypeError('callSign: ASCII characters only');
  }
}

/** The position as the API's JSON object (HTTPS). */
export function positionToJson(p) {
  const out = {
    id: p.id, latitude: p.latitude, longitude: p.longitude, altitude: p.altitude, last_update: p.lastUpdate,
    ground_speed: p.groundSpeed, course: p.course, aircraft_type: p.aircraftType, status: p.status ?? AIRBORNE,
  };
  if (given(p.verticalRate)) out.vertical_rate = p.verticalRate;
  if (given(p.callSign)) out.call_sign = p.callSign;
  if (given(p.rfIds)) out.rf_ids = p.rfIds;
  if (given(p.accuracy)) out.accuracy = p.accuracy;
  if (given(p.altitudeAccuracy)) out.altitude_accuracy = p.altitudeAccuracy;
  return out;
}

const orNull = (x) => (x === undefined ? null : x);

/**
 * The area of an advisory (specification 4.9): `radius` in metres from the centre of the item (a circle of this
 * radius always holds the whole area), `remarks` from the operator when given, and `area` the outline as a GeoJSON
 * geometry object, as the API sent it, when the operator declared one (null for an area around a point). Over
 * HTTPS it carries all three; over UDP, the radius only, when the reply carries it.
 */
export function advisoryFromJson(d) {
  return {
    radius: orNull(d.radius),
    remarks: orNull(d.remarks),
    area: d.area !== null && typeof d.area === 'object' ? d.area : null,
  };
}

/** True for an advisory, told by its transponder type whatever the case. */
export function isAdvisory(item) {
  return typeof item.transponderType === 'string' && item.transponderType.toUpperCase() === ADVISORY;
}

/**
 * The aircraft and the advisories of one answer, apart, each in the order received. An older server and the UDP
 * layouts put the advisories among the aircraft, told apart by their transponder type.
 */
export function splitAdvisories(items) {
  const traffic = [];
  const advisories = [];
  for (const item of items) (isAdvisory(item) ? advisories : traffic).push(item);
  return { traffic, advisories };
}

/**
 * One aircraft, or one advisory, of an HTTPS answer. Absent optional fields are null. An advisory (an activity
 * announced in an area, most often a drone operation) has `transponderType` `ADVISORY` and carries its
 * `advisory`; an aircraft has `advisory` null. Over UDP an advisory's `advisory` holds the radius only, when the
 * reply carries it (see codec.js).
 */
export function trafficItemFromJson(d) {
  return {
    id: d.id,
    latitude: d.latitude,
    longitude: d.longitude,
    altitude: orNull(d.altitude),
    lastUpdate: orNull(d.last_update),
    groundSpeed: orNull(d.ground_speed),
    course: orNull(d.course),
    aircraftType: d.aircraft_type ?? 'UNKNOWN',
    status: d.status ?? AIRBORNE,
    verticalRate: orNull(d.vertical_rate),
    callSign: orNull(d.call_sign),
    transponderType: orNull(d.transponder_type),
    distance: orNull(d.distance),
    advisory: d.advisory !== null && typeof d.advisory === 'object' ? advisoryFromJson(d.advisory) : null,
  };
}
