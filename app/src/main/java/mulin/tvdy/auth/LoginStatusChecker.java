package mulin.tvdy.auth;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONObject;

import java.util.concurrent.atomic.AtomicBoolean;

import mulin.tvdy.data.FeedApi;

/**
 * One-shot check of whether the Cookie currently sitting in the process-wide
 * {@code CookieManager} (applied via {@link CookieImportHelper}) is actually
 * accepted by douyin's own servers as a real signed-in session - not just
 * whether it merely *contained* a non-empty {@code sessionid} string, which
 * is all {@link CookieImportHelper} itself can verify from the pasted text
 * alone. A stale, revoked, or mistyped session id would still pass that
 * check, so it's not a trustworthy "am I really logged in?" signal by itself.
 * <p>
 * <b>Native since 2026-10-31.</b> This used to load
 * {@code douyin.com/user/self} in a throwaway hidden WebView, wait for it to
 * render, and scrape the nickname out of the DOM - which meant a Chromium boot
 * plus a full page load, on the startup path, purely to read two fields. It now
 * asks {@code /aweme/v1/web/user/profile/self/} directly through
 * {@link FeedApi}, the same unsigned, {@code Referer}-carrying request the feed
 * already uses. Responses are ~14KB and arrive on the same worker thread as the
 * feed, with no WebView involved.
 * <p>
 * The endpoint was chosen because, unlike the account <em>list</em> endpoints
 * (likes, collections, creator posts), it is not behind the signature gate:
 * measured 2026-10-31 in a real session it returned {@code status_code=0} with
 * the real nickname, unsigned and with no {@code uifid}. Signed out it returns
 * {@code status_code=8} and {@code user=null} rather than refusing - a definite
 * answer, which is exactly what this class needs to distinguish "cookie is dead"
 * from "check could not run". Full evidence in
 * {@code docs/webview-removal-plan.md}.
 * <p>
 * <b>Why not reuse the pump's WebView</b> (the original reasoning, still worth
 * keeping): navigating it away from the feed URL and back would disrupt
 * whatever pagination state it was mid-flight on. That concern is now moot -
 * there is no WebView - but the same principle is why this goes through
 * {@link FeedApi} rather than through any player-side transport.
 */
public final class LoginStatusChecker {

    private static final String TAG = "LoginStatus";

    /**
     * The signed-out response is a 343-byte {@code status_code=8} document, and
     * the signed-in one ~14KB - both far below {@code FeedApi}'s 512-byte
     * {@code MIN_PLAUSIBLE_BODY}, which exists to catch the 7-byte {@code blocked}
     * page on <em>feed</em> requests. So this deliberately uses
     * {@link FeedApi#requestSmallBody} and interprets {@code status_code} here,
     * rather than letting the transport misclassify an honest signed-out answer
     * as a rejection. Measured 2026-10-31:
     * {@code tools/probe/ProfileSelfShape.java}.
     */
    private static final int STATUS_NOT_LOGGED_IN = 8;

    /**
     * Mirrors the old WebView path's budget for the same question. Kept as a
     * named constant rather than folded into {@link FeedApi}'s own read timeout
     * so the two can move independently: this one is a UI deadline (the cookie
     * handoff overlay shows "verifying…" until it fires), not a transport limit.
     */
    private static final long TIMEOUT_MS = 12_000;

    public interface Callback {
        /**
         * @param loggedIn  douyin's servers accepted the current cookie as a
         *                  live session
         * @param nickname  the signed-in account's display name if {@code loggedIn}, else {@code null}
         * @param avatarUrl that account's avatar image URL if {@code loggedIn},
         *                  else {@code null} - the account's own {@code avatar_*},
         *                  so unlike the old DOM scrape this is the real field
         *                  rather than a "largest roughly-square image" guess
         */
        void onResult(boolean loggedIn, String nickname, String avatarUrl);

        /** The check never produced a usable answer within {@link #TIMEOUT_MS}. */
        void onCheckFailed();
    }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final AtomicBoolean finished = new AtomicBoolean(false);

    /**
     * Runs the check and reports the verdict on the main thread.
     * <p>
     * Took no {@code Activity}/{@code ViewGroup} even when it did need a WebView
     * to attach one to, so callers never had anything to pass; now it needs no
     * Android view at all.
     */
    public void check(Callback callback) {
        // Deadline first, so a worker that never reports still resolves the
        // caller's UI. Matches the old WebView path's TIMEOUT_MS behaviour.
        handler.postDelayed(() -> finishFailed(callback), TIMEOUT_MS);

        String url = FeedApi.profileSelfUrl();
        boolean dispatched = FeedApi.requestSmallBody(url, new FeedApi.BodyCallback() {
            @Override
            public void onBody(String requested, String body) {
                handler.post(() -> parseAndFinish(body, callback));
            }

            @Override
            public void onFailed(String reason, boolean blocked) {
                // Includes FeedApi.REASON_BUSY: the feed owns the single worker,
                // so a check racing a feed page is a "could not run", not a
                // verdict on the cookie. Reporting it as failure is what keeps
                // the handoff overlay from declaring a good cookie dead.
                Log.w(TAG, "profile/self check failed: " + reason
                        + (blocked ? " (blocked)" : ""));
                handler.post(() -> finishFailed(callback));
            }
        });

        if (!dispatched) {
            // requestSmallBody reports through the callback in every path that
            // returns false, but guard anyway: a silent no-op here would hang
            // the handoff overlay until the deadline.
            Log.w(TAG, "profile/self check not dispatched");
        }
    }

