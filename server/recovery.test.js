'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');

process.env.DICTATION_SERVICE_URL = 'https://service.example.test/';
const dictate = require('./dictate');
const {
  blockerLabel,
  blockingModalState,
  dismissBlockingModal,
  normalizeServicePages,
  UNSAFE_DISMISS_RE,
  SAFE_DISMISS_EXACT_RE,
  MAIN_PAGE_OWNER,
  tryAcquire,
  release,
} = dictate._internal;

async function withMainLane(fn) {
  assert.equal(tryAcquire(), true);
  try { return await fn(); } finally { release(); }
}

test('blockerLabel produces semantic non-sensitive descriptions', () => {
  assert.equal(blockerLabel({ kind: 'subscription_failure' }), 'dictation service subscription failure modal');
  assert.equal(blockerLabel({ kind: 'blocking_overlay', category: 'billing', id: 'radix-_r_1q_', role: 'dialog' }), 'billing/subscription dialog (#radix-_r_1q_)');
  assert.equal(blockerLabel({ kind: 'blocking_overlay', role: 'alertdialog', id: 'warn' }), 'blocking alertdialog (#warn)');
  assert.equal(blockerLabel({ kind: 'covering_overlay', tag: 'div', id: 'banner' }), 'covering overlay div#banner');
  assert.equal(blockerLabel({ kind: 'covering_overlay', tag: 'section' }), 'covering overlay section');
});

test('dismiss button safety regex accepts close/dismiss labels and rejects payment/auth/destructive actions', () => {
  for (const label of ['Close dialog', 'Close', 'Dismiss', 'Not now', 'Maybe later', 'Got it', 'No thanks', 'Skip for now', 'Done', 'OK', '×']) {
    assert.ok(SAFE_DISMISS_EXACT_RE.test(label), `expected safe: ${label}`);
    assert.ok(!UNSAFE_DISMISS_RE.test(label), `unexpected unsafe: ${label}`);
  }
  for (const bad of ['Pay now', 'Add new', 'Upgrade plan', 'Subscribe', 'Confirm delete', 'Log out', 'Sign out', 'Retry', 'Send', 'Accept all']) {
    assert.ok(UNSAFE_DISMISS_RE.test(bad), `expected unsafe: ${bad}`);
  }
});

