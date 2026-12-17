// Flies a demo circuit against the SafeSky Network API sandbox.
//
// A simulated aircraft takes off from a real airfield on the take off heading and climbs at 3 m/s to 400 m above
// the airfield, flies a local tour of four legs, joins a left hand circuit at 45 degrees (downwind, base, final),
// descends at 3 m/s, lands where it took off, sends its landing notice (GROUNDED for 10 seconds) and stops. Every
// turn is a rate one turn. Its positions follow the integration guide, publish only while you fly: nothing before
// take off, every position over UDP, nothing after the landing notice. Watch the track build up in the sandbox.
//
//   export SAFESKY_NETWORK_KEY=ssn_test_...
//   node examples/demo-circuit.mjs
//   node examples/demo-circuit.mjs --fault knots            # see the check catch a wrong unit
//   node examples/demo-circuit.mjs --base-url http://127.0.0.1:8787   # the Developer Portal's local stand in, over HTTPS
//   node examples/demo-circuit.mjs --base-url http://127.0.0.1:8787 --warp 30   # the same flight in about 36 seconds
//
// The demo sends the call sign DEMO: the technical check of the Developer Portal scores its flights so you can read
// the check, and never lets them be used for a submission, which needs flights of your own integration (API
// specification 4.7 and 6.2). Every run takes real time: the API refuses old timestamps and more than one position
// a second per aircraft. The sandbox shows a copy of the traffic over Europe, so a flight in Europe sees other
// aircraft. The route is shared by the nine libraries (sdk/README.md) and by the portal's own synthetic flights.

import { randomBytes } from 'node:crypto';
import { setTimeout as sleep } from 'node:timers/promises';
import { parseArgs } from 'node:util';

import { AIRBORNE, GROUNDED, RefusedError, SafeSkyNetworkClient } from '@safesky/network';

const EARTH_RADIUS = 6371000.0;
const NOTICE_SECONDS = 10; // the landing notice: GROUNDED positions after the landing, then nothing
const CLIMB_RATE = 3; // metres per second, up and down
const FAULTS = ['knots', 'feet', 'fpm', 'ellipsoid', 'jump', 'new-id'];
const CALL_SIGN = 'DEMO'; // marks a demo flight for the technical check: scored, never used for a submission

// The route in metres in the frame of the take off: f ahead along the take off heading, l to the left. Scaled as a
// whole to the time in the air; the turns between the legs are arcs. Shared by the nine libraries: change it
// everywhere or nowhere.
const ROUTE = [[0, 0], [2000, 0], [5500, -2500], [8000, 2500], [4500, 6000], [1500, 1500], [-1500, 1500], [-1500, 0], [0, 0]];
const TURN_RATE = (3 * Math.PI) / 180; // a rate one turn, radians per second

const HELP = `usage: demo-circuit.mjs [--help] [--key KEY] [--lat LAT] [--lng LNG] [--elevation ELEVATION]
                        [--heading HEADING] [--height HEIGHT] [--speed SPEED] [--minutes MINUTES]
                        [--interval INTERVAL] [--id ID] [--type TYPE] [--fault FAULT]
                        [--transport {udp,https}] [--layout {binary,text}] [--base-url URL] [--warp WARP]

Fly a demo circuit against the SafeSky Network API sandbox: one complete flight from a real airfield,
a local tour and a circuit. The technical check scores it as a demo flight, never used for a submission.

options:
  --help                 show this help message and exit
  --key KEY              a sandbox key, ssn_test_... (default: SAFESKY_NETWORK_KEY)
  --lat LAT              airfield latitude, degrees (default: 50.56814, Baisy-Thy EBBY)
  --lng LNG              airfield longitude, degrees (default: 4.435219)
  --elevation ELEVATION  airfield elevation, metres AMSL (above mean sea level) (default: 160)
  --heading HEADING      take off and landing heading, degrees true (default: 250)
  --height HEIGHT        height of the tour above the airfield, metres (default: 400)
  --speed SPEED          ground speed in the air, metres per second (default: 30)
  --minutes MINUTES      time in the air, the route scaled to it (default: 16)
  --interval INTERVAL    seconds between two positions, 1 at least (default: 1)
  --id ID                your identifier for the aircraft (default: demo-circuit-1, or a new one for
                         every fast run, since fast runs are dated over the same past minutes)
  --type TYPE            aircraft type, for example GLIDER or PARA_GLIDER (default: MOTORPLANE)
  --fault FAULT          reproduce one classic mistake: ${FAULTS.join(', ')}
  --transport {udp,https}  udp, as an app on board sends; https for a desk test (default: udp)
  --layout {binary,text}  UDP layout (default: binary)
  --base-url URL         another API address, for example http://127.0.0.1:8787 for the Developer
                         Portal running on your computer; it has no UDP, so HTTPS is used
  --warp WARP            with --base-url only: fly on a clock WARP times faster, the timestamps spread
                         over the flight's real duration so that it lands now. The local stand in
                         accepts it once Fast flights is on in the debug box (default: 1)`;

