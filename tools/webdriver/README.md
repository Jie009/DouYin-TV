# tools/webdriver

Browser-driven probes for the douyin web APIs, used to answer the "can the
WebView be removed?" question in `docs/webview-removal-plan.md`.

They drive a real Chromium browser over CDP rather than a WebView, because the
question is about what douyin's own page context can do that a plain HTTP
client cannot — and only a real page has the signing runtime in it.

## Why not selenium / chromedriver

Chromium's CDP is a plain WebSocket with a JSON protocol, and Node 22+ has
`WebSocket` as a global, so `cdp.js` is ~40 lines of transport and there is no
dependency to install or driver binary to keep in sync with the browser.

## Usage

```bash
# 1. Quit the browser completely (tray included), then:
bash tools/webdriver/launch-brave.sh 9222

# 2. Probe every endpoint twice: pristine fetch vs the page's own fetch.
node tools/webdriver/probe.js --sec-uid <sec_uid>

# 3. Where does uifid come from?
node tools/webdriver/inspect.js

# 4. What does the page's fetch wrapper add? (reads the CDP network layer)
node tools/webdriver/experiment.js
```

`--port` defaults to 9222 on every script.

## The two measurements that matter

Each endpoint is asked twice from the same page, with the same cookies:

- **pristine** — `fetch` captured from a fresh same-origin iframe before
  douyin's bundle runs. This is what a native HTTP client would send.
- **page** — `window.fetch`, i.e. whatever douyin's own client sends, signing
  included.

The gap between the two columns is the answer. As of 2026-10-31, the account
endpoints are 200 in the second column and 403 in the first, which is why the
WebView cannot be removed.

## Notes

- `launch-brave.sh` passes `--user-data-dir` pointing at the browser's normal
  profile. Since Chromium 136 the remote debugging port is ignored for the
  default profile location unless that flag is present, so this is required,
  not optional — it does not change which profile is used.
- Everything measured here is response shape and status. No credential is
  exported: cookie *names* are listed, values are not.
- `out/` and any throwaway profile are gitignored.
