'use strict';

const { setTimeout: delay } = require('node:timers/promises');

async function ensureServicePage(context, serviceUrl) {
  const pages = context.pages();
  if (pages.some(page => page.url() === serviceUrl)) return 'ready';
  // An auth redirect, saved recording, draft, or an unknown tab owns this
  // session. Only an empty window or a single built-in new tab is safe to use.
  if (pages.length && !(pages.length === 1 && ['chrome://newtab/', 'chrome://new-tab-page/'].includes(pages[0].url()))) {
    return 'occupied';
  }
  const page = pages[0] || await context.newPage();
  await page.goto(serviceUrl, { waitUntil: 'commit', timeout: 15000 });
  return 'opened';
}

async function afterRestore(serviceUrl) {
  const { chromium } = require('rebrowser-playwright-core');
  const cdp = 'http://127.0.0.1:9223';
  const deadline = Date.now() + 30000;
  let browser;
  while (!browser && Date.now() < deadline) {
    try { browser = await chromium.connectOverCDP(cdp, { timeout: 2000 }); }
    catch { await delay(250); }
  }
  if (!browser) throw Error('primary browser CDP unavailable');
  const [context] = browser.contexts();
  // Restored targets can attach or finish their first navigation after CDP opens.
  for (let attempt = 0; attempt < 20; attempt++) {
    if (context.pages().some(page => page.url() === serviceUrl)) return;
    await delay(250);
  }
  if (await ensureServicePage(context, serviceUrl) === 'occupied') {
    console.warn('wispr: restored primary browser has an occupied tab; leaving it untouched');
  }
}

module.exports = { ensureServicePage };

if (require.main === module) {
  // Exiting the helper detaches CDP while leaving the browser open.
  afterRestore(new URL(process.argv[2]).href).then(() => process.exit(0)).catch(() => {
    console.error('wispr: could not restore the primary service tab; existing pages preserved');
    process.exit(1);
  });
}
