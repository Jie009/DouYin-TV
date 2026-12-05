// Minimal Chrome DevTools Protocol client, used to drive a throwaway Edge
// profile so the douyin endpoints can be probed by hand.
//
// This is the "chrome webdriver" the webview-removal plan asks for, minus the
// webdriver dependency: Edge is launched with --remote-debugging-port and we
// speak CDP to it directly over the built-in WebSocket (Node 22+ has it as a
// global). Nothing else is needed, so there is no npm install step.
//
// Deliberately separate from capture/devtools.js, which attaches to the *TV's*
// pump WebView over adb. This one drives a desktop browser on the dev machine.

'use strict';

const http = require('http');

/** Resolves to the /json/list payload of a CDP endpoint. */
function listTargets(port) {
  return new Promise((resolve, reject) => {
    const req = http.get(`http://127.0.0.1:${port}/json/list`, (res) => {
      let body = '';
      res.on('data', (c) => (body += c));
      res.on('end', () => {
        try {
          resolve(JSON.parse(body));
        } catch (e) {
          reject(new Error(`bad /json/list: ${e.message}`));
        }
      });
    });
    req.on('error', reject);
    req.setTimeout(5000, () => req.destroy(new Error('timeout talking to CDP')));
  });
}

/** Polls until the CDP endpoint answers, i.e. until the browser is up. */
async function waitForBrowser(port, timeoutMs = 30000) {
  const deadline = Date.now() + timeoutMs;
  let lastErr;
  while (Date.now() < deadline) {
    try {
      return await listTargets(port);
    } catch (e) {
      lastErr = e;
      await sleep(300);
    }
  }
  throw new Error(`browser never came up on port ${port}: ${lastErr && lastErr.message}`);
}

function sleep(ms) {
  return new Promise((r) => setTimeout(r, ms));
}

/**
 * One connection to one target. Chromium only accepts one client per target
 * for most domains, so a caller that wants both Page and Runtime traffic should
 * reuse the same session rather than opening two.
 */
class Session {
  constructor(wsUrl) {
    this.wsUrl = wsUrl;
    this.nextId = 1;
    this.pending = new Map();
    this.events = new Map();
    this.ws = null;
  }

  connect() {
    return new Promise((resolve, reject) => {
      const ws = new WebSocket(this.wsUrl);
      this.ws = ws;
      ws.onopen = () => resolve(this);
      ws.onerror = (e) => reject(new Error(`ws error: ${e.message || e.type}`));
      ws.onmessage = (ev) => {
        const msg = JSON.parse(ev.data);
        if (msg.id !== undefined) {
          const p = this.pending.get(msg.id);
          if (!p) return;
          this.pending.delete(msg.id);
          if (msg.error) p.reject(new Error(JSON.stringify(msg.error)));
          else p.resolve(msg.result);
          return;
        }
        const handlers = this.events.get(msg.method);
        if (handlers) handlers.forEach((h) => h(msg.params));
      };
    });
  }

  /** Registers a listener for a CDP event; returns an unsubscribe function. */
  on(method, handler) {
    if (!this.events.has(method)) this.events.set(method, []);
    this.events.get(method).push(handler);
    return () => {
      const arr = this.events.get(method) || [];
      const i = arr.indexOf(handler);
      if (i >= 0) arr.splice(i, 1);
    };
  }

  /** Resolves once the event fires, or rejects on timeout. */
  once(method, timeoutMs = 30000) {
    return new Promise((resolve, reject) => {
      const off = this.on(method, (params) => {
        clearTimeout(timer);
        off();
        resolve(params);
      });
      const timer = setTimeout(() => {
        off();
        reject(new Error(`timed out waiting for ${method}`));
      }, timeoutMs);
    });
  }

  send(method, params = {}, timeoutMs = 30000) {
    const id = this.nextId++;
    const payload = JSON.stringify({ id, method, params });
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        this.pending.delete(id);
        reject(new Error(`CDP ${method} timed out after ${timeoutMs}ms`));
      }, timeoutMs);
      this.pending.set(id, {
        resolve: (r) => {
          clearTimeout(timer);
          resolve(r);
        },
        reject: (e) => {
          clearTimeout(timer);
          reject(e);
        },
      });
      this.ws.send(payload);
    });
  }

  /**
   * Evaluates an expression in the page and returns its value.
   *
   * Awaits promises, so callers can just `return fetch(...).then(r => r.text())`
   * and get the string back rather than a remote object handle.
   */
  async eval(expression, timeoutMs = 60000) {
    const res = await this.send(
      'Runtime.evaluate',
      {
        expression,
        awaitPromise: true,
        returnByValue: true,
        allowUnsafeEvalBlockedByCSP: true,
        userGesture: true,
      },
      timeoutMs
    );
    if (res.exceptionDetails) {
      const d = res.exceptionDetails;
      throw new Error(
        `page threw: ${d.text} ${d.exception ? d.exception.description || d.exception.value : ''}`
      );
    }
    return res.result ? res.result.value : undefined;
  }

  close() {
    if (this.ws) this.ws.close();
  }
}

/** Connects to the first page target whose URL matches `match`, or any page. */
async function attachToPage(port, match) {
  const targets = await listTargets(port);
  const pages = targets.filter((t) => t.type === 'page');
  if (!pages.length) throw new Error('no page targets; is the browser open?');
  const picked = (match && pages.find((p) => match.test(p.url))) || pages[0];
  const session = new Session(picked.webSocketDebuggerUrl);
  await session.connect();
  return { session, target: picked };
}

module.exports = { listTargets, waitForBrowser, attachToPage, Session, sleep };
