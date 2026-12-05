package mulin.tvdy.auth;

import android.webkit.CookieManager;

import mulin.tvdy.DouyinConstants;

/**
 * The app's only login method: driving douyin's real web login page from a
 * WebView isn't viable at all - it's a JS-rendered page guarded by a
 * slide-to-verify anti-bot captcha that a headless, never-shown WebView has
 * no way to solve - so instead this lets the user log in once in any
 * ordinary browser they already have on a computer, copy the raw Cookie
 * header/{@code document.cookie} string out of that already-authenticated
 * session via the browser's own dev tools, and paste it in here. Applying it
 * this way never touches douyin.com from this app at all, so it can't trip
 * that same verification.
 */
public final class CookieImportHelper {

    private CookieImportHelper() {
    }

    /**
     * Turns an imported cookie into a persistent one.
     * <p>
     * {@code Max-Age} in seconds, one year out — long enough that it never
     * lapses while a user might still be using the app, short enough to be a
     * normal cookie rather than an obvious outlier. {@code Path=/} so it covers
     * every douyin endpoint, not just the root. See {@link #apply} for why the
     * expiry matters at all.
     */
    private static final String PERSIST_ATTRS = "; Max-Age=31536000; Path=/";

    /**
     * Parses a "name=value; name2=value2" cookie string - the same format
     * shown by a browser's "Cookie" request header or {@code document.cookie}
     * - and writes each pair into the process-wide {@link CookieManager} for
     * {@link DouyinConstants#FEED_URL}, exactly as if a real login had just
     * happened - the pump WebView shares this same process-wide
     * {@link CookieManager}, so it picks these up on its next request.
     *
     * @return {@code true} only if the pasted string actually contained a
     * non-empty {@code sessionid} - the one cookie douyin needs to treat a
     * session as signed-in - so an empty paste, garbage text, or a
     * logged-out session's cookies is rejected up front rather than
     * silently "succeeding" into a still-anonymous session.
     */
    public static boolean apply(String rawCookieHeader) {
        if (rawCookieHeader == null) return false;
        String trimmedInput = rawCookieHeader.trim();
        if (trimmedInput.isEmpty()) return false;

        CookieManager cookieManager = CookieManager.getInstance();
        cookieManager.setAcceptCookie(true);
        boolean sawNonEmptySessionId = false;
        for (String cookie : persistableCookies(trimmedInput)) {
            cookieManager.setCookie(DouyinConstants.FEED_URL, cookie);
            if (cookie.startsWith("sessionid=")) sawNonEmptySessionId = true;
        }
        cookieManager.flush();
        return sawNonEmptySessionId;
    }

    /**
     * Splits a pasted {@code "name=value; name2=value2"} header into the exact
     * {@code Set-Cookie}-style strings to hand {@link CookieManager#setCookie},
     * each carrying {@link #PERSIST_ATTRS}.
     * <p>
     * Pure and Android-free so {@code CookieImportHelperTest} can pin the two
     * things that actually went wrong in the field: that a value containing
     * {@code =} is not truncated at the first one, and that every emitted cookie
     * carries a {@code Max-Age} — the difference between a cookie that survives
     * a cold start and one that silently evaporates.
     *
     * @return one {@code "name=value; Max-Age=…; Path=/"} string per usable
     *         pair, in input order; empty pairs and pairs with no {@code =} or
     *         an empty name/value are dropped.
     */
    static java.util.List<String> persistableCookies(String rawCookieHeader) {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (String pair : rawCookieHeader.split(";")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) continue;
            String name = pair.substring(0, eq).trim();
            String value = pair.substring(eq + 1).trim();
            if (name.isEmpty() || value.isEmpty()) continue;
            out.add(name + "=" + value + PERSIST_ATTRS);
        }
        return out;
    }

    /**
     * Logs out by wiping every cookie the process-wide {@link CookieManager}
     * holds (sessionid, ttwid, etc.), reverting to the same blank slate as a
     * fresh install. Nukes the whole cookie jar rather than picking out just
     * douyin.com's cookies: this app never talks to any other origin (see
     * {@link DouyinConstants}), so there's nothing else in there to preserve.
     */
    public static void clear() {
        CookieManager cookieManager = CookieManager.getInstance();
        cookieManager.removeAllCookies(null);
        cookieManager.flush();
    }
}
