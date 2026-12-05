package mulin.tvdy.auth;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Pins the parsing half of {@link LoginStatusChecker}, which replaced a hidden
 * WebView that loaded {@code douyin.com/user/self} and scraped the DOM.
 * <p>
 * The two bodies below are the real response shapes, measured 2026-10-31:
 * the signed-out one by {@code tools/probe/ProfileSelfShape.java} (anonymous
 * {@code ttwid}, no session) and the signed-in one by the browser session probe
 * whose output is in {@code tools/webdriver/out/session-gate-*.json} (13810
 * bytes, {@code status_code=0}, {@code user=杰030217}).
 * <p>
 * The signed-out shape is the reason this test exists at all: at 343 bytes it is
 * far under {@code FeedApi}'s 512-byte {@code MIN_PLAUSIBLE_BODY}, so if this
 * check ever goes back to {@code FeedApi.requestBody} the transport will report
 * {@code blocked} and the app will say "verification failed" for a cookie that
 * is merely expired. That is a silent, plausible-looking regression, so the
 * distinction between "definitely signed out" (false) and "could not tell"
 * (null) is asserted directly.
 */
public class LoginStatusCheckerTest {

    /** The real signed-out body, verbatim (343 bytes; the ??????? is status_msg). */
    private static final String SIGNED_OUT =
            "{\"extra\":null,\"log_pb\":{\"impr_id\":\"202610311803503A43485653075C91B0DE\"},"
                    + "\"status_code\":8,\"status_msg\":\"?????\",\"user\":null,"
                    + "\"user_collect_count\":{\"log_pb\":{\"impr_id\":\"202610311803503A43485653075C91B0DE\"},"
                    + "\"status_code\":8,\"status_msg\":\"?????\"},"
                    + "\"user_watchlater_count\":{\"status_code\":0,\"status_msg\":\"\","
                    + "\"user_watchlater_count\":0}}";

    /** Trimmed to the fields this class reads, from the real signed-in body. */
    private static final String SIGNED_IN =
            "{\"status_code\":0,\"status_msg\":\"\",\"user\":{\"nickname\":\"杰030217\","
                    + "\"sec_uid\":\"MS4wLjABAAAAexample\",\"unique_id\":\"\","
                    + "\"avatar_thumb\":{\"uri\":\"100x100\",\"url_list\":"
                    + "[\"https://p3-pc.douyinpic.com/aweme/100x100/avatar.jpeg\"]},"
                    + "\"avatar_larger\":{\"url_list\":[\"https://p3-pc.douyinpic.com/avatar-larger.jpeg\"]}}}";

    @Test
    public void signedInBodyYieldsNicknameAndAvatar() {
        LoginStatusChecker.Verdict v = LoginStatusChecker.parse(SIGNED_IN);
        assertEquals(Boolean.TRUE, v.loggedIn);
        assertEquals("杰030217", v.nickname);
        assertEquals("https://p3-pc.douyinpic.com/aweme/100x100/avatar.jpeg", v.avatarUrl);
    }

    @Test
    public void signedOutBodyIsDefinitelyFalseNotNull() {
        LoginStatusChecker.Verdict v = LoginStatusChecker.parse(SIGNED_OUT);
        assertEquals("an expired cookie is a definite answer, not an unknown",
                Boolean.FALSE, v.loggedIn);
        assertNull(v.nickname);
        assertNull(v.avatarUrl);
    }

    /** The 7-byte block page is not JSON: unknown, so a live session is not torn down. */
    @Test
    public void blockPageIsUnknown() {
        LoginStatusChecker.Verdict v = LoginStatusChecker.parse("blocked");
        assertNull(v.loggedIn);
    }

    @Test
    public void malformedBodyIsUnknown() {
        assertNull(LoginStatusChecker.parse("{not json").loggedIn);
        assertNull(LoginStatusChecker.parse("").loggedIn);
    }

    /**
     * A status_code we have never seen, with a user object present. Must not be
     * reported as signed out - only status_code 8 (or a null user) means that.
     */
    @Test
    public void unexpectedStatusCodeWithUserIsUnknown() {
        LoginStatusChecker.Verdict v =
                LoginStatusChecker.parse("{\"status_code\":99,\"user\":{\"uid\":\"1\"}}");
        assertNull(v.loggedIn);
    }

    /**
     * status_code 0 but an empty nickname is an unobserved shape: not a usable
     * signed-in result, but also not the documented signed-out answer
     * (status_code 8 / null user). It must therefore be <em>unknown</em> rather
     * than a confident "signed out", so an odd response cannot log the user out.
     */
    @Test
    public void zeroStatusWithEmptyNicknameIsUnknownNotSignedOut() {
        LoginStatusChecker.Verdict v =
                LoginStatusChecker.parse("{\"status_code\":0,\"user\":{\"nickname\":\"\"}}");
        assertNull(v.loggedIn);
    }

    /** A session can be valid with no avatar; the nickname is what must survive. */
    @Test
    public void signedInWithoutAvatarStillReportsNickname() {
        LoginStatusChecker.Verdict v =
                LoginStatusChecker.parse("{\"status_code\":0,\"user\":{\"nickname\":\"n\"}}");
        assertEquals(Boolean.TRUE, v.loggedIn);
        assertEquals("n", v.nickname);
        assertNull(v.avatarUrl);
    }

    /** Reasonableness check on the measurement this class is built around. */
    @Test
    public void signedOutBodyIsUnderTheFeedApisBlockGate() {
        int len = SIGNED_OUT.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        assertTrue("signed-out body is " + len
                + " bytes; if this ever exceeds 512 the requestSmallBody seam may be removable",
                len < 512);
        assertNotNull(SIGNED_IN);
    }
}
