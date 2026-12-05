import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Answers the one question that decides whether the whole app can drop the
 * WebView: which of the remaining endpoints still work UNSIGNED.
 *
 * The pump reaches creator post / likes / history / collections through
 * injected JS that can call the page's own signer (a_bogus/X-Bogus). If those
 * endpoints require a sign, they cannot move to FeedApi and the WebView has to
 * stay for them. This probe fetches a real sec_uid and cursor from a live feed,
 * then hits each endpoint the way FeedApi would - unsigned, Referer-gated - and
 * reports status + item count.
 */
public final class UnsignedProbe {

    public static void main(String[] args) throws Exception {
        Map<String, String> jar = new LinkedHashMap<>();
        HostSweep.register(jar);

        // 1. A feed page: gives us a real sec_uid and the session cookies.
        HostSweep.Resp feed = HostSweep.fetch(HostSweep.BASE + "/aweme/v1/web/tab/feed/?"
                + "device_platform=webapp&aid=6383&channel=channel_pc_web"
                + "&version_code=170400&version_name=17.4.0&platform=PC"
                + "&count=12&refresh_index=2", jar, true);
        System.out.println("feed status=" + feed.status + " len=" + feed.len);

        String secUid = null, awemeId = null;
        try {
            org.json.JSONObject root = new org.json.JSONObject(feed.body);
            org.json.JSONArray items = root.optJSONArray("aweme_list");
            if (items != null && items.length() > 0) {
                org.json.JSONObject it = items.getJSONObject(0);
                awemeId = it.optString("aweme_id", null);
                org.json.JSONObject author = it.optJSONObject("author");
                if (author != null) secUid = author.optString("sec_uid", null);
            }
        } catch (Exception e) {
            System.out.println("feed parse failed: " + e);
        }
        System.out.println("secUid=" + (secUid == null ? "?" : secUid.substring(0, Math.min(24, secUid.length())) + "...")
                + " awemeId=" + awemeId);

        // 2. Every endpoint the WebView currently owns, asked unsigned.
        if (secUid != null) {
            String[] paths = {
                    "/aweme/v1/web/aweme/post/?device_platform=webapp&aid=6383"
                            + "&sec_user_id=" + URLEncoder.encode(secUid, "UTF-8")
                            + "&max_cursor=0&count=18&publish_video_strategy_type=2",
            };
            for (String p : paths) probe("creator-post", p, jar, false);
        }

        String[] simple = {
                "/aweme/v1/web/aweme/favorite/?device_platform=webapp&aid=6383"
                        + "&count=18&max_cursor=0&min_cursor=0",
                "/aweme/v1/web/history/read/?device_platform=webapp&aid=6383"
                        + "&count=20&max_cursor=0",
                "/aweme/v1/web/collects/list/?device_platform=webapp&aid=6383"
                        + "&count=20&cursor=0",
                "/aweme/v1/web/user/profile/self/?device_platform=webapp&aid=6383",
        };
        for (String p : simple) probe(p.substring(p.indexOf("/aweme") + 1, p.indexOf('?')), p, jar, false);

        // 3. reportPlay - POST, the one the pump does with the page's own fetch.
        if (awemeId != null) {
            String path = "/aweme/v1/web/aweme/stats/?device_platform=webapp&aid=6383";
            String body = "item_id=" + URLEncoder.encode(awemeId, "UTF-8")
                    + "&aweme_type=0&tab_type=0&play_delta=1&pre_item_playtime=1000";
            probePost("reportPlay(stats)", path, body, jar);
        }
    }

    static void probe(String label, String path, Map<String, String> jar, boolean post) {
        try {
            HostSweep.Resp r = HostSweep.fetch(HostSweep.BASE + path, jar, true);
            System.out.println(String.format("  %-16s status=%-4d len=%-7d %s",
                    label, r.status, r.len, summarize(r.body)));
        } catch (Exception e) {
            System.out.println("  " + label + " EXC " + e);
        }
    }

    static void probePost(String label, String path, String body, Map<String, String> jar) {
        try {
            HostSweep.Resp r = HostSweep.fetch(HostSweep.BASE + path, jar, true, "POST", body, null);
            System.out.println(String.format("  %-16s status=%-4d len=%-7d %s",
                    label, r.status, r.len, summarize(r.body)));
        } catch (Exception e) {
            System.out.println("  " + label + " EXC " + e);
        }
    }

    /** Pull the item count and any error string out of a JSON body. */
    static String summarize(String body) {
        if (body == null || body.isEmpty()) return "";
        try {
            org.json.JSONObject o = new org.json.JSONObject(body);
            StringBuilder sb = new StringBuilder();
            for (String k : new String[]{"aweme_list", "data", "collects_list", "mix_list"}) {
                if (o.has(k) && o.opt(k) instanceof org.json.JSONArray) {
                    sb.append(k).append('=').append(o.optJSONArray(k).length()).append(' ');
                }
            }
            for (String k : new String[]{"status_code", "status_msg", "message"}) {
                if (o.has(k)) sb.append(k).append('=').append(o.optString(k)).append(' ');
            }
            return sb.toString().trim();
        } catch (Exception e) {
            return body.substring(0, Math.min(80, body.length())).replaceAll("\\s+", " ");
        }
    }
}
