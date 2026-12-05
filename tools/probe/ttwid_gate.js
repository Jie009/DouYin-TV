// Does a self-registered ttwid unblock unsigned requests off-device?
//
// This is the loose end left by docs/webview-removal-plan.md's step 0. In a
// real browser with a logged-in session, the pristine (unsigned) feed request
// came back `blocked`, while FeedApi on the TV gets data on the same endpoint.
// The leading hypothesis is ttwid: FeedApi.ensureIdentity() registers one, and
// the browser session in that test had none.
//
// This replays FeedApi's exact bootstrap with plain Node HTTP - no browser, no
// signing - and prints what each step hands back. It reads no credentials: it
// only reports Set-Cookie *names* and response shapes.
//
// Usage: node tools/probe/ttwid_gate.js

'use strict';

const https = require('https');
const http = require('http');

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

/** Minimal cookie jar keyed by name, ignoring domain scoping (sufficient here). */
const jar = new Map();

function cookieHeader() {
  return [...jar.entries()].map(([k, v]) => `${k}=${v}`).join('; ');
}

function request(url, { method = 'GET', headers = {}, body = null } = {}) {
  return new Promise((resolve, reject) => {
    const u = new URL(url);
    const mod = u.protocol === 'https:' ? https : http;
    const req = mod.request(
      {
        method,
        hostname: u.hostname,
        path: u.pathname + u.search,
        headers: {
          'User-Agent': UA,
          'Accept-Language': 'zh-CN,zh;q=0.9',
          ...(cookieHeader() ? { Cookie: cookieHeader() } : {}),
          ...headers,
        },
      },
      (res) => {
        const setCookies = res.headers['set-cookie'] || [];
        const stored = [];
        for (const raw of setCookies) {
          const [pair] = raw.split(';');
          const eq = pair.indexOf('=');
          if (eq <= 0) continue;
          const name = pair.slice(0, eq).trim();
          const value = pair.slice(eq + 1).trim();
          jar.set(name, value);
          stored.push(name);
        }
        let data = '';
        res.on('data', (c) => (data += c));
        res.on('end', () =>
          resolve({
            status: res.statusCode,
            len: data.length,
            body: data,
            storedCookies: stored,
            setCookieCount: setCookies.length,
          })
        );
      }
    );
    req.on('error', reject);
    req.setTimeout(20000, () => req.destroy(new Error('timeout')));
    if (body) req.write(body);
    req.end();
  });
}

function shape(res) {
  let parsed = null;
  try {
    parsed = JSON.parse(res.body);
  } catch (e) {
    /* not json */
  }
  if (parsed) {
    return {
      status: res.status,
      len: res.len,
      status_code: parsed.status_code,
      status_msg: parsed.status_msg,
      items: parsed.aweme_list ? parsed.aweme_list.length : null,
      has_more: parsed.has_more,
    };
  }
  return {
    status: res.status,
    len: res.len,
    preview: res.body.replace(/\s+/g, ' ').slice(0, 90),
  };
}

async function main() {
  const BASE = 'https://www.douyin.com';
  const feedUrl =
    BASE +
    '/aweme/v1/web/tab/feed/?device_platform=webapp&aid=6383&channel=channel_pc_web' +
    '&version_code=170400&version_name=17.4.0&platform=PC&count=12&refresh_index=2';

  console.log('=== step 1: baseline feed, empty jar ===');
  console.log(JSON.stringify(shape(await request(feedUrl, { headers: { Referer: BASE + '/' } }))));
  console.log(`  jar now: ${[...jar.keys()].join(', ') || '(empty)'}`);

  console.log('\n=== step 2: GET / for the __ac_nonce cookie (FeedApi.fetchNonce) ===');
  const nonce = await request(BASE + '/', {
    headers: { Accept: 'text/html,application/xhtml+xml,*/*' },
  });
  console.log(
    JSON.stringify({
      status: nonce.status,
      len: nonce.len,
      setCookieNames: nonce.storedCookies,
      hasNonce: jar.has('__ac_nonce'),
    })
  );

  console.log('\n=== step 3: ttwid registration (FeedApi.registerTtwid) ===');
  const reg = await request(TTWID_REGISTER_URL, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: TTWID_REGISTER_BODY,
  });
  console.log(
    JSON.stringify({
      status: reg.status,
      len: reg.len,
      setCookieNames: reg.storedCookies,
      hasTtwid: jar.has('ttwid'),
      ttwidLen: jar.has('ttwid') ? jar.get('ttwid').length : 0,
    })
  );

  console.log('\n=== step 4: feed again, now with ttwid (and whatever else landed) ===');
  console.log(`  jar: ${[...jar.keys()].join(', ')}`);
  const after = shape(await request(feedUrl, { headers: { Referer: BASE + '/' } }));
  console.log('  ' + JSON.stringify(after));

  console.log('\n=== step 5: same, with a browser-ish full header set ===');
  const after2 = shape(
    await request(feedUrl, {
      headers: {
        Referer: BASE + '/',
        Accept: 'application/json, text/plain, */*',
        'Accept-Language': 'zh-CN,zh;q=0.9,en-US;q=0.8',
      },
    })
  );
  console.log('  ' + JSON.stringify(after2));

  console.log('\n=== step 6: did any response ever hand out UIFID? ===');
  console.log(`  UIFID in jar: ${jar.has('UIFID')} / UIFID_TEMP: ${jar.has('UIFID_TEMP')}`);

  console.log('\n=== step 7: retry feed a few times (identity may settle) ===');
  for (let i = 0; i < 3; i++) {
    const r = shape(await request(feedUrl, { headers: { Referer: BASE + '/' } }));
    console.log(`  attempt ${i + 1}: ${JSON.stringify(r)}`);
    await new Promise((r) => setTimeout(r, 1500));
  }
}

main().catch((e) => {
  console.error('ttwid_gate failed:', e.message);
  process.exit(1);
});
