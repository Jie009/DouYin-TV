package mulin.tvdy.player;

import android.content.Context;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.database.StandaloneDatabaseProvider;
import androidx.media3.datasource.cache.ContentMetadata;
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor;
import androidx.media3.datasource.cache.SimpleCache;

import java.io.File;

/**
 * Process-wide ExoPlayer media cache, keyed by the douyin CDN URLs the feed
 * handed us.
 * <p>
 * The cold-start budget the snapshot cannot cover is the network itself: even
 * with a signed URL already in hand, the first frame still waits on a CDN
 * connect plus the first segments. Measured on the TV that is ~1.4s of the
 * ~1.6s ExoPlayer span. Caching the bytes is the only way to remove it, and it
 * is what makes a true cold start land near a second.
 * <p>
 * Note what is cached is the <em>response body per URL</em>. Douyin's CDN links
 * are signed and short-lived, so a later launch usually presents a
 * freshly-signed URL for the same media and would miss a pure URL-keyed cache.
 * That is handled in {@link #canonicalKey}: the signature lives in the query
 * string, while the media identity lives in the path, so requests are rewritten
 * to a stripped, stable key before reaching the cache.
 */
@UnstableApi
public final class MediaCacheStore {

    private static final String TAG = "MediaCache";

    private static final String DIR = "media-cache";
    /**
     * Cap chosen for a TV with ~1.9GB RAM and modest internal storage: enough
     * for the first video plus its neighbours at 720p, small enough that the
     * evictor never has to fight the rest of the app for disk.
     */
    private static final long MAX_BYTES = 200L * 1024 * 1024;

    private static SimpleCache cache;

    /**
     * Diagnostic A/B switch, set from {@code am start --ez tvdy_no_media_cache
     * true}. Lets a single video be compared with and without the cache on the
     * same device, which is the only way to tell a cache-content problem from
     * anything else on screen.
     */
    private static volatile boolean disabled = false;

    private MediaCacheStore() {
    }

    public static void setDisabled(boolean value) {
        disabled = value;
    }

    public static boolean isDisabled() {
        return disabled;
    }

    /** Lazily built; the first caller may be a background preload thread. */
    @Nullable
    public static synchronized SimpleCache get(Context context) {
        if (disabled) return null;
        if (cache != null) return cache;
        try {
            File dir = new File(context.getApplicationContext().getCacheDir(), DIR);
            StandaloneDatabaseProvider dbProvider =
                    new StandaloneDatabaseProvider(context.getApplicationContext());
            cache = new SimpleCache(
                    dir,
                    new LeastRecentlyUsedCacheEvictor(MAX_BYTES),
                    dbProvider);
            Log.d(TAG, "media cache ready at " + dir);
        } catch (Exception e) {
            // A missing cache must never break playback, only slow the first frame.
            Log.w(TAG, "media cache unavailable", e);
        }
        return cache;
    }

    /**
     * Whether the media for this key is cached from offset 0 all the way to
     * the end of the object.
     * <p>
     * This is what decides if a cold start can play offline. A CDN signature
     * expires in hours, so the snapshot's URLs are worthless by the next boot,
     * but the <em>bytes</em> are not: playback asks the cache first under
     * {@link #canonicalKey} and, when this returns true, never opens the HTTP
     * source at all. A partially cached object (the common case - playback
     * only downloads what it plays) reports false, because the point of the
     * check is "will this play to the end without the network".
     *
     * @param key a {@link #canonicalKey} value
     */
    public static boolean isFullyCached(Context context, String key) {
        return isFullyCached(context, key, 0);
    }