/** The point `distance` metres away from (lat, lng) on `bearing` degrees. */
function destination(lat, lng, bearing, distance) {
  const d = distance / EARTH_RADIUS, b = (bearing * Math.PI) / 180, p1 = (lat * Math.PI) / 180, l1 = (lng * Math.PI) / 180;
  const p2 = Math.asin(Math.sin(p1) * Math.cos(d) + Math.cos(p1) * Math.sin(d) * Math.cos(b));
  const l2 = l1 + Math.atan2(Math.sin(b) * Math.sin(d) * Math.cos(p1), Math.cos(d) - Math.sin(p1) * Math.sin(p2));
  return [(p2 * 180) / Math.PI, (((l2 * 180) / Math.PI + 540) % 360) - 180];
}

/** Initial bearing from the first point to the second, degrees clockwise from true north. */
function bearing(lat1, lng1, lat2, lng2) {
  const p1 = (lat1 * Math.PI) / 180, p2 = (lat2 * Math.PI) / 180, dl = ((lng2 - lng1) * Math.PI) / 180;
  const y = Math.sin(dl) * Math.cos(p2), x = Math.cos(p1) * Math.sin(p2) - Math.sin(p1) * Math.cos(p2) * Math.cos(dl);
  return ((Math.atan2(y, x) * 180) / Math.PI + 360) % 360;
}

function fail(message) {
  console.error(message);
  return 2;
}

/** The route flown at `speed` for about `airborneSeconds`: its length and the point [f, l] at a distance along it. */
function makeRoute(airborneSeconds, speed) {
  const legs = ROUTE.slice(1).map(([f, l], i) => {
    const df = f - ROUTE[i][0], dl = l - ROUTE[i][1], len = Math.hypot(df, dl);
    return { len, u: [df / len, dl / len] };
  });
  // The signed turn at each inner point, left positive.
  const turns = legs.slice(1).map((b, i) => { const a = legs[i].u; return Math.atan2(a[0] * b.u[1] - a[1] * b.u[0], a[0] * b.u[0] + a[1] * b.u[1]); });
  const half = (i) => (i >= 0 && i < turns.length ? Math.tan(Math.abs(turns[i]) / 2) : 0);
  const P = legs.reduce((sum, g) => sum + g.len, 0);
  const G = turns.reduce((sum, d) => sum + 2 * Math.tan(Math.abs(d) / 2) - Math.abs(d), 0);
  const F = Math.min(...legs.map((g, i) => g.len / (half(i - 1) + half(i))));
  // Length at scale k with turns of radius R: k P - R G. A rate one turn when every leg holds its two turns,
  // otherwise the largest radius they hold.
  const want = airborneSeconds * speed, r0 = speed / TURN_RATE;
  let k = (want + r0 * G) / P, R = r0;
  if (r0 > k * F) { k = want / (P - F * G); R = k * F; }
  const segs = [];
  let cursor = [0, 0];
  legs.forEach((g, i) => {
    const v = [ROUTE[i + 1][0] * k, ROUTE[i + 1][1] * k], a = g.u, t = R * half(i);
    const t1 = [v[0] - a[0] * t, v[1] - a[1] * t];
    segs.push({ len: Math.hypot(t1[0] - cursor[0], t1[1] - cursor[1]), from: cursor, u: a });
    if (i === turns.length) return;
    const d = turns[i], sign = Math.sign(d), b = legs[i + 1].u;
    const c = [t1[0] - sign * a[1] * R, t1[1] + sign * a[0] * R];
    segs.push({ len: R * Math.abs(d), c, start: Math.atan2(t1[1] - c[1], t1[0] - c[0]), sign });
    cursor = [v[0] + b[0] * t, v[1] + b[1] * t];
  });
  const length = segs.reduce((sum, g) => sum + g.len, 0);
  const at = (s) => {
    for (const [n, g] of segs.entries()) {
      if (s <= g.len || n === segs.length - 1) {
        if (g.from) return [g.from[0] + g.u[0] * s, g.from[1] + g.u[1] * s];
        const th = g.start + (g.sign * s) / R;
        return [g.c[0] + R * Math.cos(th), g.c[1] + R * Math.sin(th)];
      }
      s -= g.len;
    }
    return [0, 0];
  };
  return { length, at };
}

