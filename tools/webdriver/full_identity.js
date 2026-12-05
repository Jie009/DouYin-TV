// The combination the earlier browser run never tested: a logged-in session
// AND a ttwid AND a uifid, all present, request still unsigned.
//
// Why this is the missing cell. The browser probe ran against a logged-in
// session that had a UIFID but no ttwid, so every account endpoint stopped at
// `403 Uifid Not Found` and never reached the signature check. The native Node
// probes had ttwid and uifid but no session. Neither run answers the question
// the app actually faces: with the user's real session in place *and* the
// identity cookies FeedApi already knows how to obtain, does an unsigned
// request still get rejected for want of a signature?
//
// This registers a ttwid inside the live browser session and re-asks every
// endpoint with the pristine (unwrapped) fetch.
//
// Usage: node tools/webdriver/full_identity.js [--port 9222]

'use strict';

const fs = require('fs');
const path = require('path');
const { attachToPage, sleep } = require('./cdp');

const OUT_DIR = path.join(__dirname, 'out');
const BASE = 'https://www.douyin.com';

function parseArgs(argv) {
  const out = { port: 9222 };
  for (let i = 2; i < argv.length; i++) {
    if (argv[i] === '--port') out.port = Number(argv[++i]);
  }
  return out;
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
 * Registers a ttwid the way FeedApi does, from inside the live session, and
 * reports whether one is now present.
 *
 * Uses the pristine fetch so the registration request is not itself signed -
 * that endpoint does not need a signature, and going through the wrapper would
 * muddy what is being measured.
 */
const REGISTER_TTWID = `(async function(){
  function get(name){
    var m = document.cookie.match(new RegExp('(?:^|;\\\\s*)' + name + '=([^;]*)'));
    return m ? m[1] : null;
  }
  try {
    if (get('ttwid')) return JSON.stringify({ ttwid: 'already present' });
    var nonce = get('__ac_nonce');
    if (!nonce) {
      await window.__tvdyPristineFetch('https://www.douyin.com/', { credentials: 'include' });
      nonce = get('__ac_nonce');
    }
    if (!nonce) return JSON.stringify({ error: 'no __ac_nonce' });
    var res = await window.__tvdyPristineFetch('https://ttwid.bytedance.com/ttwid/union/register/', {
      method: 'POST',
      credentials: 'include',
      headers: { 'Content-Type': 'application/json', 'Cookie': '__ac_nonce=' + nonce },
      body: JSON.stringify({
        region: 'cn', aid: 6383, needFid: false, service: 'www.douyin.com',
        migrate_info: { ticket: '', source: 'node' }, cbUrlProtocol: 'https', union: true
      })
    });
    var t = await res.text();
    // The ttwid comes back scoped to .bytedance.com, so write it onto
    // douyin.com too - which is what FeedApi.ensureIdentity does app-side.
    var issued = /ttwid=([^;\\s"]+)/.exec(t);
    if (issued) document.cookie = 'ttwid=' + issued[1] + '; domain=.douyin.com; path=/';
    return JSON.stringify({ status: res.status, len: t.length, issued: !!issued, nowPresent: !!get('ttwid') });
  } catch (e) { return JSON.stringify({ error: String(e) }); }
})()`;

const IDENTITY = `(function(){
  function has(n){ return new RegExp('(?:^|;\\\\s*)' + n + '=', 'i').test(document.cookie); }
  function val(n){ var m = document.cookie.match(new RegExp('(?:^|;\\\\s*)' + n + '=([^;]*)', 'i')); return m ? m[1].length : 0; }
  return JSON.stringify({
    ttwid: has('ttwid'),
    ttwidLen: val('ttwid'),
    UIFID: has('UIFID'),
    UIFIDLen: val('UIFID'),
    UIFID_TEMP: has('UIFID_TEMP'),
    UIFID_TEMPLen: val('UIFID_TEMP'),
    sessionid: has('sessionid'),
    cookieLen: document.cookie.length
  });
})()`;

/**
 * Asks one endpoint three ways. The middle column is the one that matters:
 * a real session, ttwid, uifid, and still no signature.
 */
function ask(impl, requestUrl, extraParams, isPost) {
  return `(async function(){
    try {
      var u = new URL(${JSON.stringify(requestUrl)});
      var extra = ${JSON.stringify(extraParams)};
      for (var k in extra) u.searchParams.set(k, extra[k]);
      var init = ${isPost
        ? `{ method:'POST', credentials:'include', headers:{'Content-Type':'application/json'}, body:'{}' }`
        : `{ credentials:'include' }`};
      var res = await (${impl})(u.toString(), init);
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
          out.user = o.user ? (o.user.nickname || '(user object)') : null;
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
  const { session, target } = await attachToPage(args.port, /douyin\.com/);
  console.log(`attached to ${target.url}\n`);

  console.log(`pristine fetch: ${await session.eval(INSTALL_PRISTINE)}`);
  console.log(`before     : ${await session.eval(IDENTITY)}`);
  console.log(`register   : ${await session.eval(REGISTER_TTWID)}`);
  await sleep(800);
  console.log(`after      : ${await session.eval(IDENTITY)}\n`);

  // A real sec_uid for the creator-post endpoint.
  const feedRes = JSON.parse(
    await session.eval(ask('window.__tvdyPristineFetch', url('/aweme/v1/web/tab/feed/', { count: '12', refresh_index: '2' }), {}, false))
  );
  let secUid = null;
  try {
    const body = await session.eval(
      `window.__tvdyPristineFetch(${JSON.stringify(url('/aweme/v1/web/tab/feed/', { count: '12', refresh_index: '2' }))},{credentials:'include'}).then(r=>r.text()).then(t=>{var o=JSON.parse(t);var i=o.aweme_list&&o.aweme_list[0];return (i&&i.author&&i.author.sec_uid)||'';})`
    );
    secUid = body || null;
  } catch (e) {
    /* ignore */
  }
  console.log(`feed sanity: ${fmt(feedRes)}`);
  console.log(`secUid     : ${secUid ? secUid.slice(0, 26) + '...' : '(none)'}\n`);

  const rows = [
    ['feed', url('/aweme/v1/web/tab/feed/', { count: '12', refresh_index: '2' }), {}, false],
    ['history', url('/aweme/v1/web/history/read/', { count: '20', max_cursor: '0', min_cursor: '0' }), {}, false],
    ['profile-self', url('/aweme/v1/web/user/profile/self/', {}), {}, false],
    ['likes', url('/aweme/v1/web/aweme/favorite/', { count: '18', max_cursor: '0', min_cursor: '0' }), {}, false],
    ['collect-folders', url('/aweme/v1/web/collects/list/', { count: '20', cursor: '0' }), {}, false],
    ['collect-videos', url('/aweme/v1/web/aweme/listcollection/', { count: '18', cursor: '0' }), {}, true],
    ['creator-post', secUid ? url('/aweme/v1/web/aweme/post/', { sec_user_id: secUid, max_cursor: '0', min_cursor: '0', count: '18' }) : null, {}, false],
  ];

  // The uifid query param, taken from whatever the session holds - this is the
  // value the earlier run proved moves the gate from "Uifid Not Found" to
  // "Signature Not Found".
  const uifidValue = await session.eval(
    `(function(){var m=document.cookie.match(/(?:^|;\\s*)UIFID=([^;]*)/);return m?m[1]:null;})()`
  );

  const results = [];
  for (const [name, requestUrl, extra, isPost] of rows) {
    if (!requestUrl) continue;
    const row = { name };
    row.plain = JSON.parse(await session.eval(ask('window.__tvdyPristineFetch', requestUrl, {}, isPost)));
    if (uifidValue) {
      row.withUifid = JSON.parse(
        await session.eval(ask('window.__tvdyPristineFetch', requestUrl, { uifid: uifidValue }, isPost))
      );
    }
    row.page = JSON.parse(await session.eval(ask('window.fetch.bind(window)', requestUrl, {}, isPost)));

    console.log(
      `${name.padEnd(16)} unsigned=${fmt(row.plain).padEnd(38)} ` +
        `+uifid=${fmt(row.withUifid).padEnd(38)} page=${fmt(row.page)}`
    );
    results.push(row);
    await sleep(500);
  }

  fs.mkdirSync(OUT_DIR, { recursive: true });
  const outFile = path.join(OUT_DIR, `full-identity-${Date.now()}.json`);
  fs.writeFileSync(outFile, JSON.stringify({ when: new Date().toISOString(), identity: await session.eval(IDENTITY), results }, null, 2));
  console.log(`\nfull report: ${outFile}`);
  session.close();
}

main().catch((e) => {
  console.error(`full_identity failed: ${e.message}`);
  process.exit(1);
});
