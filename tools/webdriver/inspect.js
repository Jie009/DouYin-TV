// Finds out where `uifid` (and its sibling `webid`) come from.
//
// The four endpoints the webview-removal plan cares about all answer
// `403 Blocked by ArgusSecurityPlugin Uifid Not Found`, so `uifid` is the
// blocker - not the `a_bogus` signature. The pump currently obtains it as a
// by-product of browsing, by noticing a request URL that happens to carry it
// (`FeedHookScripts.tvdyApplySessionIds` reads `window.__tvdyEnvUrl`). Step 0
// of the plan therefore reduces to: can a non-WebView client obtain a uifid?
//
// This reports every place a uifid could plausibly be visible from a real
// browser session:
//   - request URLs the page itself issued (via the Resource Timing buffer,
//     which survives even though the requests completed before we attached)
//   - the document URL and its query
//   - localStorage / sessionStorage
//   - document.cookie, by name only
//
// Usage: node tools/webdriver/inspect.js [--port 9222]

'use strict';

const fs = require('fs');
const path = require('path');
const { attachToPage } = require('./cdp');

const OUT_DIR = path.join(__dirname, 'out');

function parseArgs(argv) {
  const out = { port: 9222 };
  for (let i = 2; i < argv.length; i++) {
    if (argv[i] === '--port') out.port = Number(argv[++i]);
  }
  return out;
}

/**
 * Everything, gathered in one page eval so the pieces are consistent with each
 * other (same instant, same frame).
 *
 * `performance.getEntriesByType('resource')` is the useful one: douyin's SPA
 * fires its own API calls on load, and if any of them carries a uifid, the URL
 * is sitting in that buffer right now even though we attached after the fact.
 */
const HARVEST = `(function(){
  var out = {};

  try {
    var entries = performance.getEntriesByType('resource') || [];
    var withUifid = [];
    var withWebid = [];
    for (var i = 0; i < entries.length; i++) {
      var n = entries[i].name || '';
      if (n.indexOf('uifid=') !== -1) withUifid.push(n);
      if (n.indexOf('webid=') !== -1) withWebid.push(n);
    }
    out.resourceCount = entries.length;
    out.urlsWithUifid = withUifid.slice(0, 10);
    out.urlsWithWebid = withWebid.slice(0, 10);
  } catch (e) { out.resourceError = String(e); }

  try {
    out.documentUrl = location.href;
    out.queryUifid = new URLSearchParams(location.search).get('uifid');
    out.queryWebid = new URLSearchParams(location.search).get('webid');
  } catch (e) { out.urlError = String(e); }

  try {
    var ls = {};
    for (var j = 0; j < localStorage.length; j++) {
      var k = localStorage.key(j);
      var v = localStorage.getItem(k) || '';
      ls[k] = v.length > 120 ? v.slice(0, 120) + '...' : v;
    }
    out.localStorage = ls;
  } catch (e) { out.lsError = String(e); }

  try {
    var ss = {};
    for (var m = 0; m < sessionStorage.length; m++) {
      var sk = sessionStorage.key(m);
      ss[sk] = (sessionStorage.getItem(sk) || '').slice(0, 120);
    }
    out.sessionStorage = ss;
  } catch (e) { out.ssError = String(e); }

  try {
    var c = document.cookie || '';
    out.cookieNames = c.split(';').map(function(s){ return s.trim().split('=')[0]; }).filter(Boolean);
    out.cookieLen = c.length;
  } catch (e) { out.cookieError = String(e); }

  // The webid is commonly embedded in the served HTML as well.
  try {
    var html = document.documentElement ? document.documentElement.innerHTML : '';
    var hit = html.match(/[?&"']uifid["'=:\\s]{1,4}([A-Za-z0-9_-]{8,})/);
    out.uifidInHtml = hit ? hit[1] : null;
  } catch (e) { out.htmlError = String(e); }

  return JSON.stringify(out, null, 2);
})()`;

async function main() {
  const args = parseArgs(process.argv);
  const { session, target } = await attachToPage(args.port, /douyin\.com/);
  console.log(`attached to ${target.url}\n`);

  const raw = await session.eval(HARVEST);
  fs.mkdirSync(OUT_DIR, { recursive: true });
  const outFile = path.join(OUT_DIR, `inspect-${Date.now()}.json`);
  fs.writeFileSync(outFile, raw);

  const parsed = JSON.parse(raw);
  console.log(`resources scanned : ${parsed.resourceCount}`);
  console.log(`document url      : ${parsed.documentUrl}`);
  console.log(`query uifid/webid : ${parsed.queryUifid} / ${parsed.queryWebid}`);
  console.log(`cookie names      : ${JSON.stringify(parsed.cookieNames)}`);
  console.log(`uifid in html     : ${parsed.uifidInHtml}`);
  console.log(`urls with uifid   : ${parsed.urlsWithUifid.length}`);
  parsed.urlsWithUifid.slice(0, 5).forEach((u) => console.log(`   ${u.slice(0, 160)}`));
  console.log(`urls with webid   : ${parsed.urlsWithWebid.length}`);
  parsed.urlsWithWebid.slice(0, 5).forEach((u) => console.log(`   ${u.slice(0, 160)}`));
  console.log(`localStorage keys : ${JSON.stringify(Object.keys(parsed.localStorage || {}))}`);
  console.log(`\nfull report: ${outFile}`);
  session.close();
}

main().catch((e) => {
  console.error(`inspect failed: ${e.message}`);
  process.exit(1);
});
