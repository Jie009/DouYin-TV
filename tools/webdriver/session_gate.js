// The last open cell: a real logged-in session AND ttwid AND uifid, unsigned.
//
// full_identity.js could not finish this because the ttwid registration is
// cross-origin (ttwid.bytedance.com), so its Set-Cookie is invisible to page
// JavaScript - the browser stores the cookie but the page can never read the
// value to re-scope it onto douyin.com. That is precisely the step FeedApi
// performs in native code, which is why the app can do it and a page cannot.
//
// So this script splits the work along that seam: Node mints the ttwid (the
// part that needs a readable response header), then plants it into the live
// browser over CDP, and the endpoint table runs in the page with the user's
// real session.
//
// The ttwid is a self-issued anonymous device id - not a user credential. Its
// value is held in memory, never printed, and never written to disk.
//
// Usage: node tools/webdriver/session_gate.js [--port 9222]

'use strict';

const https = require('https');
const fs = require('fs');
const path = require('path');
const { attachToPage, sleep } = require('./cdp');

const OUT_DIR = path.join(__dirname, 'out');
const BASE = 'https://www.douyin.com';

const UA =
  'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 ' +
  '(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36';

const TTWID_REGISTER_URL = 'https://ttwid.bytedance.com/ttwid/union/register/';
const TTWID_REGISTER_BODY = JSON.stringify({
  region: 'cn',
  aid: 6383,
  needFid: false,
  service: 'www.douyin.com',
  migrate_info: { ticket: '', source: 'node' },
  cbUrlProtocol: 'https',
  union: true,
});

function parseArgs(argv) {
  const out = { port: 9222 };
  for (let i = 2; i < argv.length; i++) {
    if (argv[i] === '--port') out.port = Number(argv[++i]);
  }
  return out;
}

/** One plain request; returns the Set-Cookie names and the raw header block. */
function rawRequest(url, { method = 'GET', headers = {}, body = null } = {}) {
  return new Promise((resolve, reject) => {
    const u = new URL(url);
    const req = https.request(
      {
        method,
        hostname: u.hostname,
        path: u.pathname + u.search,
        headers: { 'User-Agent': UA, ...headers },
      },
      (res) => {
        let data = '';
        res.on('data', (c) => (data += c));
        res.on('end', () =>
          resolve({ status: res.statusCode, len: data.length, body: data, setCookie: res.headers['set-cookie'] || [] })
        );
      }
    );
    req.on('error', reject);
    req.setTimeout(20000, () => req.destroy(new Error('timeout')));
    if (body) req.write(body);
    req.end();
  });
}

/** Mines the ttwid out of the registration response's Set-Cookie headers. */
async function mintTtwid() {
  const nonceRes = await rawRequest(BASE + '/', {
    headers: { Accept: 'text/html,application/xhtml+xml,*/*' },
  });
  const nonce = (nonceRes.setCookie || [])
    .map((c) => /^__ac_nonce=([^;]+)/.exec(c))
    .find(Boolean);
  if (!nonce) return { error: 'no __ac_nonce issued' };

  const regRes = await rawRequest(TTWID_REGISTER_URL, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      Cookie: `__ac_nonce=${nonce[1]}`,
    },
    body: TTWID_REGISTER_BODY,
  });
  const hit = (regRes.setCookie || [])
    .map((c) => /^ttwid=([^;]+)/.exec(c))
    .find(Boolean);
  if (!hit) return { error: `no ttwid in response (status ${regRes.status})` };
  return { value: hit[1] };
}

function url(p, params) {
  return (
    BASE +
    p +
    '?' +
    new URLSearchParams({
      device_platform: 'webapp',
      aid: '6383',
      channel: 'channel_pc_web',
      version_code: '170400',
      version_name: '17.4.0',
      platform: 'PC',
      ...params,
    }).toString()
  );
}