/**
 * The flight as a function of the time since the first position, in seconds: what the aircraft reports before any
 * fault. It takes off from the airfield, flies the route and lands where it took off.
 */
function makeCircuit(a) {
  const route = makeRoute(a.minutes * 60, a.speed);
  const airborne = route.length / a.speed;
  const climb = a.height / CLIMB_RATE;
  const at = (tau) => {
    const [f, l] = route.at(Math.min(route.length, a.speed * tau));
    return destination(a.lat, a.lng, a.heading - (Math.atan2(l, f) * 180) / Math.PI, Math.hypot(f, l));
  };
  // Nothing before take off: the first position is the first airborne one. After the landing, the landing notice.
  const total = airborne + NOTICE_SECONDS;
  const sample = (t) => {
    if (t > airborne) {
      return { latitude: a.lat, longitude: a.lng, altitude: a.elevation, groundSpeed: 0, course: 0, verticalRate: 0, status: GROUNDED, airborneSeconds: null };
    }
    const tau = t;
    const [lat, lng] = at(tau);
    // The course looks one second ahead, or one second back at the end of the route.
    const [pLat, pLng, nLat, nLng] = tau + 1 <= airborne ? [lat, lng, ...at(tau + 1)] : [...at(tau - 1), lat, lng];
    const altitude = tau < climb ? a.elevation + CLIMB_RATE * tau : tau > airborne - climb ? a.elevation + CLIMB_RATE * (airborne - tau) : a.elevation + a.height;
    const verticalRate = tau < climb ? CLIMB_RATE : tau > airborne - climb ? -CLIMB_RATE : 0;
    return { latitude: lat, longitude: lng, altitude, groundSpeed: a.speed, course: bearing(pLat, pLng, nLat, nLng), verticalRate, status: AIRBORNE, airborneSeconds: tau };
  };
  return { total, airborne, sample };
}

/** One classic mistake, applied to what the aircraft reports (API specification 4.7). */
function applyFault(fault, p, id, t, circuit) {
  const out = { ...p, id };
  if (fault === 'knots') out.groundSpeed *= 1.944;
  if (fault === 'feet') out.altitude *= 3.281;
  if (fault === 'ellipsoid') out.altitude += 45;
  if (fault === 'fpm') out.verticalRate *= 196.85;
  if (fault === 'jump' && p.airborneSeconds > 0 && Math.round(p.airborneSeconds) % 120 === 0) {
    [out.latitude, out.longitude] = destination(p.latitude, p.longitude, 90, 2000);
  }
  // A device that regenerates its id halfway keeps the new one until it is switched off.
  if (fault === 'new-id' && t > circuit.airborne / 2) out.id = `${id}-2`;
  return out;
}

