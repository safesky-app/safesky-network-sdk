#!/usr/bin/env node
// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 SafeSky SRL
//
// Release tool of the SafeSky Network API libraries. Node.js 18 or later, no dependencies.
// It runs from the private source repository (sdk/ folder) and from the public mirror (its root),
// so every path is relative to the folder that holds this tools/ folder.
//
//   node tools/release.mjs list                          every library, its version and its tag
//   node tools/release.mjs version <lib>                 the version of one library
//   node tools/release.mjs tag <lib>                     the tag of that version (swift: v<version>)
//   node tools/release.mjs check <lib> [--tag <tag>] [--docs <pages.json>] [--allow-unreleased]
//                                                        every version string agrees, the CHANGELOG
//                                                        has the entry, LICENSE and NOTICE are there;
//                                                        --allow-unreleased (ordinary CI) also accepts a
//                                                        CHANGELOG that opens with a filled Unreleased
//   node tools/release.mjs pending <lib>                 the version to release: printed only when the
//                                                        CHANGELOG opens with its entry, else nothing
//   node tools/release.mjs notes <lib> [<version>]       the CHANGELOG entry, for the GitHub release
//   node tools/release.mjs bump <lib> <version>          writes the version everywhere; the CHANGELOG's
//                                                        Unreleased becomes the version's entry (else a
//                                                        heading to fill in is added)
//   node tools/release.mjs mirror <lib> <target>         writes the public mirror tree of one release
//                                                        into <target> (a clone of the mirror; for swift,
//                                                        a clone of its own mirror, the package at its root)
//
// The release process is described in SafeSky-Network-API-Libraries-Release-SPEC-V1.md.

import { execFileSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');

// Every place a library writes its own version. The first source is the reference; all of them
// must agree. Each pattern has exactly one capture group: the version.
const LIBRARIES = {
  node: {
    name: 'Node.js',
    sources: [
      ['package.json', /"version": "([^"]+)"/],
      ['src/client.js', /export const VERSION = '([^']+)'/],
      ['test/client.test.js', /'safesky-network-node\/([^']+)'/],
    ],
  },
  python: {
    name: 'Python',
    sources: [
      ['pyproject.toml', /^version = "([^"]+)"/m],
      ['src/safesky_network/__init__.py', /__version__ = "([^"]+)"/],
      ['src/safesky_network/client.py', /USER_AGENT = "safesky-network-python\/([^"]+)"/],
      ['tests/test_client.py', /"safesky-network-python\/([^"]+)"/],
    ],
    // The sources keep the semantic version; the build writes its PEP 440 form in the metadata and
    // the file names (1.0.0-rc.1 becomes 1.0.0rc1). PEP 440 has alpha, beta and rc with a number only.
    prerelease: { pattern: /^-(alpha|beta|rc)\.(0|[1-9]\d*)$/, rule: 'alpha.N, beta.N or rc.N (PEP 440 has no other prerelease)' },
  },
  java: {
    name: 'Java',
    sources: [
      ['pom.xml', /<artifactId>safesky-network-java<\/artifactId>\s*<version>([^<]+)<\/version>/],
      ['src/main/java/app/safesky/network/SafeSkyNetworkClient.java', /String VERSION = "([^"]+)"/],
      ['src/test/java/app/safesky/network/ClientTest.java', /"safesky-network-java\/([^"]+)"/],
      ['README.md', /<artifactId>safesky-network-java<\/artifactId>\s*<version>([^<]+)<\/version>/],
      ['README.md', /app\.safesky:safesky-network-java:([^"]+)"/],
    ],
  },
  kotlin: {
    name: 'Kotlin',
    sources: [
      ['build.gradle.kts', /^version = "([^"]+)"/m],
      ['src/main/kotlin/app/safesky/network/Models.kt', /const val VERSION = "([^"]+)"/],
      ['src/test/kotlin/app/safesky/network/ClientTest.kt', /"safesky-network-kotlin\/([^"]+)"/],
      ['README.md', /app\.safesky:safesky-network-kotlin:([^"]+)"/],
      // The Android library (android/) takes its version from the root build; its install line must agree.
      ['README.md', /app\.safesky:safesky-network-android:([^"]+)"/],
    ],
  },
  swift: {
    name: 'Swift',
    // A Swift package must sit at the root of its repository, with plain v<version> tags: Swift has its own
    // mirror, safesky-app/safesky-network-swift, holding swift/ at its root and the shared test vectors.
    tag: (v) => `v${v}`,
    layout: 'root',
    sources: [
      ['Sources/SafeSkyNetwork/SafeSkyNetworkClient.swift', /safeSkyNetworkVersion = "([^"]+)"/],
      ['Tests/SafeSkyNetworkTests/ClientTests.swift', /"safesky-network-swift\/([^"]+)"/],
      ['README.md', /from: "([^"]+)"/],
      ['Package.swift', /^\/\/ SafeSkyNetwork (\S+)$/m],
      ['Package@swift-6.0.swift', /^\/\/ SafeSkyNetwork (\S+)$/m],
    ],
  },
  c: {
    name: 'C',
    sources: [
      ['include/safesky_network.h', /#define SSN_VERSION "([^"]+)"/],
      ['libssnet.pc.in', /^Version: (\S+)/m],
    ],
  },
  dart: {
    name: 'Dart',
    sources: [
      ['pubspec.yaml', /^version: (\S+)/m],
      ['lib/src/client.dart', /const String version = '([^']+)'/],
      ['test/client_test.dart', /'safesky-network-dart\/([^']+)'/],
    ],
  },
  csharp: {
    name: 'C#',
    sources: [
      ['src/SafeSky.Network/SafeSky.Network.csproj', /<Version>([^<]+)<\/Version>/],
      ['src/SafeSky.Network/SafeSkyNetworkClient.cs', /const string Version = "([^"]+)"/],
      ['tests/ClientTests.cs', /"safesky-network-csharp\/([^"]+)"/],
    ],
  },
  go: {
    name: 'Go',
    sources: [
      ['doc.go', /const Version = "([^"]+)"/],
      ['client_test.go', /"safesky-network-go\/([^"]+)"/],
    ],
  },
};

// What the public mirror holds besides the library folders. A library folder in the mirror is
// always the state of its last release; these shared paths follow every release.
const SHARED = ['README.md', 'LICENSE', 'NOTICE', 'test-vectors/', 'tools/', '.github/'];

const SEMVER = /^(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)(-[0-9A-Za-z.-]+)?$/;
const MONTHS = ['January', 'February', 'March', 'April', 'May', 'June', 'July', 'August',
  'September', 'October', 'November', 'December'];

class Failure extends Error {}

function library(id) {
  const lib = LIBRARIES[id];
  if (!lib) throw new Failure(`unknown library "${id}" (one of ${Object.keys(LIBRARIES).join(', ')})`);
  return { id, dir: path.join(ROOT, id), ...lib };
}

function read(file) {
  return fs.readFileSync(file, 'utf8');
}

function readVersions(lib) {
  return lib.sources.map(([file, pattern]) => {
    const full = path.join(lib.dir, file);
    if (!fs.existsSync(full)) throw new Failure(`${lib.id}: ${file} is missing`);
    const match = read(full).match(pattern);
    if (!match) throw new Failure(`${lib.id}: no version found in ${file} (${pattern})`);
    return { file, version: match[1] };
  });
}

function version(lib) {
  return readVersions(lib)[0].version;
}

function tagOf(lib, v) {
  return lib.tag ? lib.tag(v) : `${lib.id}/v${v}`;
}

