#!/usr/bin/env bun
// Uploads and publishes releases on a Pneumatic server, replaces their notes,
// and sets the project's install steps. Self-contained: keep a copy in the
// project's repository and run it with `bun pneumatic.ts`.
//
//   PNEUMATIC_URL=https://pneumatic.example.com PNEUMATIC_TOKEN=pn_...
//
//   bun pneumatic.ts publish 1.2.0 dist/* [--notes notes.md]
//     Makes the 1.2.0 draft hold exactly these files, then publishes it.
//
//   bun pneumatic.ts upload 1.2.0 dist/linux/*
//     Adds files to the 1.2.0 draft without publishing, for builds that run as
//     separate jobs. A last job then runs `publish 1.2.0 [--notes notes.md]`
//     with no files, which publishes the draft as it is.
//
//   bun pneumatic.ts notes 1.2.0 notes.md
//     Replaces the release notes of the published 1.2.0. Its files stay as
//     they are.
//
//   bun pneumatic.ts install-steps steps.md
//     Sets the Markdown the project's page shows under Install for every
//     version. An empty file hides the section.
//
// Rerunning a command resumes it: files the server already holds with the same
// size and SHA-256 are skipped.
//
// When the server hands out a newer pneumatic.ts than this copy, every run says
// so. This copy never updates itself.

import { basename } from 'node:path';

// Raised with every change to what this file does, so the server can tell
// copies that are behind. A change to comments or formatting alone keeps it.
const CLI_VERSION = 2;

const USAGE =
  'usage: pneumatic publish <version> [files...] [--notes <file>]\n       pneumatic upload <version> <files...>\n       pneumatic notes <version> <file>\n       pneumatic install-steps <file>';

function die(message: string): never {
  console.error(`pneumatic: ${message}`);
  process.exit(1);
}

const [command, version, ...rest] = process.argv.slice(2);
const COMMANDS = ['publish', 'upload', 'notes', 'install-steps'];
if (!command || !COMMANDS.includes(command) || !version) die(USAGE);

let notesPath: string | undefined;
const paths: string[] = [];
for (let i = 0; i < rest.length; i++) {
  if (rest[i] === '--notes' && command === 'publish') notesPath = rest[++i] ?? die('--notes needs a file');
  else paths.push(rest[i]!);
}
if (command === 'upload' && paths.length === 0) die('no files to upload');

const server = (process.env.PNEUMATIC_URL ?? die('PNEUMATIC_URL is not set')).replace(/\/+$/, '');
const token = process.env.PNEUMATIC_TOKEN ?? die('PNEUMATIC_TOKEN is not set');
const headers = { authorization: `Bearer ${token}`, 'user-agent': `pneumatic-cli/${CLI_VERSION}` };
const releaseUrl = `${server}/api/releases/${encodeURIComponent(version)}`;

let warned = false;
function warnIfBehind(res: Response) {
  const newest = Number(res.headers.get('pneumatic-cli-version'));
  if (warned || !(newest > CLI_VERSION)) return;
  warned = true;
  console.error(
    `pneumatic: this copy of pneumatic.ts is version ${CLI_VERSION}, and the server has version ${newest}. Replace it with ${server}/cli/pneumatic.ts`,
  );
}

async function call(url: string, init: RequestInit = {}): Promise<any> {
  const res = await fetch(url, { ...init, headers: { ...headers, ...(init.headers ?? {}) } });
  warnIfBehind(res);
  const body: any = await res.json().catch(() => ({}));
  if (!res.ok) die(body.error ?? `${init.method ?? 'GET'} ${url} answered ${res.status}`);
  return body;
}

async function sha256(path: string): Promise<string> {
  const hasher = new Bun.CryptoHasher('sha256');
  for await (const chunk of Bun.file(path).stream()) hasher.update(chunk);
  return hasher.digest('hex');
}

// install-steps takes the file where the others take a version.
if (command === 'install-steps') {
  if (rest.length !== 0) die(USAGE);
  const file = Bun.file(version);
  if (!(await file.exists())) die(`${version} does not exist`);
  await call(`${server}/api/project/install-steps`, {
    method: 'PUT',
    body: JSON.stringify({ install_steps: await file.text() }),
    headers: { 'content-type': 'application/json' },
  });
  console.log('updated the install steps');
  process.exit(0);
}

if (command === 'notes') {
  if (paths.length !== 1) die(USAGE);
  const file = Bun.file(paths[0]!);
  if (!(await file.exists())) die(`${paths[0]} does not exist`);
  await call(`${releaseUrl}/notes`, {
    method: 'PUT',
    body: JSON.stringify({ notes: await file.text() }),
    headers: { 'content-type': 'application/json' },
  });
  console.log(`updated the notes of ${version}`);
  process.exit(0);
}

const local = new Map<string, string>();
for (const path of paths) {
  const name = basename(path);
  if (local.has(name)) die(`two files are named ${name}`);
  if (!(await Bun.file(path).exists())) die(`${path} does not exist`);
  local.set(name, path);
}

const status = await call(releaseUrl);
if (status.status === 'published' || status.status === 'withdrawn') die(`${version} is already ${status.status}`);
const remote = new Map<string, { size: number; sha256: string }>(status.files.map((f: any) => [f.name, f]));

// Publishing a list of files means publishing exactly those, so files left in
// the draft by an earlier run are removed.
if (command === 'publish' && local.size > 0) {
  for (const name of remote.keys()) {
    if (!local.has(name)) {
      await call(`${releaseUrl}/files/${encodeURIComponent(name)}`, { method: 'DELETE' });
      console.log(`removed ${name} from the draft`);
    }
  }
}

for (const [name, path] of local) {
  const file = Bun.file(path);
  const have = remote.get(name);
  if (have && have.size === file.size && have.sha256 === (await sha256(path))) {
    console.log(`${name} is already uploaded`);
    continue;
  }
  console.log(`uploading ${name} (${(file.size / 1048576).toFixed(1)} MB)`);
  await call(`${releaseUrl}/files/${encodeURIComponent(name)}`, {
    method: 'PUT',
    body: file,
    headers: { 'content-length': String(file.size), 'content-type': 'application/octet-stream' },
  });
}

if (command === 'publish') {
  const notes = notesPath ? await Bun.file(notesPath).text() : '';
  await call(`${releaseUrl}/publish`, {
    method: 'POST',
    body: JSON.stringify({ notes }),
    headers: { 'content-type': 'application/json' },
  });
  console.log(`published ${version}`);
} else {
  console.log(`uploaded to the ${version} draft`);
}
