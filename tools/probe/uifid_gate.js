// Can a `uifid` be obtained without a WebView?
//
// ttwid_accounts.js narrowed the account-endpoint gate to exactly one thing:
// `403 Blocked by ArgusSecurityPlugin Uifid Not Found`. ttwid is not enough,
// and a session is not the issue - `history` and `profile-self` answer
// `status_code 8 用户未登录` from the same jar, i.e. they were never
// Argus-blocked at all.
//
// Two facts from earlier runs point at what uifid actually is:
//   - In a logged-in browser, a UIFID *cookie* was present, yet the pristine
//     request still said "Uifid Not Found" - so the check is not for the cookie.
//   - Adding uifid as a *query parameter* changed the error to
//     "Signature Not Found" - so the query parameter is what Argus reads.
//   - The native-only bootstrap in ttwid_gate.js received `UIFID_TEMP`.
//
// So the question is whether a plain-HTTP bootstrap yields a uifid value usable
// as that query parameter. If it does, the gate is reduced to the signature
// alone; if it does not, uifid is another thing that only a page can mint.
//
// Prints cookie *names* and response shapes only - never a cookie value.
//
// Usage: node tools/probe/uifid_gate.js

'use strict';

const https = require('https');

const UA =
  'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 ' +
  '(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36';

const BASE = 'https://www.douyin.com';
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

const jar = new Map();
/** Which request first handed us each cookie name - the useful part of this run. */
const cookieOrigin = new Map();

function cookieHeader() {
  return [...jar.entries()].map(([k, v]) => `${k}=${v}`).join('; ');
}

function request(label, url, { method = 'GET', headers = {}, body = null, referer = BASE + '/' } = {}) {
  return new Promise((resolve, reject) => {
    const u = new URL(url);
    const req = https.request(
      {
        method,
        hostname: u.hostname,
        path: u.pathname + u.search,
        headers: {
          'User-Agent': UA,
          'Accept-Language': 'zh-CN,zh;q=0.9',
          Referer: referer,
          ...(cookieHeader() ? { Cookie: cookieHeader() } : {}),
          ...headers,
        },
      },
      (res) => {
        for (const raw of res.headers['set-cookie'] || []) {
          const [pair] = raw.split(';');
          const eq = pair.indexOf('=');
          if (eq <= 0) continue;
          const name = pair.slice(0, eq).trim();
          const value = pair.slice(eq + 1).trim();
          if (!jar.has(name) || jar.get(name) !== value) {
            if (!cookieOrigin.has(name) || cookieOrigin.get(name) === label) {
              cookieOrigin.set(name, label);
            }
          }
          jar.set(name, value);
        }
        let data = '';
        res.on('data', (c) => (data += c));
        res.on('end', () => resolve({ status: res.statusCode, len: data.length, body: data }));
      }
    );
    req.on('error', reject);
    req.setTimeout(20000, () => req.destroy(new Error('timeout')));
    if (body) req.write(body);
    req.end();
  });
}

function verdict(res) {
  const flat = res.body.replace(/\s+/g, ' ').trim();
  if (/Blocked by ArgusSecurityPlugin/i.test(flat)) {
    return `${res.status} ARGUS: ${flat.replace(/Blocked by ArgusSecurityPlugin\s*/i, '').slice(0, 80)}`;
  }
  try {
    const o = JSON.parse(res.body);
    const list = o.aweme_list || o.awemeList || o.collects_list;
    const items = Array.isArray(list) ? `items=${list.length}` : '';
    return `${res.status} code=${o.status_code} msg=${o.status_msg || ''} ${items} (${res.len}b)`;
  } catch (e) {
    return `${res.status} non-json(${res.len}b)`;
  }
}

function params(extra) {
  return new URLSearchParams({
    device_platform: 'webapp',
    aid: '6383',
    channel: 'channel_pc_web',
    version_code: '170400',
    version_name: '17.4.0',
    platform: 'PC',
    ...extra,
  }).toString();
}

async function main() {
  console.log('=== native bootstrap, watching for UIFID ===');
  await request('GET / (nonce)', BASE + '/', {
    headers: { Accept: 'text/html,application/xhtml+xml,*/*' },
  });
  await request('ttwid register', TTWID_REGISTER_URL, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: TTWID_REGISTER_BODY,
  });

  const feedUrl = BASE + '/aweme/v1/web/tab/feed/?' + params({ count: '12', refresh_index: '2' });
  const feed = await request('feed', feedUrl);
  let secUid = null;
  try {
    const o = JSON.parse(feed.body);
    const it = o.aweme_list && o.aweme_list[0];
    secUid = it && it.author && it.author.sec_uid;
  } catch (e) {
    /* ignore */
  }
  console.log(`  feed: ${verdict(feed)}`);

  console.log('\n=== cookies seen, and which request first handed each over ===');
  for (const [name, from] of cookieOrigin) {
    console.log(`  ${name.padEnd(16)} <- ${from}`);
  }

  const uifidValue = jar.get('UIFID') || null;
  const uifidTemp = jar.get('UIFID_TEMP') || null;
  console.log(`\n  UIFID cookie present     : ${!!uifidValue}${uifidValue ? ` (len ${uifidValue.length})` : ''}`);
  console.log(`  UIFID_TEMP cookie present: ${!!uifidTemp}${uifidTemp ? ` (len ${uifidTemp.length})` : ''}`);

  // The candidate: whatever device id the plain bootstrap produced, offered as
  // the uifid query parameter Argus says it wants.
  const candidate = uifidValue || uifidTemp;
  if (!candidate) {
    console.log('\nNo uifid-shaped value was issued natively. Treat uifid as page-only.');
    return;
  }
  console.log(`\nUsing the ${uifidValue ? 'UIFID' : 'UIFID_TEMP'} cookie as the uifid query param.`);

  const endpoints = [
    ['feed', '/aweme/v1/web/tab/feed/', { count: '12', refresh_index: '2' }, false],
    ['history', '/aweme/v1/web/history/read/', { count: '20', max_cursor: '0', min_cursor: '0' }, false],
    ['profile-self', '/aweme/v1/web/user/profile/self/', {}, false],
    ['likes', '/aweme/v1/web/aweme/favorite/', { count: '18', max_cursor: '0', min_cursor: '0' }, false],
    ['collect-folders', '/aweme/v1/web/collects/list/', { count: '20', cursor: '0' }, false],
    ['collect-videos', '/aweme/v1/web/aweme/listcollection/', { count: '18', cursor: '0' }, true],
    ['creator-post', '/aweme/v1/web/aweme/post/', secUid ? { sec_user_id: secUid, max_cursor: '0', min_cursor: '0', count: '18' } : null, false],
  ];

  for (const [name, path, extra, isPost] of endpoints) {
    if (!extra) continue;
    const p = new URLSearchParams(params(extra));
    p.set('uifid', candidate);
    const res = await request(`probe ${name}`, BASE + path + '?' + p.toString(), {
      method: isPost ? 'POST' : 'GET',
      headers: {
        Accept: 'application/json, text/plain, */*',
        ...(isPost ? { 'Content-Type': 'application/json' } : {}),
      },
      body: isPost ? '{}' : null,
      referer: BASE + '/',
    });
    console.log(`  ${name.padEnd(16)} ${verdict(res)}`);
    await new Promise((r) => setTimeout(r, 600));
  }

  console.log('\nNote: "Signature Not Found" here would mean uifid is now satisfied');
  console.log('and the signature is the only remaining gate.');
}

main().catch((e) => {
  console.error('uifid_gate failed:', e.message);
  process.exit(1);
});