async function main() {
  let values;
  try {
    ({ values } = parseArgs({
      options: {
        help: { type: 'boolean', short: 'h' },
        key: { type: 'string', default: process.env.SAFESKY_NETWORK_KEY ?? '' },
        lat: { type: 'string', default: '50.56814' },
        lng: { type: 'string', default: '4.435219' },
        elevation: { type: 'string', default: '160' },
        heading: { type: 'string', default: '250' },
        height: { type: 'string', default: '400' },
        speed: { type: 'string', default: '30' },
        minutes: { type: 'string', default: '16' },
        interval: { type: 'string', default: '1' },
        id: { type: 'string', default: '' },
        type: { type: 'string', default: 'MOTORPLANE' },
        fault: { type: 'string', default: '' },
        transport: { type: 'string', default: 'udp' },
        layout: { type: 'string', default: 'binary' },
        'base-url': { type: 'string', default: '' },
        warp: { type: 'string', default: '1' },
      },
    }));
  } catch (error) {
    return fail(`${HELP}\n\n${error.message}`);
  }
  if (values.help) {
    console.log(HELP);
    return 0;
  }
  const args = { ...values };
  for (const name of ['lat', 'lng', 'elevation', 'heading', 'height', 'speed', 'minutes', 'interval', 'warp']) {
    args[name] = Number(values[name]);
    if (!Number.isFinite(args[name])) return fail(`--${name}: a number`);
  }
  if (args.transport === 'auto') return fail('--transport auto is retired: an app on board publishes over UDP only (the default); https is for a desk test.');
  if (!['udp', 'https'].includes(args.transport)) return fail('--transport: udp or https');
  if (args.speed <= 0 || args.minutes <= 0) return fail('--speed and --minutes: above 0.');
  if (!['binary', 'text'].includes(args.layout)) return fail('--layout: binary or text');
  if (args.fault && !FAULTS.includes(args.fault)) return fail(`--fault: one of ${FAULTS.join(', ')}`);
  if (!args.key || !args.key.startsWith('ssn_test_')) {
    return fail('Give a sandbox key (ssn_test_...) with --key or SAFESKY_NETWORK_KEY.');
  }
  if (args.interval < 1) return fail('--interval: 1 second at least, the cadence the API accepts per aircraft.');
  if (args.warp < 1) return fail('--warp: 1 at least.');
  if (args.warp > 1 && !args['base-url']) return fail('--warp needs --base-url: only the local stand in accepts a fast clock, the sandbox never does.');

  const circuit = makeCircuit(args);
  // A base URL (a local API) has no UDP: the whole flight goes over HTTPS.
  if (args['base-url']) args.transport = 'https';
  const fast = args.warp > 1;
  // Two fast runs under one id would overlap in time and mix into one flight: each gets its own id by default.
  // Random, not the clock: runs started together in one shell loop start in the same millisecond.
  args.id ||= fast ? `demo-${randomBytes(4).toString('hex')}` : 'demo-circuit-1';
  const client = new SafeSkyNetworkClient(args.key, {
    transport: args.transport, udpLayout: args.layout, ...(args['base-url'] && { baseUrl: args['base-url'] }),
    ...(fast && { minInterval: 0 }), // the flight's own clock keeps its positions apart
  });
  const startedAt = Date.now();
  // A fast flight is dated as if it had started its real duration ago, so that it lands now.
  const clockStart = startedAt / 1000 - (fast ? circuit.total : 0);
  let sent = 0;
  try {
    console.log(`Flying ${Math.round(circuit.airborne / 60)} minutes from ${args.lat}, ${args.lng} (${args.elevation} m) as ${args.id} over `
      + `${args.transport.toUpperCase()}${args.transport !== 'https' ? ` (${args.layout})` : ''}${args.fault ? `, with the fault "${args.fault}"` : ''}`
      + `${fast ? `, ${args.warp} times faster (about ${Math.round(circuit.total / args.warp)} s)` : ''}.`);
    for (let step = 0; ; step++) {
      const t = step * args.interval;
      if (t > circuit.total) break;
      const p = applyFault(args.fault, circuit.sample(t), args.id, t, circuit);
      const position = {
        id: p.id, latitude: p.latitude, longitude: p.longitude, altitude: Math.round(p.altitude),
        groundSpeed: Math.round(p.groundSpeed * 10) / 10, course: Math.round(p.course * 10) / 10, aircraftType: args.type,
        status: p.status, verticalRate: Math.round(p.verticalRate * 10) / 10, callSign: CALL_SIGN, lastUpdate: Math.floor(fast ? clockStart + t : Date.now() / 1000),
      };
      let result;
      try {
        result = await client.sendPosition(position, { transport: args.transport });
      } catch (error) {
        if (error instanceof RefusedError) {
          console.error(`Refused: ${error.reason} (${error.field}): ${error.refusal.message}`);
          return 1;
        }
        throw error;
      }
      sent += 1;
      const nearest = result.traffic.filter((a) => a.distance !== null)
        .reduce((best, a) => (best === null || a.distance < best.distance ? a : best), null);
      let state = result.accepted === null
        ? `no answer (link ${result.link?.state ?? 'unknown'})`
        : `${result.traffic.length} aircraft around`;
      if (nearest !== null) state += `, nearest ${nearest.callSign || nearest.id} at ${(nearest.distance / 1000).toFixed(1)} km`;
      const clock = new Date().toTimeString().slice(0, 8);
      console.log(`${clock} ${position.status.toLowerCase().padEnd(8)} ${position.latitude.toFixed(5)} ${position.longitude.toFixed(5)} ${position.altitude} m ${state}`);
      // Stay on the planned clock, whatever a request took.
      const wait = startedAt + ((step + 1) * args.interval * 1000) / args.warp - Date.now();
      if (wait > 0) await sleep(wait);
    }
  } finally {
    await client.close();
  }
  console.log(`Landed after ${sent} positions, landing notice sent: one complete flight, scored by the technical check as a demo flight.`);
  return 0;
}

process.exitCode = await main();
