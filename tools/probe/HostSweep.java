import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.*;

/**
 * Fresh ttwid per request, no cookie reuse: does the douyinvod host douyin
 * hands back depend on the identity, or is it just a per-request lottery?
 *
 * Each round registers a new ttwid and asks feed-page-2 for the play hosts in
 * the same URL "slot" (play_addr.url_list[0] of the first item). It never
 * downloads media - only the feed JSON, which is ~0.5MB.
 */
public final class HostSweep {

    static final String BASE = "https://www.douyin.com";
    static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    static final int ROUNDS = 8;

    public static void main(String[] args) throws Exception {
        int rounds = args.length > 0 ? Integer.parseInt(args[0]) : ROUNDS;
        Map<String, Integer> hostCounts = new LinkedHashMap<>();
        for (int r = 1; r <= rounds; r++) {
            Map<String, String> jar = new LinkedHashMap<>();
            String nonce = register(jar);
            String feedUrl = BASE + "/aweme/v1/web/tab/feed/?"
                    + "device_platform=webapp&aid=6383&channel=channel_pc_web"
                    + "&version_code=170400&version_name=17.4.0&platform=PC"
                    + "&count=12&refresh_index=" + (2 + r);

            Resp feed = fetch(feedUrl, jar, true);
            if (feed.status != 200 || feed.body == null || feed.body.length() < 512) {
                System.out.println("round " + r + " FEED status=" + feed.status
                        + " len=" + feed.len + " body=" + brief(feed.body));
                continue;
            }
            List<String[]> pairs = plays(feed.body, 3);
            StringBuilder line = new StringBuilder("round " + r + " nonce=" + nz(nonce) + "  ");
            Set<String> hosts = new LinkedHashSet<>();
            for (String[] p : pairs) {
                String host = p[1].split("/")[2];
                hosts.add(host);
                hostCounts.merge(host, 1, Integer::sum);
                line.append(host).append(' ');
            }
            System.out.println(line);
        }
        System.out.println("HOST TOTALS " + hostCounts);
    }

    static String nz(String s) { return s == null || s.isEmpty() ? "-" : "y"; }

    static String register(Map<String, String> jar) throws Exception {
        Resp page = fetch(BASE + "/", jar, false);
        String nonce = jar.get("__ac_nonce");
        if (nonce == null) return null;
        String body = "{\"region\":\"cn\",\"aid\":6383,\"needFid\":false,"
                + "\"service\":\"www.douyin.com\","
                + "\"migrate_info\":{\"ticket\":\"\",\"source\":\"node\"},"
                + "\"cbUrlProtocol\":\"https\",\"union\":true}";
        Resp reg = fetch("https://ttwid.bytedance.com/ttwid/union/register/", jar, false,
                "POST", body, "__ac_nonce=" + nonce);
        if (reg.cookies.containsKey("ttwid")) jar.put("ttwid", reg.cookies.get("ttwid"));
        return nonce;
    }

    static final class Resp {
        int status; String body; int len;
        Map<String, String> cookies = new LinkedHashMap<>();
    }

    static Resp fetch(String url, Map<String, String> jar, boolean api) throws Exception {
        return fetch(url, jar, api, "GET", null, null);
    }

    static Resp fetch(String url, Map<String, String> jar, boolean api,
                      String method, String body, String extraCookie) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(30000);
        conn.setInstanceFollowRedirects(true);
        conn.setRequestMethod(method);
        conn.setRequestProperty("User-Agent", UA);
        if (api) {
            conn.setRequestProperty("Referer", BASE + "/");
            conn.setRequestProperty("Accept", "application/json, text/plain, */*");
        } else {
            conn.setRequestProperty("Accept", "text/html,application/xhtml+xml,*/*");
        }
        StringBuilder ck = new StringBuilder();
        for (Map.Entry<String, String> e : jar.entrySet()) {
            if (ck.length() > 0) ck.append("; ");
            ck.append(e.getKey()).append('=').append(e.getValue());
        }
        if (extraCookie != null) {
            if (ck.length() > 0) ck.append("; ");
            ck.append(extraCookie);
        }
        if (ck.length() > 0) conn.setRequestProperty("Cookie", ck.toString());
        if (body != null) {
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.getOutputStream().write(body.getBytes(StandardCharsets.UTF_8));
        }
        Resp r = new Resp();
        r.status = conn.getResponseCode();
        InputStream in = r.status >= 400 ? conn.getErrorStream() : conn.getInputStream();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (in != null) {
            byte[] buf = new byte[8192]; int n;
            while ((n = in.read(buf)) >= 0) out.write(buf, 0, n);
            in.close();
        }
        byte[] bytes = out.toByteArray();
        r.len = bytes.length;
        r.body = new String(bytes, StandardCharsets.UTF_8);
        for (Map.Entry<String, List<String>> e : conn.getHeaderFields().entrySet()) {
            if (e.getKey() == null || !"set-cookie".equalsIgnoreCase(e.getKey())) continue;
            for (String v : e.getValue()) {
                int semi = v.indexOf(';');
                String kv = semi > 0 ? v.substring(0, semi) : v;
                int eq = kv.indexOf('=');
                if (eq > 0) {
                    String name = kv.substring(0, eq).trim();
                    String val = kv.substring(eq + 1).trim();
                    jar.put(name, val);
                    r.cookies.put(name, val);
                }
            }
        }
        conn.disconnect();
        return r;
    }

    static List<String[]> plays(String body, int max) {
        List<String[]> out = new ArrayList<>();
        Matcher m = Pattern.compile(
                "\"aweme_id\"\\s*:\\s*\"(\\d+)\""
                        + "(?:(?!\"aweme_id\").)*?"
                        + "\"play_addr\"\\s*:\\s*\\{[^}]*?\"url_list\"\\s*:\\s*\\[\\s*\"([^\"]+)\"")
                .matcher(body);
        while (m.find() && out.size() < max) out.add(new String[]{m.group(1), m.group(2).replace("\\/", "/")});
        return out;
    }

    static String brief(String s) {
        if (s == null) return "";
        String f = s.replaceAll("\\s+", " ").trim();
        return f.length() > 160 ? f.substring(0, 160) : f;
    }
}