    /**
     * Whether the media for this key is cached from offset 0 through the end
     * of the object, using a recorded byte count as the length.
     * <p>
     * The length has to be supplied by the caller: {@code CacheWriter} does not
     * persist content-length metadata for these CDN responses (verified on the
     * TV - a completed download still read back length -1), so asking the cache
     * for the length reports "not cached" for a fully downloaded video. The
     * prefetcher records what it wrote and that count is what survives in the
     * snapshot.
     *
     * @param expectedBytes bytes the download should have produced, or `0` to
     *                      fall back to whatever metadata the cache has.
     */
    public static boolean isFullyCached(Context context, String key, long expectedBytes) {
        SimpleCache cache = get(context);
        if (cache == null || key == null || key.isEmpty()) return false;
        try {
            long length = expectedBytes > 0
                    ? expectedBytes
                    : ContentMetadata.getContentLength(cache.getContentMetadata(key));
            // -1 means the length was never recorded (e.g. an open-ended
            // request), so "fully cached" cannot be established.
            if (length <= 0) return false;
            return cache.isCached(key, 0, length);
        } catch (Exception e) {
            Log.w(TAG, "cache probe failed for " + key, e);
            return false;
        }
    }

    /**
     * A cache key that survives re-signing.
     * <p>
     * Observed URL shape (from a captured feed):
     * <pre>
     * https://v5-dy-ov-experiment.zjcdn.com/4281c66192517c9342268c58626c8324/6ad77f21
     *     /video/tos/cn/tos-cn-vd-0026/8be43d39793b4eb5ba644bae1d70e5e3/media-video-avc1/?a=...
     * </pre>
     * The two leading path segments after the host are per-issue signing
     * material and change when the feed is re-fetched, as does the whole query
     * string ({@code dy_q}, {@code l}, {@code btag}, signatures). Everything
     * from {@code /video/tos/} onward identifies the actual content-addressed
     * file, so that is what the key is built from.
     * <p>
     * <b>Gateway URLs are the exception, and must be handled explicitly.</b>
     * {@code www.douyin.com/aweme/v1/play/?...} carries no {@code /video/tos/}
     * path at all, so the rule above would strip it to the bare endpoint and
     * collapse <em>every video in the feed onto one key</em> - serving one
     * video's bytes for another. Since {@code FeedVideo} now prefers the gateway
     * (see its {@code collectPlayUrls}), that would be the common case, not an
     * edge one. The media identity lives in the query instead: {@code video_id}
     * names the file and {@code file_id} the gear, and both were verified
     * unchanged across two feed fetches that re-signed everything else.
     * <p>
     * Falls back to the whole path when the marker is absent, so an unfamiliar
     * URL shape is still cached - just less likely to hit after a re-sign.
     */
    static String canonicalKey(String url) {
        if (url == null || url.isEmpty()) return url;
        int q = url.indexOf('?');
        String path = q > 0 ? url.substring(0, q) : url;

        if (path.endsWith("/aweme/v1/play/") || path.endsWith("/aweme/v1/play/dash/")) {
            return gatewayKey(url, path, q);
        }

        int marker = path.indexOf("/video/tos/");
        String stablePath = marker >= 0 ? path.substring(marker) : path;

        if (q <= 0) return stablePath;

        // Keep only params that name the media itself. The same path can carry
        // media-video-* and media-audio-* variants, which are entirely
        // different bytes and must not share an entry.
        StringBuilder extras = new StringBuilder();
        for (String param : url.substring(q + 1).split("&")) {
            if (param.startsWith("mime_type=") || param.startsWith("fid=")) {
                extras.append(extras.length() == 0 ? '?' : '&').append(param);
            }
        }
        return extras.length() == 0 ? stablePath : stablePath + extras;
    }

    /**
     * Cache key for a {@code /aweme/v1/play/} gateway URL: the endpoint plus the
     * two query params that identify what it will redirect to. {@code file_id}
     * is what separates gears - and the two halves of a split stream - while
     * {@code video_id} is shared by every gear of one aweme, so both are needed.
     * <p>
     * The path (not the full URL) is used as the endpoint so the progressive and
     * DASH gateways do not share an entry.
     */
    private static String gatewayKey(String url, String path, int q) {
        String videoId = null;
        String fileId = null;
        if (q > 0) {
            for (String param : url.substring(q + 1).split("&")) {
                if (param.startsWith("video_id=")) videoId = param;
                else if (param.startsWith("file_id=")) fileId = param;
            }
        }
        if (videoId == null && fileId == null) return path;
        return path + "?" + (videoId != null ? videoId : "")
                + (videoId != null && fileId != null ? "&" : "")
                + (fileId != null ? fileId : "");
    }
}
