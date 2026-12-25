// Keep installed and queued Chrome extensions intact when the browser keeps old versions.
import { createHash } from 'node:crypto';
import { lstatSync, readFileSync, readdirSync, readlinkSync, realpathSync, rmSync } from 'node:fs';
import { homedir, hostname } from 'node:os';
import path from 'node:path';
import { pathToFileURL } from 'node:url';

const blockers = ['gighmmpiobklfepjocnamgkkbiglidom', 'cfhdojbkjhnklbpkdaibdccddilifddb'];
const grace = 48 * 60 * 60 * 1000;
const directoryPattern = /^(\d+(?:\.\d+){0,3})_\d+$/;
const json = file => JSON.parse(readFileSync(file, 'utf8'));
class CheckFailure extends Error {}

function compareVersions(a, b) {
  const left = a.split('.').map(Number);
  const right = b.split('.').map(Number);
  for (let i = 0; i < 4; i++) {
    const difference = (left[i] || 0) - (right[i] || 0);
    if (difference) return difference;
  }
  return 0;
}

function diskVersions(directory, id) {
  if (realpathSync(directory) !== directory) throw new CheckFailure('indirect extension path');
  const versions = new Map();
  for (const item of readdirSync(directory, { withFileTypes: true })) {
    const match = directoryPattern.exec(item.name);
    if (!match || !item.isDirectory()) continue;
    const folder = path.join(directory, item.name);
    const file = path.join(folder, 'manifest.json');
    const stat = lstatSync(folder);
    const manifestStat = lstatSync(file);
    if (!manifestStat.isFile()) throw new CheckFailure('indirect manifest');
    const manifest = json(file);
    const digest = createHash('sha256').update(Buffer.from(manifest.key || '', 'base64')).digest('hex');
    const manifestId = [...digest.slice(0, 32)].map(c => 'abcdefghijklmnop'[parseInt(c, 16)]).join('');
    if (manifest.version !== match[1] || manifestId !== id) throw new CheckFailure('unverified on-disk manifest');
    versions.set(item.name, {
      version: manifest.version,
      identity: [stat.dev, stat.ino, stat.ctimeMs, manifestStat.ino, manifestStat.ctimeMs].join(':'),
      modified: Math.max(stat.ctimeMs, stat.mtimeMs, manifestStat.ctimeMs, manifestStat.mtimeMs),
    });
  }
  return versions;
}

function readState(profile, id, live, now) {
  const base = path.join(profile, 'Default');
  const directory = path.join(base, 'Extensions', id);
  const versions = diskVersions(directory, id);
  const liveFolders = [...versions.values()].filter(entry => entry.version === live);
  if (liveFolders.length !== 1) throw new CheckFailure('running version has no unique on-disk match');

  const protectedVersions = new Set([live]);
  const selected = new Set();
  const pending = new Set();
  const documents = ['Preferences', 'Secure Preferences'].map(name => {
    const file = path.join(base, name);
    if (!lstatSync(file).isFile()) throw new CheckFailure('indirect preferences');
    return json(file);
  });
  for (const prefs of documents) {
    const settings = prefs.extensions?.settings?.[id];
    if (!settings) continue;
    const remember = (entry, set) => {
      const name = path.basename(entry.path);
      const location = path.resolve(base, 'Extensions', entry.path);
      const installed = versions.get(name);
      if (location !== path.join(directory, name) || !installed || installed.version !== entry.manifest.version)
        throw new CheckFailure('unresolved saved or staged version');
      set.add(installed.version);
      protectedVersions.add(installed.version);
    };
    remember(settings, selected);
    if (Object.hasOwn(settings, 'idle_install_info')) remember(settings.idle_install_info, pending);
  }
  if (selected.size !== 1 || !selected.has(live) || pending.size > 1)
    throw new CheckFailure('ambiguous live and saved versions');
  const pendingVersion = [...pending][0];
  const ceiling = pendingVersion && compareVersions(pendingVersion, live) > 0 ? pendingVersion : live;
  const allPrefs = JSON.stringify(documents);
  const ownSettings = JSON.stringify(documents.map(p => p.extensions?.settings?.[id]));
  const eligible = new Map();
  for (const [name, entry] of versions) {
    // Additional path references cover nested fields in both settings files.
    if (protectedVersions.has(entry.version) || allPrefs.includes(id + '/' + name) ||
        ownSettings.includes(JSON.stringify(name)) || ownSettings.includes(JSON.stringify(entry.version))) continue;
    if (compareVersions(entry.version, ceiling) >= 0 || now - entry.modified < grace) continue;
    eligible.set(name, entry.identity);
  }
  return { eligible, directory };
}

export async function sweepExtension({ profile, id, readLive, apply = false, now = Date.now() }) {
  if (!blockers.includes(id)) throw new CheckFailure('outside authorized extension scope');
  const live = await readLive();
  const first = readState(profile, id, live, now);
  const removed = [];
  if (apply) {
    for (const [name, identity] of first.eligible) {
      if (await readLive() !== live) throw new CheckFailure('running extension changed');
      const check = readState(profile, id, live, now);
      if (check.eligible.get(name) !== identity) continue;
      rmSync(path.join(check.directory, name), { recursive: true });
      removed.push(name);
      console.log('removed', profile.split('/').slice(-2).join('/'), id, name);
    }
  }
  return { eligible: [...first.eligible.keys()], removed };
}

