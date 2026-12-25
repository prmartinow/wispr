import assert from 'node:assert/strict';
import { mkdtemp, mkdir, readFile, readdir, rm, symlink, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';

import { sweepExtension } from './prune-blocker-versions.mjs';

const id = 'gighmmpiobklfepjocnamgkkbiglidom';
// AdBlock's public manifest key identifies the fixture as the real extension.
const key = 'MIGfMA0GCSqGSIb3DQEBAQUAA4GNADCBiQKBgQDZWWNkerYNFB0SIg87WwcrcniMYkCqxLz4OB3CLNoogUUsHN+Rk9vRB7o3Jjc4shlz2LBvAbtPbrGkU+NK9Hc3ubVydzpnoRDEl1RKz3GhqKFkECvTyAxrsKainXH+4Ni2+K7bg1U0tLoQMPJ9f3ieYLIwXeHh9+lYXQi6soq0pwIDAQAB';
const liveVersion = '6.50.0';

function manifest(version) {
  return { manifest_version: 3, name: 'AdBlock', version, key };
}

function installRecord(version) {
  return { path: id + '/' + version + '_0', manifest: manifest(version), location: 1 };
}

async function fixture(t, versions, pending) {
  const tmp = await mkdtemp(join(tmpdir(), 'wispr-prune-test-'));
  t.after(() => rm(tmp, { recursive: true, force: true }));
  const profile = join(tmp, 'profile');
  const base = join(profile, 'Default');
  const extensions = join(base, 'Extensions', id);
  const add = async (version) => {
    const dir = join(extensions, version + '_0');
    await mkdir(dir, { recursive: true });
    await writeFile(join(dir, 'manifest.json'), JSON.stringify(manifest(version)));
  };
  for (const version of versions) await add(version);

  const preferences = join(base, 'Preferences');
  const secure = join(base, 'Secure Preferences');
  const setPending = async (version) => {
    const active = installRecord(liveVersion);
    if (version) active.idle_install_info = installRecord(version);
    await writeFile(preferences, JSON.stringify({ extensions: { settings: { [id]: active } } }));
  };
  await setPending(pending);
  await writeFile(secure, '{}');

  const now = Date.now() + 8 * 24 * 60 * 60 * 1000;
  const sweep = (options = {}) => sweepExtension({
    profile, id, now, readLive: async () => liveVersion, ...options,
  });
  return { tmp, extensions, preferences, secure, setPending, add, sweep };
}

async function verifyPreserved(f, action, names) {
  // Skipping a profile with an unsafe state may be reported as a refusal.
  await action().catch(() => {});
  const remaining = await readdir(f.extensions);
  for (const name of names) assert.ok(remaining.includes(name), name + ' must be preserved');
}

test('dry run and successive updates keep active, staged, referenced and future directories', async (t) => {
  const f = await fixture(t, ['6.9.0', liveVersion, '6.51.0', '6.52.0', '6.53.0', '6.54.0'], '6.53.0');
  const saved = JSON.parse(await readFile(f.preferences, 'utf8'));
  saved.extensions.settings[id].extra_reference = { path: id + '/6.52.0_0' };
  await writeFile(f.preferences, JSON.stringify(saved));
  const before = (await readdir(f.extensions)).sort();

  const preview = await f.sweep();
  assert.deepEqual([...preview.eligible].sort(), ['6.51.0_0', '6.9.0_0']);
  assert.deepEqual(preview.removed, []);
  assert.deepEqual((await readdir(f.extensions)).sort(), before);
  const applied = await f.sweep({ apply: true });
  assert.deepEqual([...applied.removed].sort(), ['6.51.0_0', '6.9.0_0']);
  assert.deepEqual((await readdir(f.extensions)).sort(), ['6.50.0_0', '6.52.0_0', '6.53.0_0', '6.54.0_0']);

  await f.add('6.55.0');
  await f.setPending('6.55.0');
  const next = await f.sweep({ apply: true });
  assert.deepEqual([...next.removed].sort(), ['6.52.0_0', '6.53.0_0', '6.54.0_0']);
  assert.deepEqual((await readdir(f.extensions)).sort(), ['6.50.0_0', '6.55.0_0']);
  assert.deepEqual((await f.sweep({ apply: true })).removed, []);
});

test('a worker that switches to a candidate between scans protects it', async (t) => {
  const f = await fixture(t, [liveVersion, '6.51.0', '6.52.0'], '6.52.0');
  let reads = 0;
  await verifyPreserved(f, () => f.sweep({
    apply: true, readLive: async () => ++reads === 1 ? liveVersion : '6.51.0',
  }), ['6.51.0_0']);
  assert.ok(reads >= 2);
});

test('a newly staged candidate during revalidation survives', async (t) => {
  const f = await fixture(t, [liveVersion, '6.51.0', '6.52.0'], '6.52.0');
  let reads = 0;
  await verifyPreserved(f, () => f.sweep({
    apply: true, readLive: async () => {
      if (++reads === 2) await f.setPending('6.51.0');
      return liveVersion;
    },
  }), ['6.51.0_0']);
  assert.ok(reads >= 2);
});

test('recent directories and future versions without a newer recorded update survive', async (t) => {
  const f = await fixture(t, ['6.49.0', liveVersion, '6.51.0']);
  assert.deepEqual((await f.sweep({ apply: true, now: Date.now() })).removed, []);
  assert.deepEqual((await readdir(f.extensions)).sort(), ['6.49.0_0', '6.50.0_0', '6.51.0_0']);
  assert.deepEqual((await f.sweep({ apply: true })).removed, ['6.49.0_0']);
  assert.deepEqual((await readdir(f.extensions)).sort(), ['6.50.0_0', '6.51.0_0']);
});

test('a missing or unreadable preferences file leaves the candidate intact', async (t) => {
  for (const name of ['preferences', 'secure']) {
    const f = await fixture(t, ['6.49.0', liveVersion]);
    await writeFile(f[name], '{incomplete');
    await verifyPreserved(f, () => f.sweep({ apply: true }), ['6.49.0_0']);
    await rm(f[name]);
    await verifyPreserved(f, () => f.sweep({ apply: true }), ['6.49.0_0']);
  }
});

test('an extra path in Secure Preferences is retained', async (t) => {
  const f = await fixture(t, ['6.48.0', '6.49.0', liveVersion]);
  const protectedPath = join(f.extensions, '6.49.0_0');
  await writeFile(f.secure, JSON.stringify({ extra: { retained: { path: protectedPath } } }));
  assert.deepEqual((await f.sweep({ apply: true })).removed, ['6.48.0_0']);
  assert.deepEqual((await readdir(f.extensions)).sort(), ['6.49.0_0', '6.50.0_0']);
});

test('an unknown runtime version or unresolved staged path leaves the candidate intact', async (t) => {
  const f = await fixture(t, ['6.49.0', liveVersion]);
  await verifyPreserved(f, () => f.sweep({ apply: true, readLive: async () => undefined }), ['6.49.0_0']);
  await f.setPending('6.51.0');
  await verifyPreserved(f, () => f.sweep({ apply: true }), ['6.49.0_0']);
});

test('a directory with a mismatched manifest survives', async (t) => {
  const f = await fixture(t, ['6.48.0', liveVersion]);
  const mismatch = join(f.extensions, '6.48.0_0', 'manifest.json');
  await writeFile(mismatch, JSON.stringify(manifest('6.47.0')));
  await verifyPreserved(f, () => f.sweep({ apply: true }), ['6.48.0_0']);
});

test('an external symlink is preserved during a sweep', async (t) => {
  const f = await fixture(t, ['6.48.0', liveVersion]);
  const outside = join(f.tmp, 'untouched');
  await mkdir(outside);
  await writeFile(join(outside, 'manifest.json'), JSON.stringify(manifest('6.49.0')));
  await symlink(outside, join(f.extensions, '6.49.0_0'));
  assert.deepEqual((await f.sweep({ apply: true })).removed, ['6.48.0_0']);
  assert.deepEqual((await readdir(f.extensions)).sort(), ['6.49.0_0', '6.50.0_0']);
  assert.equal(JSON.parse(await readFile(join(outside, 'manifest.json'), 'utf8')).version, '6.49.0');
});
