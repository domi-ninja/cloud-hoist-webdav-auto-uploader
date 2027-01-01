import { Buffer } from 'node:buffer';
import { execFileSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { openAsBlob, readFileSync } from 'node:fs';
import { basename } from 'node:path';
import { parseEnv } from 'node:util';
import { validateReleaseIdentity } from './release-identity.mjs';

const app = JSON.parse(readFileSync('app.json', 'utf8')).expo;
const tooling = JSON.parse(readFileSync('package.json', 'utf8'));
const { apk, version, versionCode } = validateReleaseIdentity(app, tooling.version);
execFileSync('sh', ['scripts/android/release.sh', 'verify', apk], {
  stdio: 'inherit', env: { ...process.env, CLOUD_HOIST_CHANNEL: 'beta' },
});

const config = parseEnv(readFileSync('.env', 'utf8'));
const { NEXTCLOUD_WEBDAV_URL, NEXTCLOUD_USERNAME, NEXTCLOUD_PASSWORD, NEXTCLOUD_DIRECTORY } = config;
const root = new URL(NEXTCLOUD_WEBDAV_URL);
if (root.protocol !== 'https:' || root.username || root.password || root.search || root.hash ||
    !NEXTCLOUD_USERNAME || !NEXTCLOUD_PASSWORD || NEXTCLOUD_DIRECTORY !== 'beta_apps') {
  throw new Error('Check the Nextcloud WebDAV account and beta_apps directory in .env.');
}
const authorization = 'Basic ' + Buffer.from(`${NEXTCLOUD_USERNAME}:${NEXTCLOUD_PASSWORD}`).toString('base64');
const project = 'beta_apps/cloud-hoist-webdav-auto-uploader';
const folder = project + '/Android';
const latest = folder + '/cloud-hoist-latest.json';

async function dav(method, path, body, headers = {}, allowed = []) {
  const response = await fetch(root.href.replace(/\/?$/, '/') + path, {
    method, body, headers: { authorization, ...headers },
    redirect: 'error', signal: AbortSignal.timeout(600_000),
  });
  if (!response.ok && !allowed.includes(response.status)) {
    throw new Error(`${method} ${path} returned HTTP ${response.status}`);
  }
  if (method !== 'GET' || !response.ok) await response.body?.cancel();
  return response;
}

async function digest(stream) {
  const hash = createHash('sha256');
  for await (const chunk of stream) hash.update(chunk);
  return hash.digest('hex');
}

async function publish(path, blob, expected, condition) {
  if (condition || (await dav('HEAD', path, undefined, {}, [404])).status === 404) {
    await dav('PUT', path, blob, condition ?? { 'If-None-Match': '*' });
  }
  if (await digest((await dav('GET', path)).body) !== expected) {
    throw new Error(`Downloaded bytes differ for ${path}. Check the release before retrying.`);
  }
  console.log('Verified', path, expected);
}

const file = await openAsBlob(apk, { type: 'application/vnd.android.package-archive' });
const filename = basename(apk);
const sha256 = await digest(file.stream());
const metadata = {
  schemaVersion: 1, package: app.android.package, version, versionCode, filename, sha256, size: file.size,
};

for (const path of [project, folder]) {
  if ((await dav('PROPFIND', path, undefined, { Depth: '0' }, [404])).status === 404) {
    await dav('MKCOL', path);
  }
}

// Only advance the manifest we inspected, and only after verifying both downloads.
const current = await dav('GET', latest, undefined, {}, [404]);
let condition = { 'If-None-Match': '*' };
if (current.ok) {
  const etag = current.headers.get('etag');
  const previous = await current.json();
  if (!etag || previous.package !== metadata.package || !Number.isInteger(previous.versionCode) ||
      previous.versionCode > versionCode || (previous.versionCode === versionCode && previous.sha256 !== sha256)) {
    throw new Error('Refusing to replace conflicting or newer Nextcloud release metadata.');
  }
  condition = previous.versionCode === versionCode ? undefined : { 'If-Match': etag };
}
await publish(folder + '/' + filename, file, sha256);
const checksum = new Blob([`${sha256}  ${filename}\n`], { type: 'text/plain' });
await publish(folder + '/' + filename + '.sha256', checksum, await digest(checksum.stream()));
const manifest = new Blob([JSON.stringify(metadata, null, 2) + '\n'], { type: 'application/json' });
await publish(latest, manifest, await digest(manifest.stream()), condition);
console.log(`${root.origin}/apps/files/?dir=/${folder}`);