// Minimal synthetic DOM runner for page.evaluate() tests covering obstruction, stacked modals, and guards.
function makeSyntheticPage({ overlays = [], stateOverrides = {}, focus = { visible: true, focused: true } }) {
  const events = [];
  const baseState = {
    text: '',
    composer: true,
    start: true,
    finish: false,
    cancel: false,
    retry: false,
    providerStopped: false,
    viewRecording: false,
    settingsView: false,
    recordingView: false,
    accountLoadError: false,
    pendingRecording: false,
    recordingMedia: false,
    pendingHome: false,
    challenge: false,
    loggedOut: false,
    transcribeAndSend: false,
    transcribing: false,
    recording: false,
    active: false,
    cancelDisabled: false,
    submitted: false,
    ...stateOverrides,
  };
  let taggedEl = null;

  const makeEl = ({ tag = 'DIV', id = '', role = '', testid = '', ariaModal = '', dataState = '', text = '', position = 'static', pointerEvents = 'auto', buttons = [], closestMap = {} }) => {
    const attrs = { id, role, 'data-testid': testid, 'aria-modal': ariaModal, 'data-state': dataState };
    const el = {
      nodeType: 1,
      tagName: tag,
      id,
      innerText: text,
      textContent: text,
      disabled: false,
      parentElement: null,
      _position: position,
      _pointerEvents: pointerEvents,
      _buttons: buttons,
      getAttribute: k => attrs[k] || null,
      setAttribute: (k, v) => { attrs[k] = v; if (k === 'data-wispr-dismiss') taggedEl = el; },
      removeAttribute: k => { delete attrs[k]; if (k === 'data-wispr-dismiss' && taggedEl === el) taggedEl = null; },
      getBoundingClientRect: () => ({ left: 10, top: id === 'composer' ? 200 : 10, width: 200, height: 100 }),
      contains: other => other === el,
      closest: sel => {
        for (const key of Object.keys(closestMap)) {
          if (sel.includes(key)) return closestMap[key];
        }
        if (role === 'dialog' && sel.includes('[role="dialog"]')) return el;
        if (role === 'alertdialog' && sel.includes('[role="alertdialog"]')) return el;
        if (ariaModal === 'true' && sel.includes('[aria-modal="true"]')) return el;
        if (id.startsWith('modal-') && sel.includes('[id^="modal-"]')) return el;
        if (dataState === 'open' && sel.includes('[data-state="open"]')) return el;
        return null;
      },
      querySelectorAll: sel => {
        if (sel.includes('button')) return buttons;
        if (sel.includes('data-wispr-dismiss')) return taggedEl ? [taggedEl] : [];
        return [];
      },
      click: () => {
        events.push(`dom-click:${text}`);
        if (el._onClick) el._onClick();
      },
    };
    return el;
  };

  const dictateBtn = makeEl({ tag: 'BUTTON', text: 'Dictate' });
  const composerEl = makeEl({ tag: 'DIV', id: 'composer', role: 'textbox', text: '' });
  const docBody = { nodeType: 1, contains: () => true };
  const docHtml = { nodeType: 1 };

  const activeOverlays = overlays.map(def => {
    let ov;
    const btns = (def.buttons || []).map(b => {
      const btn = makeEl({ tag: 'BUTTON', text: b.text || '', testid: b.testid || '' });
      btn.getAttribute = k => {
        if (k === 'aria-label') return b.ariaLabel || null;
        if (k === 'data-testid') return b.testid || null;
        if (k === 'aria-disabled') return b.disabled ? 'true' : null;
        return null;
      };
      btn.disabled = Boolean(b.disabled);
      btn._onClick = () => {
        events.push(`clicked:${def.id || def.tag}:${b.ariaLabel || b.text}`);
        if (b.dismisses !== false) {
          const idx = activeOverlays.indexOf(ov);
          if (idx >= 0) activeOverlays.splice(idx, 1);
        }
      };
      return btn;
    });
    ov = makeEl({
      tag: def.tag || 'DIV',
      id: def.id || '',
      role: def.role || '',
      testid: def.testid || '',
      ariaModal: def.ariaModal ? 'true' : '',
      dataState: def.dataState || '',
      text: def.text || '',
      position: def.position || 'static',
      pointerEvents: def.pointerEvents || 'auto',
      buttons: btns,
    });
    ov.parentElement = docBody;
    ov._dismissOnEsc = Boolean(def.dismissOnEsc);
    ov._dismissOnReload = Boolean(def.dismissOnReload);
    return ov;
  });

  const makeDocument = () => ({
    body: docBody,
    documentElement: docHtml,
    title: '',
    visibilityState: focus.visible ? 'visible' : 'hidden',
    hasFocus: () => focus.focused,
    getElementById: id => activeOverlays.find(o => o.id === id) || null,
    querySelector: sel => {
      if (sel.includes('modal-subscription-failure')) return activeOverlays.find(o => o.id === 'modal-subscription-failure') || null;
      if (sel.includes('Dictate')) return dictateBtn;
      if (sel.includes('textbox') || sel.includes('prompt-textarea')) return composerEl;
      if (sel.includes('[role="dialog"]')) return activeOverlays.find(o => o.getAttribute('role') === 'dialog' || o.getAttribute('role') === 'alertdialog' || o.getAttribute('aria-modal') === 'true') || null;
      if (sel.includes('data-wispr-dismiss')) return taggedEl;
      return null;
    },
    querySelectorAll: sel => {
      if (sel.includes('data-wispr-dismiss')) return taggedEl ? [taggedEl] : [];
      if (sel.includes('[role="dialog"]')) return activeOverlays.filter(o => o.getAttribute('role') || o.id.startsWith('modal-') || o.getAttribute('aria-modal') === 'true' || o.getAttribute('data-state') === 'open');
      return [];
    },
    elementFromPoint: (_x, y) => activeOverlays[0] || (y >= 200 ? composerEl : dictateBtn),
  });

  const makeWindow = () => ({
    innerWidth: 1280,
    innerHeight: 800,
    getComputedStyle: el => ({
      display: 'block',
      visibility: 'visible',
      opacity: '1',
      position: el._position || 'static',
      pointerEvents: el._pointerEvents || 'auto',
    }),
  });

  const page = {
    _url: 'https://service.example.test/',
    _closed: false,
    _events: events,
    _overlays: activeOverlays,
    url: () => page._url,
    isClosed: () => page._closed,
    on: () => {},
    off: () => {},
    close: async () => { page._closed = true; events.push('page-close'); },
    bringToFront: async () => { events.push('bring-to-front'); },
    evaluate: async (fn, arg) => {
      const src = fn.toString();
      if (src.includes('pendingRecording')) return { ...baseState };
      if (src.includes('visibilityState')) return focus.visible && focus.focused;
      const prevDoc = global.document;
      const prevWin = global.window;
      global.document = makeDocument();
      global.window = makeWindow();
      try {
        return fn(arg);
      } finally {
        global.document = prevDoc;
        global.window = prevWin;
      }
    },
    locator: () => ({
      first: () => ({
        click: async () => {
          assert.ok(taggedEl, 'expected a tagged safe button');
          taggedEl.click();
        },
        isVisible: async () => false,
      }),
    }),
    keyboard: {
      press: async key => {
        events.push(`key:${key}`);
        if (key === 'Escape' && activeOverlays[0]?._dismissOnEsc) activeOverlays.shift();
      },
    },
    reload: async () => {
      events.push('reload');
      for (let i = activeOverlays.length - 1; i >= 0; i--) {
        if (activeOverlays[i]._dismissOnReload) activeOverlays.splice(i, 1);
      }
    },
  };
  return page;
}

