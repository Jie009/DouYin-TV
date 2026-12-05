// Is the signature fetched from a service, or computed locally by JS?
//
// This is the question behind "if the WebView can do it, we can mimic the call
// chain". Two very different outcomes:
//
//   (A) a network round-trip yields the signature  -> mimic the endpoint natively
//   (B) the page's own JS bundle computes it        -> the call chain IS the JS,
//       and "mimicking" means running that bundle rather than calling an API
//
// Method: record every network request the page makes, then trigger one signed
// request through the page's own fetch. Anything in the window that is not the
// API call itself and not passive telemetry is a candidate signing service.
//
// It also pulls the security SDK out of the page's own script cache so the
// bundle can be inspected directly.
//
// Usage: node tools/webdriver/sign_chain.js [--port 9222]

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

/**
 * Names the role of a URL so the log says what each request is, rather than
 * making the reader recognise hosts.
 */
function classify(u) {
  if (/\/aweme\/v1\/web\//.test(u)) return 'DOUYIN-API';
  if (/douyin\.com|douyinpic|douyinvod|byteimg/.test(u)) return 'douyin-static';
  if (/security|secsdk|bytegoofy|slardar|mon|snssdk/.test(u)) return 'SECURITY/TELEMETRY';
  if (/passport|ticket|verify|capri|risk/.test(u)) return 'AUTH/RISK';
  if (/\.js(\?|$)|\.css(\?|$)/.test(u)) return 'asset';
  if (/log\.|report|track|monitor/.test(u)) return 'telemetry';
  return 'other';
}

/** Everything the page has cached about its security runtime. */
const SDK_PROBE = `(function(){
  var out = { keys: [], scripts: [] };
  try {
    for (var i = 0; i < localStorage.length; i++) {
      var k = localStorage.key(i);
      if (/security|secsdk|sign|token|bogus|msToken/i.test(k)) out.keys.push(k);
    }
  } catch (e) { out.lsError = String(e); }
  try {
    var regs = performance.getEntriesByType('resource') || [];
    for (var j = 0; j < regs.length; j++) {
      var n = regs[j].name || '';
      if (/security|secsdk|bytegoofy|bogus|sign/i.test(n)) {
        out.scripts.push({ url: n, size: regs[j].transferSize || 0 });
      }
    }
  } catch (e) { out.perfError = String(e); }
  return JSON.stringify(out, null, 2);
})()`;

/** Whether the signing helpers are present as live globals on the page. */
const SIGN_GLOBALS = `(function(){
  var names = [];
  var probes = ['byted_acrawler','_0x','msToken','webSign','secsdk','__secsdk','bdTicketGuard','window.bdTicketGuardClient'];
  for (var i = 0; i < probes.length; i++) {
    try {
      var parts = probes[i].split('.');
      var cur = window;
      for (var j = 0; j < parts.length && cur; j++) cur = cur[parts[j]];
      if (cur !== undefined && cur !== null) names.push(probes[i] + ' = ' + (typeof cur));
    } catch (e) {}
  }
  // The ticket-guard client object is where bd-ticket-guard-* comes from.
  try {
    if (window.bdTicketGuardClient && typeof window.bdTicketGuardClient.getTicket === 'function') {
      names.push('bdTicketGuardClient.getTicket = function');
    }
  } catch (e) {}
  return JSON.stringify(names);
})()`;

async function main() {
  const args = parseArgs(process.argv);
  const { session, target } = await attachToPage(args.port, /douyin\.com/);
  console.log(`attached to ${target.url}\n`);

  await session.send('Network.enable');
  await session.send('Network.setExtraHTTPHeaders', { headers: { Referer: BASE + '/' } });

  console.log('=== security runtime the page has cached ===');
  console.log(await session.eval(SDK_PROBE));
  console.log(`\nsigning globals present: ${await session.eval(SIGN_GLOBALS)}\n`);

  // Record everything the page does while it makes one signed request.
  const timeline = [];
  const t0 = Date.now();
  const offReq = session.on('Network.requestWillBeSent', (p) => {
    timeline.push({ t: Date.now() - t0, kind: 'req', url: p.request.url, method: p.request.method });
  });
  const offRes = session.on('Network.responseReceived', (p) => {
    timeline.push({ t: Date.now() - t0, kind: 'res', status: p.response.status, url: p.response.url });
  });

  console.log('=== triggering one signed request via the page\'s own fetch ===');
  const signedUrl =
    BASE + '/aweme/v1/web/aweme/favorite/?device_platform=webapp&aid=6383&count=18&max_cursor=0&min_cursor=0';
  const result = await session.eval(
    `window.fetch(${JSON.stringify(signedUrl)}, {credentials:'include'})
       .then(function(r){ return r.text(); })
       .then(function(t){ return JSON.stringify({len: t.length, head: t.slice(0,40)}); })
       .catch(function(e){ return JSON.stringify({error: String(e)}); })`
  );
  console.log(`  page fetch: ${result}`);

  // Let any follow-on traffic land before reading the timeline.
  await sleep(2500);
  offReq();
  offRes();

  console.log('\n=== every request in the window, by role ===');
  const byRole = new Map();
  for (const e of timeline) {
    if (e.kind !== 'req') continue;
    const role = classify(e.url);
    if (!byRole.has(role)) byRole.set(role, []);
    byRole.get(role).push(e.url);
  }
  for (const [role, urls] of byRole) {
    const seen = [...new Set(urls)];
    console.log(`\n  ${role} (${seen.length} unique, ${urls.length} total)`);
    seen.slice(0, 12).forEach((u) => console.log(`    ${u.slice(0, 150)}`));
    if (seen.length > 12) console.log(`    ... and ${seen.length - 12} more`);
  }

  // The interesting part: third-party hosts contacted in the window. A signing
  // service would show up here as a host that is not douyin's own.
  const hosts = new Set();
  for (const e of timeline) {
    if (e.kind !== 'req') continue;
    try {
      hosts.add(new URL(e.url).hostname);
    } catch (err) {
      /* ignore */
    }
  }
  console.log('\n=== all hosts contacted ===');
  console.log([...hosts].sort().join('\n'));

  console.log('\n=== request order (first 40, t = ms after trigger) ===');
  timeline
    .filter((e) => e.kind === 'req')
    .slice(0, 40)
    .forEach((e) => console.log(`  +${String(e.t).padStart(5)}ms  ${e.method.padEnd(5)} ${classify(e.url).padEnd(18)} ${e.url.slice(0, 110)}`));

  // Where did the second half of the story go: did the API answer arrive
  // before or after any candidate signing call?
  const apiRes = timeline.find((e) => e.kind === 'res' && /\/aweme\/v1\/web\/aweme\/favorite/.test(e.url));
  if (apiRes) {
    console.log(`\nAPI response at +${apiRes.t}ms (status ${apiRes.status})`);
    const before = timeline.filter((e) => e.kind === 'req' && e.t < apiRes.t && !/\/aweme\/v1\/web\//.test(e.url));
    console.log(`requests before it that were NOT douyin API calls: ${before.length}`);
    before.slice(0, 15).forEach((e) => console.log(`  +${e.t}ms ${classify(e.url)} ${e.url.slice(0, 120)}`));
  }

  fs.mkdirSync(OUT_DIR, { recursive: true });
  const outFile = path.join(OUT_DIR, `sign-chain-${Date.now()}.json`);
  fs.writeFileSync(outFile, JSON.stringify({ when: new Date().toISOString(), timeline }, null, 2));
  console.log(`\nfull timeline: ${outFile}`);
  session.close();
}

main().catch((e) => {
  console.error(`sign_chain failed: ${e.message}`);
  process.exit(1);
});
