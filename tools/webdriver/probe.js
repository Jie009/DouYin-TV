// The webview-removal plan's "step 0", run by hand instead of on the TV.
//
// The plan's open question is: with a *real logged-in session*, do the four
// endpoints that currently 403 (`Uifid Not Found`) stop needing a signature?
// Every earlier probe was either anonymous or replayed a URL from inside the
// pump's page, which had already been signed. This one drives a real browser
// and asks the page's own context directly.
//
// Key detail: `document.querySelector` etc. run against the SPA's patched
// globals, so `window.fetch` is douyin's instrumented wrapper. We capture the
// pristine originals from a detached iframe before douyin's JS touches them,
// which gives two independent measurements per endpoint:
//
//   RAW  - a bare fetch, no signature, no timestamp. This is what FeedApi
//          would send, so this is the row that decides the plan.
//   GLOB - whatever the page's own client would send. If this works where RAW
//          fails, the endpoint genuinely needs the page's signing.
//
// Both run with the browser's own cookie jar, so the session is whatever the
// user actually logged into.
//
// Usage:
//   node tools/webdriver/probe.js --sec-uid <sec_uid> [--aweme-id <id>] [--port 9222]

'use strict';

const fs = require('fs');
const path = require('path');
const { waitForBrowser, attachToPage, sleep } = require('./cdp');

const OUT_DIR = path.join(__dirname, 'out');

function parseArgs(argv) {
  const out = { port: 9222, secUid: null, awemeId: null };
  for (let i = 2; i < argv.length; i++) {
    const a = argv[i];
    if (a === '--port') out.port = Number(argv[++i]);
    else if (a === '--sec-uid') out.secUid = argv[++i];
    else if (a === '--aweme-id') out.awemeId = argv[++i];
    else if (a === '--help' || a === '-h') {
      console.log('usage: node probe.js --sec-uid <sec_uid> [--aweme-id <id>] [--port 9222]');
      process.exit(0);
    } else {
      console.error(`unknown arg: ${a}`);
      process.exit(2);
    }
  }
  return out;
}

/**
 * Installs an unpatched `fetch` on the page as `window.__tvdyPristineFetch`.
 *
 * `String(fetch)` is `function fetch() { [native code] }`, which cannot be
 * re-parsed with `new Function`, so the function has to stay a live reference
 * rather than source text. A same-origin `about:blank` iframe is a fresh realm
 * with its own untouched intrinsics, so its `fetch` is the browser's original
 * even if douyin's bundle replaced the main frame's - and being same-origin, it
 * still carries douyin's cookies.
 *
 * The iframe is deliberately left in the DOM: removing it would tear down the
 * realm whose `fetch` we are holding.
 */
const INSTALL_PRISTINE = `(function(){
  if (window.__tvdyPristineFetch) return 'cached';
  try {
    var f = document.createElement('iframe');
    f.style.display = 'none';
    document.documentElement.appendChild(f);
    var w = f.contentWindow;
    window.__tvdyPristineIframe = f;
    window.__tvdyPristineFetch = w.fetch.bind(w);
    return 'ok';
  } catch (e) { return 'error: ' + e; }
})()`;

/**
 * Whether the page's own `fetch` still looks native.
 *
 * If it does, douyin does not wrap fetch at all and RAW vs GLOB would be the
 * same thing measured twice - worth knowing before reading two identical rows
 * as corroboration.
 */
const FETCH_DIAGNOSTIC = `(function(){
  var mine = String(window.fetch);
  return JSON.stringify({
    pageFetchNative: mine.indexOf('[native code]') !== -1,
    pageFetchHead: mine.replace(/\\s+/g, ' ').slice(0, 160)
  });
})()`;

/** Runs one URL through a given fetch implementation and reports what came back. */
function makeRequestScript(implExpr, url, init) {
  // The impl is passed as source text and rebuilt in the page, so this works
  // for both `window.fetch` (the pristine one, via the iframe trick above) and
  // the page's own global (the patched one).
  //
  // The body is summarised in the page, not truncated here: parsing a
  // 400-character prefix of a 200KB JSON document fails, which made every
  // endpoint look like it returned "not-json". The page therefore reports the
  // parsed shape directly and only sends back a small preview.
  return `(async function(){
  try {
    var impl = (${implExpr});
    var t0 = Date.now();
    var res = await impl(${JSON.stringify(url)}, ${JSON.stringify(init)});
    var text = await res.text();
    var out = { ok:true, status: res.status, ms: Date.now() - t0, len: text.length };
    try {
      var o = JSON.parse(text);
      out.parsed = true;
      out.status_code = o.status_code;
      out.status_msg = o.status_msg;
      out.has_more = o.has_more;
      out.max_cursor = o.max_cursor;
      var listKey = ['aweme_list','awemeList','collects_list','collectsList'].filter(function(k){ return Array.isArray(o[k]); })[0];
      out.listKey = listKey || null;
      out.items = listKey ? o[listKey].length : null;
      out.keys = Object.keys(o).slice(0, 14);
      // A 200 with status_code 0 and no list is still a block in douyin's
      // dialect - "blocked" in status_msg with a body of ~230 bytes.
      out.blockedShape = !listKey && (!out.status_msg || out.status_msg === 'blocked');
    } catch (e) {
      out.parsed = false;
      out.preview = text.replace(/\\s+/g, ' ').slice(0, 160);
    }
    return JSON.stringify(out);
  } catch (e) {
    return JSON.stringify({ ok:false, error: String(e) });
  }
})()`;
}

const BASE = 'https://www.douyin.com';

function baseParams() {
  return {
    device_platform: 'webapp',
    aid: '6383',
    channel: 'channel_pc_web',
    version_code: '170400',
    version_name: '17.4.0',
    platform: 'PC',
  };
}