async function withCdp(url, origin, fn) {
  const endpoint = new URL(url);
  if (endpoint.protocol !== 'ws:' || endpoint.host !== origin) throw new CheckFailure('unexpected debugger endpoint');
  const socket = new WebSocket(endpoint);
  let nextId = 0;
  const requests = new Map();
  const signal = AbortSignal.timeout(4000);
  const closed = new Promise((_, reject) => {
    signal.onabort = () => reject(new CheckFailure('debugger timeout'));
    socket.onerror = socket.onclose = () => reject(new CheckFailure('debugger disconnected'));
  });
  const opened = new Promise(resolve => { socket.onopen = resolve; });
  socket.onmessage = event => {
    const message = JSON.parse(event.data);
    const request = requests.get(message.id);
    if (!request) return;
    requests.delete(message.id);
    if (message.error) request.reject(new CheckFailure('debugger request failed'));
    else request.resolve(message.result);
  };
  const send = (method, params, sessionId) => Promise.race([closed, new Promise((resolve, reject) => {
    const id = ++nextId;
    requests.set(id, { resolve, reject });
    socket.send(JSON.stringify({ id, method, params, sessionId }));
  })]);
  try {
    await Promise.race([opened, closed]);
    return await fn(send);
  } finally { socket.close(); }
}

async function runningVersion(profile, port, id) {
  const lock = readlinkSync(path.join(profile, 'SingletonLock'));
  const prefix = hostname() + '-';
  const pid = lock.slice(prefix.length);
  if (!lock.startsWith(prefix) || !/^\d+$/.test(pid)) throw new CheckFailure('unverified browser owner');
  // Chromium may rewrite its process title as a single space-delimited argv entry.
  const args = readFileSync('/proc/' + pid + '/cmdline', 'utf8').split(/[\0\s]+/);
  if (!args.includes('--user-data-dir=' + profile) || !args.includes('--remote-debugging-port=' + port))
    throw new CheckFailure('unexpected browser profile or debugging port');

  const origin = '127.0.0.1:' + port;
  async function browserJson(endpoint) {
    const response = await fetch('http://' + origin + '/json/' + endpoint, { redirect: 'error', signal: AbortSignal.timeout(3000) });
    if (!response.ok) throw new CheckFailure('unavailable browser');
    return response.json();
  }
  const workers = (await browserJson('list')).filter(target => target.type === 'service_worker' &&
    target.url.startsWith('chrome-extension://' + id + '/'));
  if (workers.length > 1) throw new CheckFailure('multiple live workers');
  if (workers.length) {
    return withCdp(workers[0].webSocketDebuggerUrl, origin, async send => {
      const reply = await send('Runtime.evaluate', {
        expression: '({id: chrome.runtime.id, version: chrome.runtime.getManifest().version})', returnByValue: true,
      });
      const value = reply.result?.value;
      if (value?.id !== id || typeof value.version !== 'string') throw new CheckFailure('unknown live version');
      return value.version;
    });
  }

  // A sleeping worker is normal. Query Chromium's live extension registry in a
  // hidden diagnostic target. It has no tab-strip entry and dies with this CDP connection.
  const browser = await browserJson('version');
  return withCdp(browser.webSocketDebuggerUrl, origin, async send => {
    const { targetId } = await send('Target.createTarget', { url: 'chrome://extensions-internals', background: true, hidden: true });
    try {
      const { sessionId } = await send('Target.attachToTarget', { targetId, flatten: true });
      const expression = `(() => {
        try {
          const matches = JSON.parse(document.body.innerText).filter(row => row.id === ${JSON.stringify(id)});
          if (matches.length === 1) return {version: matches[0].version, path: matches[0].path};
        } catch { /* The registry page may still be loading. */ }
      })()`;
      for (let attempt = 0; attempt < 10; attempt++) {
        const { result } = await send('Runtime.evaluate', { expression, returnByValue: true }, sessionId);
        const entry = result?.value;
        if (entry) {
          const directory = path.dirname(entry.path);
          if (directory !== path.join(profile, 'Default', 'Extensions', id) ||
              directoryPattern.exec(path.basename(entry.path))?.[1] !== entry.version)
            throw new CheckFailure('unverified live registry path');
          return entry.version;
        }
        await new Promise(resolve => setTimeout(resolve, 100));
      }
      throw new CheckFailure('unavailable live registry record');
    } finally { await send('Target.closeTarget', { targetId }); }
  });
}

async function main() {
  const args = process.argv.slice(2);
  if (args.length > 1 || (args.length && !['--apply', '--dry-run'].includes(args[0]))) throw new CheckFailure('use --dry-run or --apply');
  const apply = args[0] === '--apply';
  const root = path.join(homedir(), '.wispr', 'profiles');
  let checked = 0, skipped = 0, eligible = 0, removed = 0;
  for (let lane = 0; lane <= 7; lane++) {
    const label = lane ? 'lanes/' + lane : 'service';
    const profile = path.join(root, label);
    for (const id of blockers) {
      try {
        const result = await sweepExtension({ profile, id, apply, readLive: () => runningVersion(profile, 9223 + lane, id) });
        checked++;
        eligible += result.eligible.length;
        removed += result.removed.length;
        if (!apply && result.eligible.length) console.log(label, id, 'eligible', result.eligible.join(', '));
      } catch (error) {
        skipped++;
        console.warn('skipped', label, id, error instanceof CheckFailure ? error.message : error.code || error.name);
      }
    }
  }
  console.log('mode=%s checked=%d skipped=%d eligible=%d removed=%d', apply ? 'apply' : 'dry-run', checked, skipped, eligible, removed);
  if (skipped) process.exitCode = 1;
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) await main();
