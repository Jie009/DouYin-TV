package mulin.tvdy.player;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Maps play URLs to aweme ids so CDN requests can use a video-scoped Referer. */
final class DouyinPlaybackRegistry {

    private static final ConcurrentHashMap<String, String> URI_TO_AWEME = new ConcurrentHashMap<>();

    private DouyinPlaybackRegistry() {
    }

    static void register(String playUrl, String awemeId) {
        if (playUrl == null || playUrl.isEmpty() || awemeId == null || awemeId.isEmpty()) return;
        URI_TO_AWEME.put(playUrl, awemeId);
    }

    static String findAwemeId(String playUrl) {
        if (playUrl == null) return null;
        String exact = URI_TO_AWEME.get(playUrl);
        if (exact != null) return exact;
        // Redirects / signed query reshuffles may not match the registered string.
        for (Map.Entry<String, String> e : URI_TO_AWEME.entrySet()) {
            if (samePlayResource(e.getKey(), playUrl)) {
                return e.getValue();
            }
        }
        return null;
    }

    /**
     * The {@code /aweme/v1/play/} redirector is the same path for
     * <em>every</em> video, so the path-only fallback below must not be applied
     * to it: two different videos' gateway URLs would "match" and the second
     * would be served the first's awemeId, i.e. the wrong Referer. Their
     * identity is in the query instead — {@code video_id} names the file and
     * {@code file_id} the gear.
     */
    private static boolean samePlayResource(String a, String b) {
        if (a == null || b == null) return false;
        if (a.equals(b)) return true;
        if (isGatewayPath(a) || isGatewayPath(b)) {
            String videoA = queryParam(a, "video_id");
            String videoB = queryParam(b, "video_id");
            String fileA = queryParam(a, "file_id");
            String fileB = queryParam(b, "file_id");
            return !videoA.isEmpty() && videoA.equals(videoB)
                    && !fileA.isEmpty() && fileA.equals(fileB);
        }
        String pathA = pathOnly(a);
        String pathB = pathOnly(b);
        if (!pathA.isEmpty() && pathA.equals(pathB)) return true;
        String fidA = queryParam(a, "fid");
        String fidB = queryParam(b, "fid");
        return !fidA.isEmpty() && fidA.equals(fidB)
                && pathA.contains("media-") == pathB.contains("media-");
    }

    private static boolean isGatewayPath(String url) {
        String path = pathOnly(url);
        return path.endsWith("/aweme/v1/play/") || path.endsWith("/aweme/v1/play/dash/");
    }

    private static String pathOnly(String url) {
        int scheme = url.indexOf("://");
        int start = scheme >= 0 ? url.indexOf('/', scheme + 3) : 0;
        if (start < 0) return url;
        int q = url.indexOf('?', start);
        return q > start ? url.substring(start, q) : url.substring(start);
    }

    private static String queryParam(String url, String name) {
        int start = url.indexOf(name + "=");
        if (start < 0) return "";
        start += name.length() + 1;
        int end = url.indexOf('&', start);
        return end > start ? url.substring(start, end) : url.substring(start);
    }
}