function url(p, params) {
  const q = new URLSearchParams({ ...baseParams(), ...params });
  return `${BASE}${p}?${q.toString()}`;
}

function endpoints(secUid, awemeId) {
  const list = [
    ['feed', url('/aweme/v1/web/tab/feed/', { count: '12', refresh_index: '2' }), 'GET'],
    ['history', url('/aweme/v1/web/history/read/', { count: '20', max_cursor: '0', min_cursor: '0' }), 'GET'],
    ['likes', url('/aweme/v1/web/aweme/favorite/', { count: '18', max_cursor: '0', min_cursor: '0' }), 'GET'],
    ['collect-folders', url('/aweme/v1/web/collects/list/', { count: '20', cursor: '0' }), 'GET'],
    ['collect-videos', url('/aweme/v1/web/aweme/listcollection/', { count: '18', cursor: '0' }), 'POST'],
    ['profile-self', url('/aweme/v1/web/user/profile/self/', {}), 'GET'],
  ];
  if (secUid) {
    list.push([
      'creator-post',
      url('/aweme/v1/web/aweme/post/', {
        sec_user_id: secUid,
        max_cursor: '0',
        min_cursor: '0',
        count: '18',
      }),
      'GET',
    ]);
  }
  if (awemeId) {
    list.push(['stats-play', url('/aweme/v1/web/aweme/stats/', {}), 'POST']);
  }
  return list;
}

/** What FeedApi sends: a JSON POST with an empty object body. */
function initFor(method) {
  if (method !== 'POST') return { method: 'GET', credentials: 'include' };
  return {
    method: 'POST',
    credentials: 'include',
    headers: { 'Content-Type': 'application/json' },
    body: '{}',
  };
}

async function main() {
  const args = parseArgs(process.argv);
  fs.mkdirSync(OUT_DIR, { recursive: true });

  const targets = await waitForBrowser(args.port);
  const { session, target } = await attachToPage(args.port, /douyin\.com/);
  console.log(`attached to ${target.url}`);
  console.log(`  (${targets.filter((t) => t.type === 'page').length} page targets on port ${args.port})\n`);

  // The session has to already be in the page for `credentials: 'include'` to
  // carry it, and the pristine capture has to happen before the SPA loads its
  // own bundle - so this assumes the page is already on douyin.com.
  const install = await session.eval(INSTALL_PRISTINE);
  if (install !== 'ok' && install !== 'cached') {
    throw new Error(`could not install pristine fetch: ${install}`);
  }
  console.log(`pristine fetch: ${install === 'cached' ? 'already installed' : 'installed'}`);
  console.log(`page fetch: ${await session.eval(FETCH_DIAGNOSTIC)}`);

  // What the browser itself thinks it is. `uifid` is the value the 403s named,
  // so its presence or absence here is the single most useful line in the run.
  const identity = await session.eval(`(function(){
    var c = document.cookie || '';
    var names = c.split(';').map(function(s){return s.trim().split('=')[0];}).filter(Boolean);
    var uifid = null;
    try { uifid = new URLSearchParams(location.search).get('uifid'); } catch(e) {}
    return JSON.stringify({
      cookieLen: c.length,
      cookieNames: names,
      // Case-insensitive: the identity cookie is literally "UIFID" (uppercase)
      // while the query parameter is lowercase "uifid", and matching only one
      // case silently reports the cookie as absent.
      hasSessionId: /(^|;\\s*)sessionid=/i.test(c),
      hasTtwid: /(^|;\\s*)ttwid=/i.test(c),
      hasUifid: /(^|;\\s*)uifid=/i.test(c),
      hasWebid: /(^|;\\s*)webid=/i.test(c),
      pageUrl: location.href,
      uifidInQuery: uifid
    });
  })()`);
  console.log('identity: ' + identity + '\n');

  const results = [];
  for (const [name, requestUrl, method] of endpoints(args.secUid, args.awemeId)) {
    const init = initFor(method);
    const row = { name, method, url: requestUrl };

    // RAW - the pristine fetch, i.e. what FeedApi would send.
    try {
      row.raw = JSON.parse(
        await session.eval(makeRequestScript('window.__tvdyPristineFetch', requestUrl, init))
      );
    } catch (e) {
      row.raw = { ok: false, error: String(e) };
    }

    // GLOB - the page's own (possibly patched) fetch.
    try {
      row.glob = JSON.parse(
        await session.eval(makeRequestScript('window.fetch.bind(window)', requestUrl, init))
      );
    } catch (e) {
      row.glob = { ok: false, error: String(e) };
    }

    const verdict = (r) => {
      if (!r || !r.ok) return `ERR ${r ? r.error : '?'}`;
      if (r.len < 512) return `${r.status} BLOCKED(${r.len}b)`;
      if (!r.parsed) return `${r.status} non-json(${r.len}b)`;
      if (r.items != null) return `${r.status} OK items=${r.items} more=${r.has_more}`;
      if (r.status_msg === 'blocked') return `${r.status} BLOCKED(${r.len}b)`;
      return `${r.status} code=${r.status_code} msg=${r.status_msg || ''} (${r.len}b)`;
    };
    console.log(
      `${name.padEnd(16)} RAW ${verdict(row.raw).padEnd(30)} GLOB ${verdict(row.glob)}`
    );
    results.push(row);

    await sleep(400); // stay well under anything that looks like a burst
  }

  const outFile = path.join(OUT_DIR, `probe-${Date.now()}.json`);
  fs.writeFileSync(
    outFile,
    JSON.stringify({ when: new Date().toISOString(), identity, results }, null, 2)
  );
  console.log(`\nfull bodies written to ${outFile}`);
  session.close();
}

main().catch((e) => {
  console.error(`probe failed: ${e.message}`);
  process.exit(1);
});