test('detects and closes Radix billing dialog via "Close dialog" without clicking Pay now or reloading', async () => {
  const page = makeSyntheticPage({
    overlays: [{
      id: 'radix-_r_1q_',
      role: 'dialog',
      dataState: 'open',
      text: 'Plan failed to renew. Review payment method.',
      buttons: [
        { text: 'Add new' },
        { text: 'Pay now' },
        { text: 'Close dialog' },
      ],
    }],
  });
  const detected = await blockingModalState(page);
  assert.equal(detected.category, 'billing');
  assert.equal(detected.id, 'radix-_r_1q_');

  const after = await withMainLane(() => dismissBlockingModal(page, MAIN_PAGE_OWNER));
  assert.equal(after, null, JSON.stringify({events: page._events, remaining: page._overlays.length}));
  assert.deepEqual(page._events.filter(e => e.startsWith('clicked:') || e === 'reload'), ['clicked:radix-_r_1q_:Close dialog']);
  assert.equal(dictate.recoveryStats().lastRecovery.method, 'dismiss_button');
  assert.equal(dictate.recoveryStats().lastRecovery.ok, true);
});

test('detects plain position:fixed overlay without ARIA attributes and clears via Escape fallback', async () => {
  const page = makeSyntheticPage({
    overlays: [{
      tag: 'DIV',
      position: 'fixed',
      text: 'Announcement banner',
      dismissOnEsc: true,
      buttons: [{ text: 'Upgrade' }],
    }],
  });
  const detected = await blockingModalState(page);
  assert.equal(detected.kind, 'covering_overlay');
  const after = await withMainLane(() => dismissBlockingModal(page, MAIN_PAGE_OWNER));
  assert.equal(after, null, JSON.stringify({events: page._events, remaining: page._overlays.length}));
  assert.ok(!page._events.some(e => e.includes('Upgrade')));
  assert.ok(page._events.includes('key:Escape'));
  assert.ok(!page._events.includes('reload'));
});

