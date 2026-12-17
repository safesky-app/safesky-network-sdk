#!/usr/bin/env node
// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 SafeSky SRL
//
// Installs the packed Node.js library in an empty project, the way a developer does, and checks
// that it imports, reports its version, and that its TypeScript declarations compile.
//
//   node tools/smoke-node.mjs <package.tgz> [--tsc <path to tsc>]
//
// Without --tsc, TypeScript is installed in the empty project (needs the npm registry).

import { execFileSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';

const [tarball, flag, tscArg] = process.argv.slice(2);
if (!tarball || !fs.existsSync(tarball)) {
  console.error('usage: smoke-node.mjs <package.tgz> [--tsc <path to tsc>]');
  process.exit(2);
}

const app = fs.mkdtempSync(path.join(os.tmpdir(), 'safesky-network-smoke-'));
const run = (cmd, args) => execFileSync(cmd, args, { cwd: app, stdio: ['ignore', 'pipe', 'inherit'], encoding: 'utf8' });

fs.writeFileSync(path.join(app, 'package.json'), JSON.stringify({ name: 'smoke', private: true, type: 'module' }));
run('npm', ['install', '--no-audit', '--no-fund', path.resolve(tarball)]);

const installed = JSON.parse(fs.readFileSync(path.join(app, 'node_modules/@safesky/network/package.json'), 'utf8'));
for (const file of ['LICENSE', 'NOTICE', 'README.md', 'CHANGELOG.md', 'index.d.ts']) {
  if (!fs.existsSync(path.join(app, 'node_modules/@safesky/network', file))) throw new Error(`${file} missing from the package`);
}

fs.writeFileSync(path.join(app, 'smoke.mjs'), `
import { SafeSkyNetworkClient, VERSION, USER_AGENT, LinkState } from '@safesky/network';
if (VERSION !== ${JSON.stringify(installed.version)}) throw new Error('VERSION ' + VERSION);
if (USER_AGENT !== 'safesky-network-node/' + VERSION) throw new Error('USER_AGENT ' + USER_AGENT);
if (!LinkState || typeof LinkState !== 'object') throw new Error('LinkState missing');
const client = new SafeSkyNetworkClient('ssn_test_unittest0000000000000000000000000000000000');
if (typeof client.sendPosition !== 'function' || typeof client.getTraffic !== 'function') throw new Error('calls missing');
await client.close();
console.log('import ok: ' + USER_AGENT);
`);
process.stdout.write(run('node', ['smoke.mjs']));

fs.writeFileSync(path.join(app, 'smoke.ts'), `
import { SafeSkyNetworkClient, type Position } from '@safesky/network';
const client = new SafeSkyNetworkClient('ssn_test_x');
const position: Position = {
  id: 'smoke', latitude: 50.69, longitude: 4.39, altitude: 450, groundSpeed: 42, course: 90, aircraftType: 'MOTORPLANE',
};
export const sent = client.sendPosition(position);
`);
let tsc = flag === '--tsc' ? tscArg : null;
if (!tsc) {
  run('npm', ['install', '--no-audit', '--no-fund', '--save-dev', 'typescript@5']);
  tsc = path.join(app, 'node_modules/.bin/tsc');
}
run(tsc, ['--noEmit', '--strict', '--module', 'nodenext', '--moduleResolution', 'nodenext', '--target', 'es2022', 'smoke.ts']);
console.log(`types ok: ${installed.name} ${installed.version}`);
fs.rmSync(app, { recursive: true, force: true });
