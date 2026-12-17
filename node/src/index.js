// SafeSky Network API client for Node.js.
//
//   import { SafeSkyNetworkClient } from '@safesky/network';
//
//   const client = new SafeSkyNetworkClient('ssn_test_...');
//   const result = await client.sendPosition({ id: 'my-aircraft-1', latitude: 50.69, longitude: 4.39,
//     altitude: 450, groundSpeed: 42, course: 270, aircraftType: 'MOTORPLANE' });
//   for (const aircraft of result.traffic) console.log(aircraft.id, aircraft.distance);
//   await client.close();

export {
  MAX_BATCH, MAX_TRAFFIC_IDS, PRODUCTION, SANDBOX, SafeSkyNetworkClient, USER_AGENT, VERSION,
} from './client.js';
export { RateLimitedError, RefusedError, SafeSkyNetworkError, TransportError } from './errors.js';
export { LINK_SUPERVISION_DEFAULTS, LinkState } from './link.js';
export { ADVISORY, AIRBORNE, GROUNDED, isAdvisory, SENDABLE_TYPES, TYPE_CODES, validatePosition } from './models.js';
export { units } from './units.js';