// The CHANGELOG entry of a version: from its "## <version>, <date>" heading to the next heading.
function changelogEntry(lib, v) {
  const text = read(path.join(lib.dir, 'CHANGELOG.md'));
  const lines = text.split('\n');
  const start = lines.findIndex((l) => l.startsWith(`## ${v},`) || l === `## ${v}`);
  if (start < 0) return null;
  let end = lines.findIndex((l, i) => i > start && l.startsWith('## '));
  if (end < 0) end = lines.length;
  return { heading: lines[start], body: lines.slice(start + 1, end).join('\n').trim() };
}

function firstChangelogVersion(lib) {
  const match = read(path.join(lib.dir, 'CHANGELOG.md')).match(/^## ([^,\s]+)/m);
  return match ? match[1] : null;
}

// Work in progress: the CHANGELOG opens with "## Unreleased". Returns its body, or null.
function unreleasedEntry(lib) {
  const lines = read(path.join(lib.dir, 'CHANGELOG.md')).split('\n');
  const start = lines.findIndex((l) => l.startsWith('## '));
  if (start < 0 || lines[start].trim() !== '## Unreleased') return null;
  let end = lines.findIndex((l, i) => i > start && l.startsWith('## '));
  if (end < 0) end = lines.length;
  return lines.slice(start + 1, end).join('\n').trim();
}

function prereleaseAllowed(lib, v) {
  const pre = SEMVER.exec(v)?.[4];
  return !pre || !lib.prerelease || lib.prerelease.pattern.test(pre);
}

function check(lib, { tag, docs, allowUnreleased }) {
  const problems = [];
  const versions = readVersions(lib);
  const v = versions[0].version;

  if (!SEMVER.test(v)) problems.push(`version ${v} is not semantic (major.minor.patch)`);
  else if (!prereleaseAllowed(lib, v)) problems.push(`version ${v}: a ${lib.name} prerelease must be ${lib.prerelease.rule}`);
  for (const { file, version: other } of versions.slice(1)) {
    if (other !== v) problems.push(`${file} says ${other}, ${versions[0].file} says ${v}`);
  }

  const unreleased = allowUnreleased ? unreleasedEntry(lib) : null;
  const entry = changelogEntry(lib, v);
  if (unreleased !== null) {
    // Ordinary CI between two releases: the changes wait under Unreleased, the version is bumped at release.
    if (!unreleased || /^\*\s*$/m.test(unreleased)) problems.push('CHANGELOG.md entry Unreleased is empty');
  } else if (!entry) problems.push(`CHANGELOG.md has no "## ${v}, <date>" entry`);
  else {
    if (!/^## [^,]+, \d{1,2} [A-Z][a-z]+ \d{4}$/.test(entry.heading)) {
      problems.push(`CHANGELOG.md heading "${entry.heading}" is not "## ${v}, <day> <Month> <year>"`);
    }
    if (!entry.body || /^\*\s*$/m.test(entry.body)) problems.push(`CHANGELOG.md entry of ${v} is empty`);
  }
  const first = firstChangelogVersion(lib);
  if (unreleased === null && first && first !== v) problems.push(`CHANGELOG.md starts with ${first}, not ${v}`);

  const license = read(path.join(ROOT, 'LICENSE'));
  const notice = read(path.join(ROOT, 'NOTICE'));
  for (const [name, reference] of [['LICENSE', license], ['NOTICE', notice]]) {
    const file = path.join(lib.dir, name);
    if (!fs.existsSync(file)) problems.push(`${name} is missing`);
    else if (read(file) !== reference) problems.push(`${name} differs from the one at the root`);
  }

  if (tag !== undefined && tag !== tagOf(lib, v)) {
    problems.push(`tag ${tag} does not match the version: expected ${tagOf(lib, v)}`);
  }

  if (docs) {
    const pages = JSON.parse(read(docs));
    const found = [];
    (function walk(node) {
      if (Array.isArray(node)) node.forEach(walk);
      else if (node && typeof node === 'object') {
        if (node.slug === `libraries/${lib.id}`) found.push(node);
        Object.values(node).forEach(walk);
      }
    })(pages);
    if (found.length !== 1) problems.push(`${docs} has ${found.length} pages for libraries/${lib.id}`);
    else if (found[0].version !== v) problems.push(`${docs} says ${found[0].version} for libraries/${lib.id}`);
  }

  return { version: v, problems };
}

function today() {
  const d = new Date();
  return `${d.getUTCDate()} ${MONTHS[d.getUTCMonth()]} ${d.getUTCFullYear()}`;
}

function bump(lib, next) {
  if (!SEMVER.test(next)) throw new Failure(`${next} is not a semantic version`);
  if (!prereleaseAllowed(lib, next)) throw new Failure(`${next}: a ${lib.name} prerelease must be ${lib.prerelease.rule}`);
  const current = version(lib);
  const files = new Map();
  for (const [file, pattern] of lib.sources) {
    const full = path.join(lib.dir, file);
    const text = files.get(full) ?? read(full);
    files.set(full, text.replace(pattern, (whole, found) => whole.replace(found, next)));
  }
  for (const [full, text] of files) fs.writeFileSync(full, text);

  const changelog = path.join(lib.dir, 'CHANGELOG.md');
  if (!changelogEntry(lib, next) && unreleasedEntry(lib)) {
    // The changes written under Unreleased become the entry of this version.
    fs.writeFileSync(changelog, read(changelog).replace(/^## Unreleased[ \t]*$/m, `## ${next}, ${today()}`));
  } else if (!changelogEntry(lib, next)) {
    const text = read(changelog);
    const heading = `## ${next}, ${today()}\n\n* \n\n`;
    const at = text.search(/^## /m);
    fs.writeFileSync(changelog, at < 0 ? `${text.trimEnd()}\n\n${heading}` : text.slice(0, at) + heading + text.slice(at));
  }
  return current;
}

// Tracked files only: build output, dependencies and local files never reach the mirror.
function trackedFiles() {
  const out = execFileSync('git', ['ls-files', '-z', '--', '.'], { cwd: ROOT, encoding: 'utf8' });
  return out.split('\0').filter(Boolean);
}

// The files of a library with a mirror of its own (layout 'root'): its folder at the root of the mirror, the
// shared test vectors beside it, and its install test (tools/smoke-<lib>.sh), which its release workflow runs. Returns [source path, mirror path] pairs. The mirror holds nothing else.
function rootLayoutFiles(lib) {
  return trackedFiles()
    .filter((file) => file.startsWith(`${lib.id}/`) || file.startsWith('test-vectors/') || file === `tools/smoke-${lib.id}.sh`)
    .map((file) => [file, file.startsWith(`${lib.id}/`) ? file.slice(lib.id.length + 1) : file]);
}

function mirror(lib, target) {
  if (!fs.existsSync(path.join(target, '.git'))) throw new Failure(`${target} is not a git clone of the mirror`);
  if (lib.layout === 'root') {
    const pairs = rootLayoutFiles(lib);
    const keep = new Set(pairs.map(([, to]) => to));
    const existing = execFileSync('git', ['ls-files', '-z'], { cwd: target, encoding: 'utf8' }).split('\0').filter(Boolean);
    for (const file of existing) if (!keep.has(file)) fs.rmSync(path.join(target, file), { force: true });
    for (const [from, file] of pairs) {
      const to = path.join(target, file);
      fs.mkdirSync(path.dirname(to), { recursive: true });
      fs.copyFileSync(path.join(ROOT, from), to);
      fs.chmodSync(to, fs.statSync(path.join(ROOT, from)).mode);
    }
    return pairs.length;
  }
  const owned = [...SHARED, `${lib.id}/`];
  const inScope = (file) => owned.some((p) => (p.endsWith('/') ? file.startsWith(p) : file === p));

  const files = trackedFiles().filter(inScope);
  // Remove what the release no longer has, inside the paths this release owns.
  const existing = execFileSync('git', ['ls-files', '-z'], { cwd: target, encoding: 'utf8' })
    .split('\0').filter(Boolean).filter(inScope);
  const keep = new Set(files);
  for (const file of existing) if (!keep.has(file)) fs.rmSync(path.join(target, file), { force: true });
  for (const file of files) {
    const to = path.join(target, file);
    fs.mkdirSync(path.dirname(to), { recursive: true });
    fs.copyFileSync(path.join(ROOT, file), to);
    fs.chmodSync(to, fs.statSync(path.join(ROOT, file)).mode);
  }
  return files.length;
}

function main(argv) {
  const [command, id, ...rest] = argv;
  const option = (name) => {
    const i = rest.indexOf(name);
    return i < 0 ? undefined : rest[i + 1];
  };

  switch (command) {
    case 'list': {
      const rows = Object.keys(LIBRARIES).map((key) => {
        const lib = library(key);
        const v = version(lib);
        return { library: key, name: lib.name, version: v, tag: tagOf(lib, v) };
      });
      console.log(JSON.stringify(rows, null, 2));
      return 0;
    }
    case 'version':
      console.log(version(library(id)));
      return 0;
    case 'tag': {
      const lib = library(id);
      console.log(tagOf(lib, version(lib)));
      return 0;
    }
    case 'check': {
      const lib = library(id);
      const allowUnreleased = rest.includes('--allow-unreleased');
      const { version: v, problems } = check(lib, { tag: option('--tag'), docs: option('--docs'), allowUnreleased });
      if (problems.length) {
        console.error(`${lib.name} ${v}: not ready to release`);
        for (const p of problems) console.error(`  * ${p}`);
        return 1;
      }
      const wip = allowUnreleased && unreleasedEntry(lib) !== null;
      console.log(wip ? `${lib.name} ${v}: consistent, changes under Unreleased` : `${lib.name} ${v}: ready (${tagOf(lib, v)})`);
      return 0;
    }
    case 'pending': {
      // A release is asked for by bumping the version, which opens the CHANGELOG with its entry.
      const lib = library(id);
      const v = version(lib);
      if (firstChangelogVersion(lib) === v && changelogEntry(lib, v)) console.log(v);
      return 0;
    }
    case 'notes': {
      const lib = library(id);
      const v = rest[0] ?? version(lib);
      const entry = changelogEntry(lib, v);
      if (!entry) throw new Failure(`${lib.id}: CHANGELOG.md has no entry for ${v}`);
      console.log(`${entry.heading.replace(/^## /, `${lib.name} `)}\n\n${entry.body}\n`);
      return 0;
    }
    case 'bump': {
      const lib = library(id);
      const next = rest[0];
      if (!next) throw new Failure('give the new version: bump <lib> <version>');
      const previous = bump(lib, next);
      console.log(`${lib.name}: ${previous} -> ${next}. Write the CHANGELOG entry, then run: node tools/release.mjs check ${lib.id}`);
      return 0;
    }
    case 'mirror': {
      const lib = library(id);
      const target = rest[0];
      if (!target) throw new Failure('give the mirror clone: mirror <lib> <target>');
      const count = mirror(lib, path.resolve(target));
      console.log(`${lib.name} ${version(lib)}: ${count} files written to ${target}`);
      return 0;
    }
    default:
      console.error('usage: release.mjs list | version <lib> | tag <lib> | check <lib> [--tag <tag>] [--docs <pages.json>] | notes <lib> [<version>] | bump <lib> <version> | mirror <lib> <target>');
      return 2;
  }
}

try {
  process.exitCode = main(process.argv.slice(2));
} catch (error) {
  if (!(error instanceof Failure)) throw error;
  console.error(`release.mjs: ${error.message}`);
  process.exitCode = 1;
}
