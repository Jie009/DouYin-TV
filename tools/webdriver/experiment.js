// Decides step 0 of the webview-removal plan: what exactly does douyin's own
// fetch wrapper add that a bare request is missing?
//
// The previous run showed the split cleanly with a logged-in session:
//
//   likes / collect-folders / collect-videos
//     page's own fetch  -> 200
//     pristine fetch    -> 403 "Blocked by ArgusSecurityPlugin Uifid Not Found"
//
// so the wrapper is supplying something the bare request lacks, and the 403
// names it. This script reads the *final* URL off the network layer (CDP's
// Network.requestWillBeSent fires after the page mutated it) and diffs it
// against the URL we handed in. That diff is the whole answer.
//
// It then replays the same request with each candidate addition bolted on, so
// the minimal sufficient set is measured rather than assumed.
//
// Usage: node tools/webdriver/experiment.js [--port 9222]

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

/** The bare URL, exactly as FeedApi would build it. */
function bareUrl(p, params) {
  const q = new URLSearchParams({
    device_platform: 'webapp',
    aid: '6383',
    channel: 'channel_pc_web',
    version_code: '170400',
    version_name: '17.4.0',
    platform: 'PC',
    ...params,
  });
  return `${BASE}${p}?${q.toString()}`;
}

const LIKES = () => bareUrl('/aweme/v1/web/aweme/favorite/', {
  count: '18',
  max_cursor: '0',
  min_cursor: '0',
});

/**
 * Asks the page for a URL via its own fetch and waits for CDP to report the
 * request that actually went out.
 *
 * The wrapper may add query params, headers, or both; catching the request at
 * the network layer sees all of it without having to guess at the wrapper's
 * internals.
 */
async function observeFinalRequest(session, requestUrl) {
  const seen = [];
  const off = session.on('Network.requestWillBeSent', (p) => {
    seen.push(p.request);
  });
  try {
    await session.eval(
      `window.fetch(${JSON.stringify(requestUrl)}, {credentials:'include'}).then(r=>r.text())`
    );
  } catch (e) {
    // A throw here still leaves whatever CDP captured, which is the point.
  }
  await sleep(500);
  off();
  return seen;
}

/** Runs one request through the pristine (unwrapped) fetch and reports the outcome. */
async function pristineFetch(session, url) {
  const script = `(async function(){
    try {
      var res = await window.__tvdyPristineFetch(${JSON.stringify(url)}, {credentials:'include'});
      var t = await res.text();
      return JSON.stringify({status: res.status, len: t.length, body: t.slice(0, 200)});
    } catch (e) { return JSON.stringify({error: String(e)}); }
  })()`;
  try {
    return JSON.parse(await session.eval(script));
  } catch (e) {
    return { error: String(e) };
  }
}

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

/** Reads the identity values a native client would have to work with. */
const READ_IDENTITY = `(function(){
  function cookie(name){
    var m = document.cookie.match(new RegExp('(?:^|;\\\\s*)' + name + '=([^;]*)'));
    return m ? m[1] : null;
  }
  // Case matters here: the cookie is literally UIFID.
  var uifid = cookie('UIFID');
  var uifidTemp = cookie('UIFID_TEMP');
  var pick = function(v){ return v ? {len: v.length, head: v.slice(0, 80), tail: v.slice(-20)} : null; };
  return JSON.stringify({
    UIFID: pick(uifid),
    UIFID_TEMP: pick(uifidTemp),
    hasWebid: /(?:^|;\\s*)webid=/i.test(document.cookie),
    webidInQuery: new URLSearchParams(location.search).get('webid')
  });
})()`;

function describe(req) {
  return {
    url: req.url,
    method: req.method,
    headers: req.headers,
  };
}

/** The params one URL has that the other lacks, and vice versa. */
function diffParams(sent, final) {
  const a = new URL(sent);
  const b = new URL(final);
  const added = {};
  const changed = {};
  for (const [k, v] of b.searchParams) {
    const before = a.searchParams.get(k);
    if (before === null) added[k] = v;
    else if (before !== v) changed[k] = { from: before, to: v };
  }
  const removed = {};
  for (const [k, v] of a.searchParams) {
    if (!b.searchParams.has(k)) removed[k] = v;
  }
  return { added, changed, removed };
}

