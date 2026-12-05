package mulin.tvdy.player;

import android.content.Context;
import android.util.Log;

import androidx.annotation.Nullable;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.cache.ContentMetadata;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.datasource.cache.CacheDataSource;
import androidx.media3.datasource.cache.CacheWriter;
import androidx.media3.datasource.cache.SimpleCache;

import java.util.concurrent.atomic.AtomicBoolean;

import mulin.tvdy.DouyinConstants;
import mulin.tvdy.StartupTrace;
import mulin.tvdy.data.FeedVideo;

/**
 * Downloads one video's media into {@link MediaCacheStore} so the next cold
 * start can play it without the network.
 * <p>
 * This closes the gap the snapshot alone cannot: a snapshot only carries
 * <em>signed URLs</em>, and those expire ({@code dy_q} in the query, tested at
 * 403 "time expired" four days later). Playback itself only downloads the
 * seconds it actually shows, so a video watched halfway was only ever half on
 * disk, and the next boot's first video - a different object anyway - had
 * nothing cached at all. Measured on the TV, that meant a cold start waited
 * 1-14s on a CDN fetch even with a snapshot, or fell all the way back to the
 * 30s+ SPA boot.
 * <p>
 * So the last thing a session does while the user watches one video is pull
 * the <em>whole</em> of another into the cache, and only once that completes is
 * the next snapshot written - which is what lets
 * {@link mulin.tvdy.data.FeedSnapshotStore} promise a pinned first item.
 * <p>
 * Deliberately single-flight and background: it must never compete with the
 * video on screen for the TV's link, and a half-finished download is simply
 * retried next session rather than repaired. Failures are non-events - the
 * next launch falls back to the snapshot URL and then the pump, exactly as
 * before.
 */
@UnstableApi
final class MediaPrefetcher {

    private static final String TAG = "MediaPrefetch";

    /**
     * Cap on how much one video may cost the cache. A 720p clip here is a few
     * MB; anything past this is either a long video or a mis-sized response,
     * and evicting the rest of the cache for it would be worse than the slow
     * start it is trying to fix.
     */
    private static final long MAX_BYTES = 40L * 1024 * 1024;

    /** Only one download at a time, for the reason in the class comment. */
    private static final AtomicBoolean IN_FLIGHT = new AtomicBoolean(false);

    private MediaPrefetcher() {
    }

    /** The result of a successful prefetch, as written into the snapshot. */
    static final class Pinned {
        final FeedVideo video;
        /** {@link MediaCacheStore#canonicalKey} of the video track. */
        final String videoKey;
        /** Canonical key of the audio track, or {@code null} for muxed streams. */
        @Nullable
        final String audioKey;

        /** Snapshot form of the video, built on the prefetch thread. */
        @Nullable
        private final org.json.JSONObject snapshotJson;
        /** Bytes the download wrote per key, so startup can verify without ContentMetadata. */
        final long videoBytes;
        final long audioBytes;

        Pinned(FeedVideo video, String videoKey, @Nullable String audioKey,
               long videoBytes, long audioBytes) {
            this.video = video;
            this.videoKey = videoKey;
            this.audioKey = audioKey;
            this.videoBytes = videoBytes;
            this.audioBytes = audioBytes;
            org.json.JSONObject json = null;
            try {
                json = video.toSnapshotJson();
            } catch (Exception e) {
                Log.w(TAG, "cannot snapshot pinned video", e);
            }
            this.snapshotJson = json;
        }

        /**
         * The key whose presence alone proves the pair is on disk. For split
         * playback the video track is larger and slower to fetch, so it is the
         * honest one to test; muxed has only the one object.
         */
        String primaryKey() {
            return videoKey;
        }

        /** Snapshot-stored description of this pin. */
        mulin.tvdy.data.FeedSnapshotStore.Pin toPin(String awemeId) {
            return new mulin.tvdy.data.FeedSnapshotStore.Pin(
                    awemeId, videoKey, audioKey, videoBytes, audioBytes);
        }

        /** Pre-built snapshot form, or {@code null} if it could not be built. */
        @Nullable
        org.json.JSONObject snapshotJson() {
            return snapshotJson;
        }
    }

    /**
     * Starts caching {@code video} in the background and reports the result on
     * {@code onDone}, which runs on the prefetch thread - callers must post to
     * the main thread themselves.
     *
     * @return {@code false} if a prefetch is already running (the caller should
     *         keep its own fallback in place).
     */
    static boolean prefetch(Context context, FeedVideo video, OnDone onDone) {
        if (video == null || onDone == null) return false;
        if (!IN_FLIGHT.compareAndSet(false, true)) {
            Log.d(TAG, "prefetch busy, skipping " + video.awemeId);
            return false;
        }
        final Context app = context.getApplicationContext();
        new Thread(() -> {
            Pinned pinned = null;
            try {
                pinned = run(app, video);
            } catch (Exception e) {
                Log.w(TAG, "prefetch failed for " + video.awemeId, e);
            } finally {
                IN_FLIGHT.set(false);
            }
            onDone.onDone(pinned);
        }, "media-prefetch").start();
        return true;
    }