test('clears stacked overlays in one pass', async () => {
  const page = makeSyntheticPage({
    overlays: [
      { id: 'top-promo', role: 'dialog', text: 'New feature', buttons: [{ text: 'Got it' }] },
      { id: 'second-banner', role: 'alertdialog', text: 'Heads up', buttons: [{ text: 'Dismiss' }] },
    ],
  });
  const after = await withMainLane(() => dismissBlockingModal(page, MAIN_PAGE_OWNER));
  assert.equal(after, null, JSON.stringify({events: page._events, remaining: page._overlays.length}));
  assert.equal(page._overlays.length, 0);
  assert.equal(dictate.recoveryStats().lastRecovery.layersCleared, 2);
});

test('falls back to reload only after button and Escape fail', async () => {
  const page = makeSyntheticPage({
    overlays: [{
      id: 'stuck-overlay',
      role: 'dialog',
      text: 'Temporary glitch',
      dismissOnReload: true,
      buttons: [],
    }],
  });
  const after = await withMainLane(() => dismissBlockingModal(page, MAIN_PAGE_OWNER));
  assert.equal(after, null, JSON.stringify({events: page._events, remaining: page._overlays.length}));
  assert.deepEqual(page._events, ['key:Escape', 'reload']);
  assert.equal(dictate.recoveryStats().lastRecovery.method, 'reload');
});

test('refuses to dismiss or reload when page is logged out or has draft text', async () => {
  const loggedOutPage = makeSyntheticPage({
    overlays: [{ id: 'x', role: 'dialog', buttons: [{ text: 'Close' }] }],
    stateOverrides: { loggedOut: true },
  });
  await withMainLane(() => assert.rejects(() => dismissBlockingModal(loggedOutPage, MAIN_PAGE_OWNER), /login/i));
  assert.equal(loggedOutPage._events.length, 0);

  // Non-destructive button close works even with completed dictation text in composer.
  const draftClosePage = makeSyntheticPage({
    overlays: [{ id: 'x', role: 'dialog', buttons: [{ text: 'Close' }] }],
    stateOverrides: { text: 'completed dictation still in composer' },
  });
  const closedAfter = await withMainLane(() => dismissBlockingModal(draftClosePage, MAIN_PAGE_OWNER));
  assert.equal(closedAfter, null);
  assert.ok(!draftClosePage._events.includes('reload'));

  // Reload fallback must still refuse when composer text is present.
  const draftReloadPage = makeSyntheticPage({
    overlays: [{ id: 'stuck', role: 'dialog', dismissOnReload: true, buttons: [] }],
    stateOverrides: { text: 'unsaved dictation' },
  });
  await withMainLane(() => assert.rejects(() => dismissBlockingModal(draftReloadPage, MAIN_PAGE_OWNER), /draft/i));
  assert.ok(!draftReloadPage._events.includes('reload'));
});

test('normalizeServicePages closes extension update tabs, preserves blob/login tabs, and brings service tab to front', async () => {
  const servicePage = makeSyntheticPage({ focus: { visible: false, focused: false } });
  const extPage = makeSyntheticPage({});
  extPage._url = 'https://getadblock.com/update/';
  const blobPage = makeSyntheticPage({});
  blobPage._url = 'blob:https://service.example.test/123';
  const loginRedirectPage = makeSyntheticPage({});
  loginRedirectPage._url = 'https://auth.example.test/login';
  loginRedirectPage._wisprWasServiceTab = true;

  const ctx = {
    _wisprTabPolicyInstalled: true, // keep test scoped to normalizeServicePages cleanup
    pages: () => [servicePage, extPage, blobPage, loginRedirectPage],
    newPage: async () => { throw new Error('unexpected newPage'); },
  };
  const selected = await normalizeServicePages(ctx, servicePage);
  assert.equal(selected, servicePage);
  assert.equal(extPage._closed, true);
  assert.equal(blobPage._closed, false);
  assert.equal(loginRedirectPage._closed, false);
  assert.ok(servicePage._events.includes('bring-to-front'));
  assert.ok(dictate.recoveryStats().extraTabsClosed >= 1);
});