const INSTALL_PRISTINE = `(function(){
  if (window.__tvdyPristineFetch) return 'cached';
  try {
    var f = document.createElement('iframe');
    f.style.display = 'none';
    document.documentElement.appendChild(f);
    window.__tvdyPristineIframe = f;
    window.__tvdyPristineFetch = f.contentWindow.fetch.bind(f.contentWindow);
    return 'ok';
  } catch (e) { return 'error: ' + e; }
})()`;

/**
 * Asks one endpoint with the pristine fetch.
 *
 * The `Referer` header is set explicitly, and that is load-bearing. The
 * pristine fetch lives in an `about:blank` iframe, whose document URL makes
 * fetch omit the Referer entirely - and douyin's feed answers a bare `blocked`
 * to any request without one, which is exactly what FeedApi's class comment
 * says. Leaving it off made the earlier browser runs compare a header-less
 * request against FeedApi's header-carrying one.
 *
 * A page script cannot set Referer by hand (it is a forbidden header name), so
 * the value is injected at the network layer by the caller instead - see the
 * `Network.setExtraHTTPHeaders` call in main().
 *
 * `extraParams` appends query parameters; `uifid` is the one that moves the
 * Argus gate past its identity check.
 */
function ask(requestUrl, extraParams, isPost) {
  return `(async function(){
    try {
      var u = new URL(${JSON.stringify(requestUrl)});
      var extra = ${JSON.stringify(extraParams)};
      for (var k in extra) u.searchParams.set(k, extra[k]);
      var res = await window.__tvdyPristineFetch(u.toString(), ${
        isPost
          ? `{ method:'POST', credentials:'include', headers:{'Content-Type':'application/json'}, body:'{}' }`
          : `{ credentials:'include' }`
      });
      var text = await res.text();
      var flat = text.replace(/\\s+/g, ' ').trim();
      var out = { status: res.status, len: text.length };
      if (/Blocked by ArgusSecurityPlugin/i.test(flat)) {
        out.argus = flat.replace(/Blocked by ArgusSecurityPlugin\\s*/i, '').slice(0, 60);
      } else {
        try {
          var o = JSON.parse(text);
          out.status_code = o.status_code;
          out.status_msg = o.status_msg;
          var list = o.aweme_list || o.awemeList || o.collects_list;
          out.items = Array.isArray(list) ? list.length : null;
          out.has_more = o.has_more;
          out.user = o.user ? (o.user.nickname || '(user)') : null;
        } catch (e) { out.preview = flat.slice(0, 70); }
      }
      return JSON.stringify(out);
    } catch (e) { return JSON.stringify({ error: String(e) }); }
  })()`;
}

function fmt(r) {
  if (!r) return '?';
  if (r.error) return `ERR ${r.error.slice(0, 40)}`;
  if (r.argus) return `${r.status} ARGUS: ${r.argus}`;
  if (r.len < 512) return `${r.status} BLOCKED(${r.len}b)`;
  if (r.items != null) return `${r.status} OK items=${r.items} more=${r.has_more}`;
  if (r.status_msg === 'blocked') return `${r.status} BLOCKED(${r.len}b)`;
  return `${r.status} code=${r.status_code} msg=${r.status_msg || ''}${r.user ? ' user=' + r.user : ''}`;
}