    /**
     * The three-valued answer this check can give. {@code loggedIn == null} means
     * "could not tell", which is deliberately distinct from {@code false}: only a
     * definite {@code false} may tear down a working session's UI.
     */
    static final class Verdict {
        /** {@code TRUE} signed in, {@code FALSE} definitively signed out, {@code null} unknown. */
        final Boolean loggedIn;
        final String nickname;
        final String avatarUrl;
        /** Why this was unknown, for the caller to log; {@code null} when it wasn't. */
        final String reason;

        private Verdict(Boolean loggedIn, String nickname, String avatarUrl, String reason) {
            this.loggedIn = loggedIn;
            this.nickname = nickname;
            this.avatarUrl = avatarUrl;
            this.reason = reason;
        }

        static Verdict unknown(String reason) { return new Verdict(null, null, null, reason); }
        static Verdict in(String nickname, String avatarUrl) {
            return new Verdict(Boolean.TRUE, nickname, avatarUrl, null);
        }
        static Verdict out() { return new Verdict(Boolean.FALSE, null, null, null); }
    }

    /**
     * Reads the verdict out of a {@code profile/self} body.
     * <p>
     * Deliberately a pure static function with <em>no Android types at all</em> -
     * not even {@code Log}, which is a throwing stub in local unit tests. That is
     * what lets {@code LoginStatusCheckerTest} pin both the signed-in and
     * signed-out shapes against the real responses measured on the TV. The caller
     * does the logging.
     */
    static Verdict parse(String body) {
        try {
            JSONObject root = new JSONObject(body);
            int code = root.optInt("status_code", -1);
            JSONObject user = root.optJSONObject("user");
            String nickname = user != null ? user.optString("nickname", null) : null;

            if (code == 0 && nickname != null && !nickname.isEmpty()) {
                return Verdict.in(nickname, firstUrl(user.optJSONObject("avatar_thumb")));
            }

            if (code == STATUS_NOT_LOGGED_IN || user == null) {
                return Verdict.out();
            }

            // Anything else is an answer we do not understand well enough to
            // call either way. Reporting "logged out" here would wipe a working
            // session's menu, so it is deliberately "unknown" instead.
            return Verdict.unknown("unexpected status_code=" + code);

        } catch (Exception e) {
            // A genuine "blocked" body is not JSON and lands here, as does any
            // malformed response.
            return Verdict.unknown("unparseable body: " + e);
        }
    }

    /**
     * Applies {@link #parse} to the callback. Runs on the main thread, so the
     * callback is delivered on the same thread the WebView path used.
     */
    private void parseAndFinish(String body, Callback callback) {
        if (finished.get()) return;
        Verdict verdict = parse(body);
        if (verdict.loggedIn == null) {
            Log.w(TAG, "profile/self inconclusive: " + verdict.reason);
            finishFailed(callback);
        } else if (verdict.loggedIn) {
            finishResult(callback, true, verdict.nickname, verdict.avatarUrl);
        } else {
            Log.d(TAG, "not logged in");
            finishResult(callback, false, null, null);
        }
    }

    /**
     * First URL out of a douyin {@code {url_list:[...]}} holder.
     * <p>
     * Same shape {@code FeedVideo.firstUrl} reads, reimplemented rather than
     * shared because that one is private to the feed's item parsing and this is
     * one field off a profile object.
     */
    private static String firstUrl(JSONObject holder) {
        if (holder == null) return null;
        org.json.JSONArray list = holder.optJSONArray("url_list");
        if (list == null || list.length() == 0) return null;
        String url = list.optString(0, null);
        return url == null || url.isEmpty() ? null : url;
    }

    private void finishResult(Callback callback, boolean loggedIn, String nickname, String avatarUrl) {
        if (!markFinished()) return;
        callback.onResult(loggedIn, nickname, avatarUrl);
    }

    private void finishFailed(Callback callback) {
        if (!markFinished()) return;
        callback.onCheckFailed();
    }

    /** @return {@code true} the first time this is called for this instance, {@code false} on every call after. */
    private boolean markFinished() {
        if (!finished.compareAndSet(false, true)) return false;
        handler.removeCallbacksAndMessages(null);
        return true;
    }
}
