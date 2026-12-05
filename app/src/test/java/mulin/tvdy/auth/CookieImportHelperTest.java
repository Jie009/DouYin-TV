package mulin.tvdy.auth;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Pins the cookie-string handling of {@link CookieImportHelper}, which is the
 * only place a login enters the app.
 * <p>
 * The {@code Max-Age} assertion is the one that matters. The bug it guards
 * against was measured on the TV 2026-12-05: an imported session worked, then
 * was gone by the next cold start. Cause — a cookie written without
 * {@code Max-Age}/{@code Expires} is a <em>session</em> cookie, and Chromium
 * keeps those in memory only, never writing them to the on-disk store. It went
 * unnoticed while the pump WebView existed because after login it loaded
 * douyin.com and the page's own {@code Set-Cookie} refreshed the session into a
 * persistent one; the native transport loads no page, so nothing refreshed it
 * and the session evaporated. Nothing in the code looked wrong — only the
 * attribute was missing — which is exactly why it is asserted here rather than
 * left to review.
 */
public class CookieImportHelperTest {

    @Test
    public void everyCookieCarriesAnExpiry() {
        List<String> cookies = CookieImportHelper.persistableCookies(
                "sessionid=abc123; ttwid=1%7Cxyz; odin_tt=deadbeef");

        assertEquals(3, cookies.size());
        for (String cookie : cookies) {
            assertTrue("no Max-Age on: " + cookie, cookie.contains("Max-Age="));
            assertTrue("no Path on: " + cookie, cookie.contains("Path=/"));
        }
    }

    @Test
    public void valueContainingEqualsIsNotTruncated() {
        // Real douyin values (ttwid, msToken, signatures) are base64-ish and can
        // contain '='; splitting on the first '=' must keep the rest intact.
        List<String> cookies = CookieImportHelper.persistableCookies(
                "ttwid=1%7Cabc==; sessionid=xyz");

        assertTrue(cookies.get(0).startsWith("ttwid=1%7Cabc=="));
        assertTrue(cookies.get(1).startsWith("sessionid=xyz"));
    }

    @Test
    public void blankAndMalformedPairsAreDropped() {
        List<String> cookies = CookieImportHelper.persistableCookies(
                "  ; =novalue; sessionid=ok; novalue=  ;  spaced  =  v  ");

        // Only sessionid=ok and spaced=v survive.
        assertEquals(2, cookies.size());
        assertTrue(cookies.get(0).startsWith("sessionid=ok"));
        assertTrue(cookies.get(1).startsWith("spaced=v"));
    }

    @Test
    public void noCookiesFromEmptyOrGarbageInput() {
        assertTrue(CookieImportHelper.persistableCookies("").isEmpty());
        assertTrue(CookieImportHelper.persistableCookies("not a cookie at all").isEmpty());
    }

    @Test
    public void sessionIdDetectionDoesNotMatchALongerName() {
        // A cookie merely *starting* with "sessionid" must not count as the
        // session cookie — only the exact name does.
        List<String> cookies = CookieImportHelper.persistableCookies("sessionidfoo=bar");
        assertEquals(1, cookies.size());
        assertFalse(cookies.get(0).startsWith("sessionid="));
    }
}
