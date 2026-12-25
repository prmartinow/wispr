'use strict';

const { test } = require('node:test');
const assert = require('node:assert/strict');
const { ensureServicePage } = require('./restore-service-page');
const home = 'https://service.test/';

function contextWith(...urls) {
  const pages = urls.map(url => ({ url: () => url, goto: async next => { url = next; } }));
  return {
    pages: () => pages,
    newPage: async () => {
      const page = contextWith('about:blank').pages()[0];
      pages.push(page);
      return page;
    },
  };
}

test('a closed home tab present only in history is reopened in the live new tab', async () => {
  const ctx = contextWith('chrome://newtab/');
  const original = ctx.pages()[0];
  assert.equal(await ensureServicePage(ctx, home), 'opened');
  assert.equal(await ensureServicePage(ctx, home), 'ready');
  assert.deepEqual(ctx.pages(), [original]);
  assert.equal(original.url(), home);
});

test('an empty restored window gets one service page', async () => {
  const ctx = contextWith();
  assert.equal(await ensureServicePage(ctx, home), 'opened');
  assert.equal(await ensureServicePage(ctx, home), 'ready');
  assert.equal(ctx.pages().length, 1);
});

test('existing service views, authentication, and unknown targets survive repeated startup', async () => {
  for (const urls of [[home + 'settings'], [home + 'recordings'], ['https://auth.example.test/login'],
                     ['https://work.example.test/draft'], ['about:blank'], ['chrome://newtab/', home + 'login']]) {
    const ctx = contextWith(...urls);
    for (let i = 0; i < 2; i++) assert.equal(await ensureServicePage(ctx, home), 'occupied');
    assert.deepEqual(ctx.pages().map(page => page.url()), urls);
  }
});
