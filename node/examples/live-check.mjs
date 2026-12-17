// Checks the library against the SafeSky Network API sandbox, one line per step.
//
//   node examples/live-check.mjs ssn_test_...
//   SAFESKY_NETWORK_KEY=ssn_test_... node examples/live-check.mjs
//
// Exits with 1 at the first unexpected answer, 2 without a sandbox key.

import { setTimeout as sleep } from 'node:timers/promises';

import { RefusedError, SafeSkyNetworkClient } from '@safesky/network';

const LANG = 'node';
const CALL_SIGN = 'SDKTEST';

const key = process.argv[2] ?? process.env.SAFESKY_NETWORK_KEY;
if (!key || !key.startsWith('ssn_test_')) {
  console.error('Give a sandbox key (ssn_test_...) as the first argument or in SAFESKY_NETWORK_KEY.');
  process.exit(2);
}

function pos(id, extra = {}) {
  return {
    id, latitude: 50.8798, longitude: 4.7005, altitude: 450, groundSpeed: 42, course: 90,
    aircraftType: 'MOTORPLANE', callSign: CALL_SIGN, ...extra,
  };
}

class Unexpected extends Error {}

function expect(condition, line) {
  if (!condition) throw new Unexpected(line);
  console.log(line);
}

/** The refusal of `call`, which must be refused with `reason`. */
async function refusal(what, call, reason) {
  try {
    await call();
  } catch (error) {
    if (error instanceof RefusedError) {
      expect(error.reason === reason, `${what}: ${error.status} ${error.reason} ${error.field}`);
      return;
    }
    throw error;
  }
  throw new Unexpected(`${what}: accepted, a refusal with reason ${reason} was expected`);
}

const client = new SafeSkyNetworkClient(key);
const text = new SafeSkyNetworkClient(key, { udpLayout: 'text' });
let code = 0;
try {
  const health = await client.health();
  expect(health.ok === true, `health: ${JSON.stringify(health)}`);

  let r = await client.sendPosition(pos(`${LANG}-udp-bin`));
  expect(r.accepted === true, `udp binary: ${r.accepted} ${r.traffic.length} aircraft`);

  r = await text.sendPosition(pos(`${LANG}-udp-txt`, { latitude: 50.8801 }));
  expect(r.accepted === true, `udp text: ${r.accepted} ${r.traffic.length} aircraft`);

  r = await client.sendPosition(pos(`${LANG}-https`, { latitude: 50.8805 }), { transport: 'https', radius: 5000 });
  expect(r.accepted === true, `https: ${r.accepted} ${r.traffic.length} aircraft`);

  const batch = await client.sendPositions([0, 1, 2].map((i) => pos(`${LANG}-fleet-${i}`,
    { latitude: [50.880, 50.881, 50.882][i] })));
  expect(batch.acceptedCount === 3 && batch.refused.length === 0,
    `batch: ${batch.acceptedCount} accepted, ${batch.refused.length} refused`);

  await sleep(3000);
  const around = await client.getTraffic(50.8798, 4.7005, 3000);
  const ours = around.traffic.filter((t) => t.callSign === CALL_SIGN).length;
  expect(Array.isArray(around.traffic), `traffic around: ${around.traffic.length} aircraft, ${ours} with call `
    + `sign ${CALL_SIGN}, limits ${JSON.stringify(around.limits)}`);

  const box = await client.getTrafficInBox(50.5, 4.0, 51.0, 4.9);
  expect(Array.isArray(box.traffic), `box: ${box.traffic.length} aircraft`);

  await refusal('refusal over https',
    () => client.sendPosition(pos(`${LANG}-refused`, { altitude: 99999 }), { transport: 'https' }), 'units');
  await refusal('refusal over udp', () => client.sendPosition(pos(`${LANG}-refused-udp`, { altitude: 20000 })),
    'units');
} catch (error) {
  console.error(error instanceof Unexpected ? `unexpected: ${error.message}` : `failed: ${error.stack ?? error}`);
  code = 1;
} finally {
  await client.close();
  await text.close();
}
process.exitCode = code;