    /** Blocking download of both tracks; returns only when both are on disk. */
    @Nullable
    private static Pinned run(Context context, FeedVideo video) {
        SimpleCache cache = MediaCacheStore.get(context);
        if (cache == null) return null;

        FeedVideo.SplitPlayUrl split = preferredSplit(video);
        String videoUrl;
        String audioUrl = null;
        if (split != null) {
            videoUrl = split.videoUrl;
            audioUrl = split.audioUrl;
        } else {
            videoUrl = video.playUrl;
            if (videoUrl == null || videoUrl.isEmpty()) return null;
        }

        long t0 = android.os.SystemClock.uptimeMillis();
        long videoBytes = download(cache, context, videoUrl, video.awemeId);
        if (videoBytes <= 0) return null;

        String audioKey = null;
        long audioBytes = 0;
        if (audioUrl != null) {
            audioBytes = download(cache, context, audioUrl, video.awemeId);
            audioKey = MediaCacheStore.canonicalKey(audioUrl);
            // Both tracks or neither: a half-cached pair starts playback and
            // then stalls with picture or sound missing.
            if (audioBytes <= 0) {
                Log.d(TAG, "prefetch incomplete audio key=" + audioKey);
                return null;
            }
        }

        // Record the byte counts rather than asking the cache to prove
        // completeness: CacheWriter does not reliably persist a content length
        // for these responses, so isCached(key, 0, length) cannot be trusted.
        // The startup check compares these against getCachedBytes instead.
        String key = MediaCacheStore.canonicalKey(videoUrl);
        long ms = android.os.SystemClock.uptimeMillis() - t0;
        Log.i(TAG, "prefetch done awemeId=" + video.awemeId
                + " bytes=" + (videoBytes + audioBytes) + " ms=" + ms + " key=" + key);
        StartupTrace.mark("prefetch: next video cached ("
                + (videoBytes + audioBytes) / 1024 + "KB, " + ms + "ms)");
        return new Pinned(video, key, audioKey, videoBytes, audioBytes);
    }

    /**
     * The split pair playback itself would pick: AVC before HEVC, since the
     * cached bytes are useless if the decoder on this box cannot show them.
     */
    static FeedVideo.SplitPlayUrl pickPreferredSplit(FeedVideo video) {
        return preferredSplit(video);
    }

    @Nullable
    private static FeedVideo.SplitPlayUrl preferredSplit(FeedVideo video) {
        if (video == null || !video.hasSplitStream()) return null;
        boolean hevcOk = HevcCapability.isSupported();
        FeedVideo.SplitPlayUrl hevcCandidate = null;
        for (FeedVideo.SplitPlayUrl split : video.splitCandidates) {
            if (split == null) continue;
            if (split.hevc) {
                if (hevcOk && hevcCandidate == null) hevcCandidate = split;
                continue;
            }
            return split;
        }
        return hevcCandidate;
    }

    /**
     * Pulls the whole object into the cache.
     *
     * @return bytes now cached, or 0 on failure.
     */
    private static long download(SimpleCache cache, Context context, String url, String awemeId) {
        String key = MediaCacheStore.canonicalKey(url);
        try {
            long already = cache.getCachedBytes(key, 0, Long.MAX_VALUE);
            if (already > MAX_BYTES) return already;

            DefaultHttpDataSource.Factory upstream = new DefaultHttpDataSource.Factory()
                    .setUserAgent(DouyinConstants.DESKTOP_USER_AGENT)
                    .setAllowCrossProtocolRedirects(true);
            CacheDataSource source = new CacheDataSource.Factory()
                    .setCache(cache)
                    .setUpstreamDataSourceFactory(upstream)
                    .setCacheKeyFactory(uri -> MediaCacheStore.canonicalKey(uri.toString()))
                    .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
                    .createDataSource();

            DataSpec spec = new DataSpec.Builder()
                    .setUri(url)
                    .setKey(key)
                    .setHttpRequestHeaders(DouyinConstants.buildPlaybackRequestHeaders(awemeId))
                    .build();
            new CacheWriter(source, spec, null, null).cache();
            long cached = cache.getCachedBytes(key, 0, Long.MAX_VALUE);
            Log.d(TAG, "download key=" + key + " bytes=" + cached
                    + " len=" + ContentMetadata.getContentLength(cache.getContentMetadata(key)));
            return cached;
        } catch (Exception e) {
            // A dead signature here is expected when the user lingers on the
            // last video; the next session simply has nothing pinned.
            Log.d(TAG, "download failed for " + FeedVideo.shortUrl(url) + ": " + e);
            return 0;
        }
    }

    interface OnDone {
        void onDone(@Nullable Pinned pinned);
    }
}
