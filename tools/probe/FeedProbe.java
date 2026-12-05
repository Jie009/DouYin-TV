import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;

/**
 * Off-device reproducer for the native-transport 403.
 *
 * Fetches a tab/feed page exactly as FeedApi does (unsigned, Referer-gated),
 * then replays the first play_addr URLs through the same header set that
 * DouyinHttpDataSource sends, and reports the status of each.
 *
 * If the CDN answers 403 for every candidate here too, the native-fetched URLs
 * are the problem and the WebView's identity (msToken/webid/signature) is what
 * makes the pump's URLs work.
 */
public final class FeedProbe {

    static final String BASE = "https://www.douyin.com";
    static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    // Cookie jar, filled by ensureIdentity() and every Set-Cookie seen.
    static final Map<String, String> JAR = new LinkedHashMap<>();

    public static void main(String[] args) throws Exception {
        String cookieArg = args.length > 0 ? args[0] : "";
        if (!cookieArg.isEmpty()) {
            for (String kv : cookieArg.split(";")) {
                int eq = kv.indexOf('=');
                if (eq > 0) JAR.put(kv.substring(0, eq).trim(), kv.substring(eq + 1).trim());
            }
        }
        System.out.println("jar in = " + JAR.keySet());

        if (!JAR.containsKey("ttwid")) {
            System.out.println("no ttwid; registering");
            ensureIdentity();
        }
        System.out.println("jar after identity = " + JAR.keySet());

        String minimal = "device_platform=webapp&aid=6383&channel=channel_pc_web"
                + "&version_code=170400&version_name=17.4.0&platform=PC"
                + "&count=12&refresh_index=2";
        // The pump's own client sends a large environment block. If the host
        // douyin hands back depends on it, that is the whole story: the feed
        // URL's host is per-request, and a wrong environment gets a dead one.
        String rich = minimal
                + "&pc_client_type=1&pc_libra_divert=Linux&update_version_code=170400"
                + "&support_h265=1&support_dash=1&cookie_enabled=true"
                + "&screen_width=960&screen_height=540&browser_language=en-US"
                + "&browser_platform=Linux%20i686&browser_name=Chrome&browser_version=131.0.0.0"
                + "&browser_online=true&engine_name=Blink&engine_version=131.0.0.0"
                + "&os_name=Windows&os_version=10&cpu_core_num=4&device_memory=2";

        String mode = args.length > 1 ? args[1] : "minimal";
        String params = "rich".equals(mode) ? rich : minimal;
        String feedUrl = BASE + "/aweme/v1/web/tab/feed/?" + params;

        Resp feed = get(feedUrl, null, true);
        System.out.println("FEED mode=" + mode + " status=" + feed.status + " len=" + feed.len);
        if (feed.status != 200 || feed.body == null || feed.body.length() < 512) {
            System.out.println("feed body: " + brief(feed.body));
            return;
        }
        Files.writeString(Paths.get("feed-" + mode + ".json"), feed.body);
        System.out.println("wrote feed-" + mode + ".json");

        System.out.println("play hosts: " + hostHistogram(feed.body));
        System.out.println("distinct hosts in body: " + allHosts(feed.body));

        List<String[]> pairs = extractAwemePlayUrls(feed.body, 12);
        System.out.println("candidates found: " + pairs.size());

        int okCount = 0;
        for (int i = 0; i < pairs.size(); i++) {
            String awemeId = pairs.get(i)[0];
            String u = pairs.get(i)[1];
            Resp r = get(u, awemeId, false);
            System.out.println("candidate[" + i + "] aweme=" + awemeId + " status=" + r.status
                    + " len=" + r.len + " url=" + shortUrl(u)
                    + (r.status != 200 ? " body=" + brief(r.body) : ""));
            if (r.status == 200 && r.len > 0) okCount++;
        }
        System.out.println("SUMMARY ok=" + okCount + "/" + pairs.size());
    }

    /** How many play-url entries sit on each host, for the first few items. */
    static String hostHistogram(String body) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        Matcher m = Pattern.compile("\"url_list\"\\s*:\\s*\\[\\s*\"(https?://[^/\"]+)").matcher(body);
        while (m.find()) {
            String host = m.group(1);
            counts.merge(host, 1, Integer::sum);
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Integer> e : counts.entrySet()) {
            if (sb.length() > 0) sb.append(", ");
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        return sb.toString();
    }

