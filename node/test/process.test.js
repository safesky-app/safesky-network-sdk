// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 SafeSky SRL
//
// A send that waits for its UDP reply keeps the process alive: a program whose only work is that wait (the live
// check, the demo circuit, a small script) gets its answer instead of exiting with an unsettled await. An idle
// client still never keeps a program alive.
import assert from 'node:assert/strict';
import { execFile } from 'node:child_process';
import dgram from 'node:dgram';
import { fileURLToPath } from 'node:url';
import { after, before, describe, it } from 'node:test';
import { encodeBinaryReply } from '../src/codec.js';

const ENTRY = fileURLToPath(new URL('../src/index.js', import.meta.url));
const KEY = 'ssn_test_unittest0000000000000000000000000000000000';
const OTHER = {
  id: 'SN53B2FC82B0', latitude: 50.7, longitude: 4.4, altitude: 500, lastUpdate: 1763200000, groundSpeed: 30,
  course: 90, aircraftType: 'GLIDER', status: 'AIRBORNE',
};

function child(script) {
  return new Promise((resolve) => {
    execFile(process.execPath, ['--input-type=module', '-e', script], { timeout: 10000 }, (error, stdout, stderr) => {
      resolve({ code: error ? error.code : 0, stdout: stdout.trim(), stderr });
    });
  });
}

describe('the process stays alive while a send waits', () => {
  let server;
  let port;
  before(async () => {
    server = dgram.createSocket('udp4');
    server.on('message', (_, from) => {
      // The reply comes late, while nothing but the wait is pending in the client's process.
      setTimeout(() => server.send(encodeBinaryReply(1, 1, [OTHER]), from.port, from.address), 300);
    });
    await new Promise((resolve) => server.bind(0, '127.0.0.1', resolve));
    port = server.address().port;
  });
  after(() => server.close());

  it('a script that only sends one position over UDP gets its reply', async () => {
    const result = await child(`
      import { SafeSkyNetworkClient } from ${JSON.stringify(ENTRY)};
      const client = new SafeSkyNetworkClient(${JSON.stringify(KEY)}, { udpAddress: { host: '127.0.0.1', port: ${port} } });
      const r = await client.sendPosition({ id: 'alive-1', latitude: 50.69, longitude: 4.39, altitude: 450,
        groundSpeed: 42, course: 270, aircraftType: 'MOTORPLANE', status: 'AIRBORNE' });
      console.log(JSON.stringify({ accepted: r.accepted, traffic: r.traffic.length }));
      client.close();
    `);
    assert.equal(result.code, 0, `the child exited with ${result.code}: ${result.stderr}`);
    assert.deepEqual(JSON.parse(result.stdout), { accepted: true, traffic: 1 });
  });

  it('an idle client does not keep the process alive', async () => {
    const result = await child(`
      import { SafeSkyNetworkClient } from ${JSON.stringify(ENTRY)};
      const client = new SafeSkyNetworkClient(${JSON.stringify(KEY)}, { udpAddress: { host: '127.0.0.1', port: ${port} } });
      await client.sendPosition({ id: 'idle-1', latitude: 50.69, longitude: 4.39, altitude: 450,
        groundSpeed: 42, course: 270, aircraftType: 'MOTORPLANE', status: 'AIRBORNE' });
      console.log('sent');
    `);
    assert.equal(result.code, 0, result.stderr);
    assert.equal(result.stdout, 'sent');
  });
});