async function main() {
  const args = parseArgs(process.argv);
  const { session, target } = await attachToPage(args.port, /douyin\.com/);
  console.log(`attached to ${target.url}\n`);

  await session.send('Network.enable');
  console.log(`pristine: ${await session.eval(INSTALL_PRISTINE)}`);

  const identity = JSON.parse(await session.eval(READ_IDENTITY));
  console.log(`identity: ${JSON.stringify(identity)}\n`);

  const sentUrl = LIKES();
  console.log('--- what the page\'s own fetch sends for /aweme/favorite/ ---');
  const observed = await observeFinalRequest(session, sentUrl);
  const likeReq = observed.find((r) => r.url.includes('/aweme/v1/web/aweme/favorite/'));
  if (!likeReq) {
    console.log(`no request observed (${observed.length} captured)`);
  } else {
    console.log(`sent  : ${sentUrl.slice(0, 140)}`);
    console.log(`actual: ${likeReq.url.slice(0, 400)}`);
    const d = diffParams(sentUrl, likeReq.url);
    console.log(`\nadded params   : ${JSON.stringify(d.added, null, 2)}`);
    console.log(`changed params : ${JSON.stringify(d.changed, null, 2)}`);
    console.log(`removed params : ${JSON.stringify(d.removed, null, 2)}`);
    console.log(`\nheaders the wrapper set:`);
    for (const [k, v] of Object.entries(likeReq.headers)) {
      console.log(`  ${k}: ${String(v).slice(0, 120)}`);
    }
  }

  // Now replay the bare request with each candidate bolted on, so sufficiency
  // is measured rather than inferred from the diff.
  console.log('\n--- replaying bare requests with one addition at a time ---');
  const uifid = identity.UIFID ? identity.UIFID.head : null;
  const candidates = [['bare (control)', sentUrl]];
  if (likeReq && likeReq.url !== sentUrl) {
    candidates.push(['exact final URL the page used', likeReq.url]);
  }
  if (uifid) {
    // The head/tail split above only survives for the diff printout; read the
    // full value back here so the replay is honest.
    const fullUifid = await session.eval(`(function(){
      var m = document.cookie.match(/(?:^|;\\s*)UIFID=([^;]*)/);
      return m ? m[1] : null;
    })()`);
    if (fullUifid) {
      const u = new URL(sentUrl);
      u.searchParams.set('uifid', fullUifid);
      candidates.push(['bare + uifid query param', u.toString()]);
      const u2 = new URL(sentUrl);
      u2.searchParams.set('uifid', fullUifid);
      u2.searchParams.set('verifyFp', '');
      candidates.push(['bare + uifid (no empty verifyFp)', u2.toString()]);
    }
  }

  const replayResults = [];
  for (const [label, url] of candidates) {
    const res = await pristineFetch(session, url);
    const preview = res.body ? res.body.replace(/\s+/g, ' ').slice(0, 90) : '';
    console.log(
      `${label.padEnd(34)} status=${String(res.status || res.error).padEnd(6)} len=${String(res.len ?? '-').padEnd(7)} ${preview}`
    );
    replayResults.push({ label, url, ...res });
    await sleep(500);
  }

  fs.mkdirSync(OUT_DIR, { recursive: true });
  const outFile = path.join(OUT_DIR, `experiment-${Date.now()}.json`);
  fs.writeFileSync(
    outFile,
    JSON.stringify(
      {
        when: new Date().toISOString(),
        identity,
        sentUrl,
        observed: observed.map(describe),
        diff: likeReq ? diffParams(sentUrl, likeReq.url) : null,
        replayResults,
      },
      null,
      2
    )
  );
  console.log(`\nfull report: ${outFile}`);
  session.close();
}

main().catch((e) => {
  console.error(`experiment failed: ${e.message}`);
  process.exit(1);
});
