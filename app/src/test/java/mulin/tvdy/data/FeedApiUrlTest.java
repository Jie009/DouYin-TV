package mulin.tvdy.data;

import org.junit.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Guards the two measured rules that make {@link FeedApi} work, both of which
 * are silent when broken — the server answers HTTP 200 either way, so a
 * regression here shows up as an intermittent {@code 403} in the field rather
 * than a failing build.
 * <p>
 * Measured on the TV 2026-10-29 (see {@code capture/probe_timestamp_gate.js}):
 * any request carrying {@code timestamp} made Argus validate the signature and
 * reject it — {@code 403 Blocked by ArgusSecurityPlugin Sign Invalid} — for
 * signed/fresh, signed/stale, and <em>unsigned</em>/stale alike. So the
 * absence of these params is a correctness requirement, not a style choice.
 */
public class FeedApiUrlTest {

    private static Map<String, String> params() {
        Map<String, String> p = new LinkedHashMap<>();
        p.put("device_platform", "webapp");
        p.put("aid", "6383");
        p.put("count", "10");
        p.put("refresh_index", "1");
        return p;
    }

    @Test
    public void buildsPathWithQuery() {
        String url = FeedApi.buildUrl("/aweme/v1/web/tab/feed/", params());
        assertTrue(url.startsWith("https://www.douyin.com/aweme/v1/web/tab/feed/?"));
        assertTrue(url.contains("device_platform=webapp"));
        assertTrue(url.contains("aid=6383"));
    }

    @Test
    public void neverSendsTimestampOrSignature() {
        String url = FeedApi.buildUrl("/aweme/v1/web/tab/feed/", params());
        assertFalse("timestamp triggers Argus signature validation", url.contains("timestamp"));
        assertFalse("a_bogus must not appear on a self-built request", url.contains("a_bogus"));
        assertFalse("X-Bogus must not appear on a self-built request", url.contains("X-Bogus"));
        assertFalse("x-secsdk-web-signature must not appear", url.contains("secsdk"));
    }

    /** A param whose value is null is dropped rather than sent as "null". */
    @Test
    public void skipsNullValues() {
        Map<String, String> p = params();
        p.put("sec_user_id", null);
        String url = FeedApi.buildUrl("/aweme/v1/web/aweme/post/", p);
        assertFalse(url.contains("sec_user_id"));
        assertTrue(url.contains("count=10"));
    }

    @Test
    public void encodesValuesNeedingEscaping() {
        Map<String, String> p = new LinkedHashMap<>();
        p.put("sec_user_id", "MS4wLjABAAAA+/-=");
        String url = FeedApi.buildUrl("/aweme/v1/web/aweme/post/", p);
        // '+' and '/' and '=' must not survive raw, or the signature-shaped
        // sec_uid gets mangled in transit.
        assertTrue(url.contains("sec_user_id=MS4wLjABAAAA%2B%2F-%3D"));
    }

    @Test
    public void firstParamFollowsQuestionMarkWithNoLeadingAmpersand() {
        String url = FeedApi.buildUrl("/x/", params());
        assertTrue(url.contains("?device_platform="));
        assertFalse(url.contains("?&"));
    }

    /**
     * The endpoint {@code LoginStatusChecker} replaced its WebView with. If this
     * path is ever wrong the check silently reports "not logged in" and wipes a
     * working session's menu state, so the path itself is worth pinning.
     */
    @Test
    public void profileSelfUrlHitsTheUnsignedSelfEndpoint() {
        String url = FeedApi.profileSelfUrl();
        assertTrue(url.startsWith("https://www.douyin.com/aweme/v1/web/user/profile/self/?"));
        // Same two rules as every other endpoint: identity comes from the cookie
        // jar, never from these params.
        assertFalse(url.contains("timestamp"));
        assertFalse(url.contains("a_bogus"));
        assertFalse(url.contains("uifid"));
    }
}
