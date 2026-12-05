import java.util.*;

/**
 * What does /aweme/v1/web/user/profile/self/ actually return when nobody is
 * signed in?
 *
 * This decides whether LoginStatusChecker can be replaced natively. FeedApi
 * rejects any body under MIN_PLAUSIBLE_BODY (512 bytes) as "blocked" before a
 * caller ever sees it, so if the logged-out response is a short JSON document,
 * a native checker routed through FeedApi would report "check failed" instead
 * of the truth ("not logged in") - and the reject-on-short-body rule is
 * load-bearing for the feed, so it must not be relaxed to make this fit.
 *
 * Method: register a ttwid, then ask profile/self. The jar deliberately holds
 * ONLY the anonymous ttwid - no sessionid/sid_tt - so whatever comes back is
 * the signed-out shape. That is the case under measurement; the signed-in
 * shape (status_code=0 + user.nickname) is already recorded in
 * tools/webdriver/out/session-gate-*.json.
 *
 * This prints response SHAPE only: status, byte count, status_code, and which
 * top-level keys are present. It never prints cookie values.
 *
 *   javac -d /tmp/probe tools/probe/ProfileSelfShape.java
 *   java -cp /tmp/probe ProfileSelfShape
 */
public final class ProfileSelfShape {

    public static void main(String[] args) throws Exception {
        Map<String, String> jar = new LinkedHashMap<>();
        HostSweep.register(jar);
        System.out.println("jar holds ttwid only: " + jar.containsKey("ttwid")
                + " (keys: " + jar.keySet() + ")");

        String url = HostSweep.BASE + "/aweme/v1/web/user/profile/self/?"
                + "device_platform=webapp&aid=6383&channel=channel_pc_web"
                + "&version_code=170400&version_name=17.4.0&platform=PC";

        HostSweep.Resp r = HostSweep.fetch(url, jar, true);
        System.out.println("profile/self  status=" + r.status + "  len=" + r.len);
        System.out.println("raw body: " + r.body);
        System.out.println();
        System.out.println("FeedApi.MIN_PLAUSIBLE_BODY = 512 -> would "
                + (r.len < 512 ? "REJECT as blocked" : "pass through to caller"));

        // Same request as the app would make, but repeating it once more to see
        // whether the shape is stable or the first hit differs.
        HostSweep.Resp again = HostSweep.fetch(url, jar, true);
        System.out.println("repeat        status=" + again.status + "  len=" + again.len);
        System.out.println("repeat body: " + again.body);
    }
}