async function main() {
  const args = parseArgs(process.argv);

  console.log('=== minting a ttwid in Node (the step a page cannot do) ===');
  const minted = await mintTtwid();
  if (minted.error) {
    console.log(`  failed: ${minted.error}`);
  } else {
    console.log(`  ok, ${minted.value.length} chars (value withheld)`);
  }

  const { session, target } = await attachToPage(args.port, /douyin\.com/);
  console.log(`\nattached to ${target.url}`);
  await session.send('Network.enable');
  await session.eval(INSTALL_PRISTINE);

  // Referer cannot be set from page JS (forbidden header name), so it goes on
  // at the network layer. Without it douyin answers a 7-byte `blocked` to the
  // feed regardless of cookies - see the ask() comment.
  await session.send('Network.setExtraHTTPHeaders', {
    headers: { Referer: BASE + '/' },
  });

  if (minted.value) {
    // Same scoping FeedApi applies: the cookie is issued for .bytedance.com and
    // has to be re-set on douyin.com for the API host to receive it.
    await session.send('Network.setCookie', {
      name: 'ttwid',
      value: minted.value,
      domain: '.douyin.com',
      path: '/',
      secure: true,
    });
    await sleep(500);
  }

  // Reported by name only, never by value.
  const identity = await session.eval(`(function(){
    function has(n){ return new RegExp('(?:^|;\\\\s*)' + n + '=', 'i').test(document.cookie); }
    return JSON.stringify({
      ttwid: has('ttwid'), UIFID: has('UIFID'), UIFID_TEMP: has('UIFID_TEMP'),
      cookieLen: document.cookie.length,
      note: 'httpOnly cookies (sessionid, __ac_nonce) are not visible here'
    });
  })()`);
  console.log(`identity: ${identity}\n`);

  const uifidValue = await session.eval(
    `(function(){var m=document.cookie.match(/(?:^|;\\s*)UIFID=([^;]*)/);return m?m[1]:null;})()`
  );

  // A real sec_uid for creator-post, now that the feed itself answers.
  const secUid = await session.eval(
    `window.__tvdyPristineFetch(${JSON.stringify(
      url('/aweme/v1/web/tab/feed/', { count: '12', refresh_index: '2' })
    )},{credentials:'include'}).then(r=>r.text()).then(function(t){
      try { var o=JSON.parse(t); var i=o.aweme_list&&o.aweme_list[0];
        return (i&&i.author&&i.author.sec_uid)||''; } catch(e){ return ''; }
    })`
  );
  console.log(`secUid for creator-post: ${secUid ? secUid.slice(0, 26) + '...' : '(none)'}\n`);

  const rows = [
    ['feed', url('/aweme/v1/web/tab/feed/', { count: '12', refresh_index: '2' }), false],
    ['history', url('/aweme/v1/web/history/read/', { count: '20', max_cursor: '0', min_cursor: '0' }), false],
    ['profile-self', url('/aweme/v1/web/user/profile/self/', {}), false],
    ['likes', url('/aweme/v1/web/aweme/favorite/', { count: '18', max_cursor: '0', min_cursor: '0' }), false],
    ['collect-folders', url('/aweme/v1/web/collects/list/', { count: '20', cursor: '0' }), false],
    ['collect-videos', url('/aweme/v1/web/aweme/listcollection/', { count: '18', cursor: '0' }), true],
  ];
  if (secUid) {
    rows.push([
      'creator-post',
      url('/aweme/v1/web/aweme/post/', {
        sec_user_id: secUid,
        max_cursor: '0',
        min_cursor: '0',
        count: '18',
      }),
      false,
    ]);
  }

  console.log('=== unsigned, with session + ttwid (+uifid where noted) ===');
  const results = [];
  for (const [name, requestUrl, isPost] of rows) {
    const plain = JSON.parse(await session.eval(ask(requestUrl, {}, isPost)));
    const withUifid = uifidValue
      ? JSON.parse(await session.eval(ask(requestUrl, { uifid: uifidValue }, isPost)))
      : null;
    console.log(
      `  ${name.padEnd(16)} unsigned=${fmt(plain).padEnd(36)} +uifid=${fmt(withUifid)}`
    );
    results.push({ name, plain, withUifid });
    await sleep(500);
  }

  fs.mkdirSync(OUT_DIR, { recursive: true });
  const outFile = path.join(OUT_DIR, `session-gate-${Date.now()}.json`);
  fs.writeFileSync(outFile, JSON.stringify({ when: new Date().toISOString(), results }, null, 2));
  console.log(`\nfull report (no cookie values): ${outFile}`);
  session.close();
}

main().catch((e) => {
  console.error(`session_gate failed: ${e.message}`);
  process.exit(1);
});
