// The follow-up ttwid_gate.js demands: does a self-registered ttwid also clear
// the Argus gate on the *account* endpoints?
//
// ttwid_gate.js showed the feed endpoint goes from `blocked` to a full 563KB
// page once a self-registered ttwid is in the jar, with no UIFID and no
// signature. Every earlier measurement of the account endpoints (likes,
// collections, creator posts) was made from a jar that had neither ttwid nor a
// session, so all of them are suspect: their `403 Uifid Not Found` may have
// been the same missing-ttwid condition, not a hard requirement for a sign.
//
// This replays the ttwid bootstrap and then asks each account endpoint, so the
// "needs signing" verdict is re-tested with the one variable that was missing.
//
// Reads and prints no credential values - only response shapes and cookie names.
//
// Usage: node tools/probe/ttwid_accounts.js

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

function cookieHeader() {
  return [...jar.entries()].map(([k, v]) => `${k}=${v}`).join('; ');
}

function request(url, { method = 'GET', headers = {}, body = null } = {}) {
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
          ...(cookieHeader() ? { Cookie: cookieHeader() } : {}),
          ...headers,
        },
      },
      (res) => {
        for (const raw of res.headers['set-cookie'] || []) {
          const [pair] = raw.split(';');
          const eq = pair.indexOf('=');
          if (eq > 0) jar.set(pair.slice(0, eq).trim(), pair.slice(eq + 1).trim());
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

/**
 * The whole verdict in one line.
 *
 * The distinction that matters is `blocked` (Argus rejected the request on
 * identity grounds) versus a normal status_code (the endpoint answered, even if
 * the answer is "not logged in"). Only the former says a signature is required.
 */
function verdict(res) {
  const flat = res.body.replace(/\s+/g, ' ').trim();
  if (/Blocked by ArgusSecurityPlugin/i.test(flat)) {
    return `${res.status} ARGUS: ${flat.replace(/Blocked by ArgusSecurityPlugin\s*/i, '').slice(0, 70)}`;
  }
  try {
    const o = JSON.parse(res.body);
    const list = o.aweme_list || o.awemeList || o.collects_list;
    const items = Array.isArray(list) ? `items=${list.length}` : '';
    return `${res.status} code=${o.status_code} msg=${o.status_msg || ''} ${items} (${res.len}b)`;
  } catch (e) {
    return `${res.status} non-json(${res.len}b): ${flat.slice(0, 60)}`;
  }
}

function baseParams(extra) {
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

async function bootstrap() {
  await request(BASE + '/', { headers: { Accept: 'text/html,application/xhtml+xml,*/*' } });
  await request(TTWID_REGISTER_URL, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: TTWID_REGISTER_BODY,
  });
}

async function main() {
  console.log('=== bootstrapping identity (FeedApi.ensureIdentity equivalent) ===');
  await bootstrap();
  console.log(`jar: ${[...jar.keys()].join(', ')}\n`);

  // A real sec_uid for the creator-post endpoint, taken from a live feed.
  const feedUrl =
    BASE + '/aweme/v1/web/tab/feed/?' + baseParams({ count: '12', refresh_index: '2' });
  const feed = await request(feedUrl, { headers: { Referer: BASE + '/' } });
  let secUid = null;
  try {
    const o = JSON.parse(feed.body);
    const it = o.aweme_list && o.aweme_list[0];
    secUid = it && it.author && it.author.sec_uid;
  } catch (e) {
    /* ignore */
  }
  console.log(`feed (sanity): ${verdict(feed)}`);
  console.log(`secUid: ${secUid ? secUid.slice(0, 28) + '...' : '(none)'}\n`);

  const endpoints = [
    ['history', '/aweme/v1/web/history/read/', baseParams({ count: '20', max_cursor: '0', min_cursor: '0' }), false],
    ['likes', '/aweme/v1/web/aweme/favorite/', baseParams({ count: '18', max_cursor: '0', min_cursor: '0' }), false],
    ['collect-folders', '/aweme/v1/web/collects/list/', baseParams({ count: '20', cursor: '0' }), false],
    ['collect-videos', '/aweme/v1/web/aweme/listcollection/', baseParams({ count: '18', cursor: '0' }), true],
    ['profile-self', '/aweme/v1/web/user/profile/self/', baseParams({}), false],
  ];
  if (secUid) {
    endpoints.push([
      'creator-post',
      '/aweme/v1/web/aweme/post/',
      baseParams({ sec_user_id: secUid, max_cursor: '0', min_cursor: '0', count: '18' }),
      false,
    ]);
  }

  console.log('=== with ttwid, unsigned (no session - so "not logged in" is expected) ===');
  for (const [name, path, params, isPost] of endpoints) {
    const res = await request(BASE + path + '?' + params, {
      method: isPost ? 'POST' : 'GET',
      headers: {
        Referer: BASE + '/',
        Accept: 'application/json, text/plain, */*',
        ...(isPost ? { 'Content-Type': 'application/json' } : {}),
      },
      body: isPost ? '{}' : null,
    });
    console.log(`  ${name.padEnd(16)} ${verdict(res)}`);
    await new Promise((r) => setTimeout(r, 600));
  }
}

main().catch((e) => {
  console.error('ttwid_accounts failed:', e.message);
  process.exit(1);
});