    /** Hosts that appear in a play_addr context specifically. */
    static String allHosts(String body) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        Matcher m = Pattern.compile("\"play_addr\"\\s*:\\s*\\{[^}]*?\"url_list\"\\s*:\\s*\\[\\s*\"https?://([^/\"]+)")
                .matcher(body);
        while (m.find()) counts.merge(m.group(1), 1, Integer::sum);
        return counts.toString();
    }

    // ---- identity ---------------------------------------------------------

    static void ensureIdentity() throws Exception {
        Resp page = get(BASE + "/", null, false);
        String nonce = page.cookies.get("__ac_nonce");
        System.out.println("nonce=" + (nonce == null ? "null" : "yes"));
        if (nonce == null) return;

        String body = "{\"region\":\"cn\",\"aid\":6383,\"needFid\":false,"
                + "\"service\":\"www.douyin.com\","
                + "\"migrate_info\":{\"ticket\":\"\",\"source\":\"node\"},"
                + "\"cbUrlProtocol\":\"https\",\"union\":true}";
        Map<String, String> extra = new LinkedHashMap<>();
        extra.put("Content-Type", "application/json");
        Resp reg = post("https://ttwid.bytedance.com/ttwid/union/register/",
                body, "__ac_nonce=" + nonce, extra);
        System.out.println("register status=" + reg.status);
        if (reg.cookies.containsKey("ttwid")) JAR.put("ttwid", reg.cookies.get("ttwid"));
    }

    // ---- http -------------------------------------------------------------

    static final class Resp {
        int status;
        String body;
        int len;
        Map<String, String> cookies = new LinkedHashMap<>();
        Map<String, String> headers = new LinkedHashMap<>();
    }

    static String cookieHeader() {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : JAR.entrySet()) {
            if (sb.length() > 0) sb.append("; ");
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        return sb.toString();
    }

    static Resp get(String url, String awemeId, boolean apiHeaders) throws Exception {
        return request(url, "GET", null, cookieHeader(), Collections.emptyMap(), apiHeaders, awemeId);
    }

    static Resp post(String url, String body, String cookie,
                     Map<String, String> extra) throws Exception {
        return request(url, "POST", body, cookie, extra, false, null);
    }

    static Resp request(String url, String method, String body, String cookie,
                        Map<String, String> extra, boolean apiHeaders, String awemeId) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(30000);
        conn.setInstanceFollowRedirects(true);
        conn.setRequestMethod(method);

        if (apiHeaders) {
            conn.setRequestProperty("User-Agent", UA);
            conn.setRequestProperty("Referer", BASE + "/");
            conn.setRequestProperty("Accept", "application/json, text/plain, */*");
            conn.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en-US;q=0.8");
        } else if (awemeId != null) {
            // Playback headers, mirroring DouyinConstants.buildPlaybackRequestHeaders.
            conn.setRequestProperty("User-Agent", UA);
            conn.setRequestProperty("Referer", BASE + "/video/" + awemeId);
            conn.setRequestProperty("Origin", BASE);
            conn.setRequestProperty("Accept", "*/*");
            conn.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en-US;q=0.8");
        } else {
            conn.setRequestProperty("User-Agent", UA);
            conn.setRequestProperty("Accept", "text/html,application/xhtml+xml,*/*");
        }
        for (Map.Entry<String, String> e : extra.entrySet()) {
            conn.setRequestProperty(e.getKey(), e.getValue());
        }
        if (cookie != null && !cookie.isEmpty()) conn.setRequestProperty("Cookie", cookie);

        if (body != null) {
            conn.setDoOutput(true);
            conn.getOutputStream().write(body.getBytes(StandardCharsets.UTF_8));
        }

        Resp r = new Resp();
        r.status = conn.getResponseCode();
        InputStream in = r.status >= 400 ? conn.getErrorStream() : conn.getInputStream();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (in != null) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) >= 0) out.write(buf, 0, n);
            in.close();
        }
        byte[] bytes = out.toByteArray();
        r.len = bytes.length;
        r.body = new String(bytes, StandardCharsets.UTF_8);

        for (Map.Entry<String, List<String>> e : conn.getHeaderFields().entrySet()) {
            if (e.getKey() == null) continue;
            r.headers.put(e.getKey(), e.getValue().isEmpty() ? "" : e.getValue().get(0));
            if ("set-cookie".equalsIgnoreCase(e.getKey())) {
                for (String v : e.getValue()) {
                    int semi = v.indexOf(';');
                    String kv = semi > 0 ? v.substring(0, semi) : v;
                    int eq = kv.indexOf('=');
                    if (eq > 0) r.cookies.put(kv.substring(0, eq).trim(), kv.substring(eq + 1).trim());
                }
            }
        }
        conn.disconnect();
        return r;
    }

    // ---- url extraction ---------------------------------------------------

    /** Pulls (aweme_id, play_addr.url_list[0]) for each aweme_list entry. */
    static List<String[]> extractAwemePlayUrls(String body, int max) {
        List<String[]> out = new ArrayList<>();
        // Locate each aweme_id, then the next play_addr url_list after it. The
        // feed is a flat list so this pairing is reliable for a probe.
        Matcher m = Pattern.compile(
                "\"aweme_id\"\\s*:\\s*\"(\\d+)\""
                        + "(?:(?!\"aweme_id\").)*?"
                        + "\"play_addr\"\\s*:\\s*\\{[^}]*?\"url_list\"\\s*:\\s*\\[\\s*\"([^\"]+)\"")
                .matcher(body);
        while (m.find() && out.size() < max) {
            String id = m.group(1);
            String u = m.group(2).replace("\\/", "/");
            boolean dup = false;
            for (String[] p : out) if (p[0].equals(id)) dup = true;
            if (!dup) out.add(new String[]{id, u});
        }
        return out;
    }

    static String shortUrl(String u) {
        int q = u.indexOf('?');
        String base = q > 0 ? u.substring(0, q) : u;
        String sig = param(u, "signature");
        String br = param(u, "br");
        String tk = param(u, "tk");
        return base + " [br=" + br + " tk=" + tk + " sig="
                + (sig.isEmpty() ? "" : sig.substring(0, Math.min(24, sig.length()))) + "]";
    }

    static String param(String url, String name) {
        Matcher m = Pattern.compile("[?&]" + name + "=([^&]*)").matcher(url);
        return m.find() ? m.group(1) : "";
    }

    static String brief(String s) {
        if (s == null) return "";
        String f = s.replaceAll("\\s+", " ").trim();
        return f.length() > 200 ? f.substring(0, 200) : f;
    }
}
