package mulin.tvdy.data;

import android.content.Context;
import android.util.Log;

import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Persists the last good feed page as a playlist so a cold start can start
 * playing without booting douyin.com's SPA.
 * <p>
 * This exists because the pump's WebView path is the whole cold start: measured
 * on the TV, 12.6s of SPA bytecode boot plus ~19s waiting for the page to issue
 * its own signed feed XHR, before the app has anything to play. Meanwhile
 * {@code PlayerActivity.onCreate} already calls {@code startInitialPlayback()},
 * which only needs videos to already be in {@link FeedRepository}. If the
 * snapshot is on disk, that call succeeds immediately and the WebView never
 * blocks the first frame.
 * <p>
 * What is stored is the <em>distilled</em> form of each {@link FeedVideo} (see
 * its {@code toSnapshotJson}), not the raw response body. The raw body is ~145KB
 * per item of almost entirely unread fields, and re-parsing it cost a measured
 * 4.2s of the 7.8s cold start - 2.5s in {@code org.json} plus 1.8s re-deriving
 * URLs. The distilled form is a few KB per item and rebuilds each video by
 * filling in a constructor, so the whole read is a few tens of milliseconds.
 * <p>
 * The trade-off is that the CDN URLs are stored already <em>resolved</em>, so
 * their signatures are as old as the file. That is acceptable because expired
 * links are not fatal: playback falls back to the existing candidate-retry path,
 * and {@link #MAX_AGE_MS} bounds how stale the file can be before it is ignored
 * entirely and the network path is used.
 */
public final class FeedSnapshotStore {

    private static final String TAG = "FeedSnapshot";

    private static final String FILE_NAME = "feed-snapshot.json";
    /** Written alongside the snapshot so a torn write is detectable on read. */
    private static final String TMP_SUFFIX = ".tmp";

    /**
     * Bumped whenever the stored shape changes. A file carrying any other value
     * is discarded rather than parsed, so an upgrade never tries to read the
     * previous format with the current one's rules - including the v1 raw-item
     * bodies, which {@link FeedVideo#fromSnapshotJson} is not written for.
     */
    private static final int FORMAT_VERSION = 2;

    /**
     * Upgrade path for snapshots written before {@code pinned} existed: those
     * carry only signed CDN links, which expire within hours, so an old file is
     * worthless. A snapshot with pinned bytes (see {@link #pinnedItemKey}) is
     * aged out by {@link #MAX_PINNED_AGE_MS} instead.
     */
    private static final long MAX_URL_ONLY_AGE_MS = 6 * 60 * 60 * 1000L;

    /**
     * Age limit for a snapshot whose target video's bytes are on disk.
     * <p>
     * This used to be 6 hours for every snapshot, which is why the app was
     * always slow on the <em>next</em> boot: the user tested right after using
     * the app, then switched the TV off, and a day later the only file that
     * could skip the SPA was discarded as stale before it was ever read. The
     * bytes are what make the fast path work, and cached bytes do not expire
     * the way a signature does, so the limit only has to keep the feed from
     * being visibly ancient.
     */
    private static final long MAX_PINNED_AGE_MS = 7L * 24 * 60 * 60 * 1000L;

    /**
     * Keeps the file small enough to read on a CPU-starved box: this is far
     * more than {@code PRELOAD_AHEAD} needs to fill the first screen.
     */
    private static final int MAX_ITEMS = 20;

    /** Hard cap on what {@link #read} will load; a larger file is corrupt. */
    private static final long MAX_FILE_BYTES = 2 * 1024 * 1024;

    private static final AtomicBoolean WRITE_IN_FLIGHT = new AtomicBoolean(false);

    /**
     * The pin last written or read in this process, as
     * {@code <awemeId>\n<mediaKey>}.
     * <p>
     * The pump captures a fresh page every few videos and persists it through
     * {@link #write(Context, List)}, which knows nothing about the media cache.
     * Without carrying the pin forward, one such capture would erase the
     * prefetch's result - and the next cold start would go back to waiting on
     * a CDN fetch for a link that expired overnight.
     */
    @Nullable
    private static volatile Pin currentPin;

    /**
     * A video whose media is fully written to the disk cache, recorded in the
     * snapshot so the next launch can verify it without touching the file's
     * URLs (which will have expired).
     */
    public static final class Pin {
        public final String awemeId;
        /** {@code canonicalKey} of the video track. */
        public final String videoKey;
        @Nullable
        public final String audioKey;
        /** Bytes the prefetcher wrote; {@code 0} when unknown/legacy. */
        public final long videoBytes;
        public final long audioBytes;

        public Pin(String awemeId, String videoKey, @Nullable String audioKey,
                   long videoBytes, long audioBytes) {
            this.awemeId = awemeId;
            this.videoKey = videoKey;
            this.audioKey = audioKey;
            this.videoBytes = videoBytes;
            this.audioBytes = audioBytes;
        }
    }

    private FeedSnapshotStore() {
    }

    private static File file(Context context) {
        return new File(context.getApplicationContext().getFilesDir(), FILE_NAME);
    }

    /**
     * Reads the stored snapshot synchronously. Called once from
     * {@code PlayerActivity.onCreate} before the pump is started, so it must
     * stay cheap: the stored form is a few tens of KB and rebuilds each video
     * without any URL re-derivation.
     *
     * @return the stored videos, or {@code null} if there is none, it is stale,
     *         it is an older format, or it fails to parse.
     */
    public static List<FeedVideo> read(Context context) {
        return read(context, null);
    }

    /**
     * Whether the stored snapshot is one the cold start will actually use.
     * <p>
     * Deliberately answered by calling {@link #read} rather than by stat-ing the
     * file: the age limits are only half the rule, and the other half — a
     * URL-only snapshot being useless after a few hours — is decided from the
     * parsed contents. Asking here is what keeps this decision in one place.
     * <p>
     * This is the condition a background fetcher exists to clear, so it must
     * mean "the fast path will not fire", not "the file is old". A snapshot that
     * is present but whose target video did not survive the watched filter counts
     * as absent, because the launch that reads it falls back to the pump anyway.
     */
    public static boolean isUsable(Context context) {
        List<FeedVideo> videos = read(context);
        return videos != null && !videos.isEmpty();
    }

    /**
     * Reads the stored playlist, and reports the media key whose bytes were
     * pinned for this launch.
     *
     * @param pinnedKeyOut receives the stored pin, if any. The caller decides
     *                      whether it is still actually cached - that needs the
     *                      player's cache, which this package does not own.
     * @return the stored videos, or {@code null} if there is none, it is stale,
     *         it is an older format, or it fails to parse.
     */
    public static List<FeedVideo> read(Context context, @Nullable Pin[] pinOut) {
        File f = file(context);
        if (!f.isFile()) return null;

        long ageMs = System.currentTimeMillis() - f.lastModified();
        // Outer bound only. Whether the file is actually usable depends on
        // whether its target video's bytes are still on disk, and that is
        // decided once the file has been parsed - see below.
        if (ageMs > MAX_PINNED_AGE_MS || ageMs < 0) {
            Log.d(TAG, "snapshot stale (age=" + ageMs + "ms), ignoring");
            // Don't delete here: the pump may still be offline, and a stale
            // snapshot that still plays beats an empty screen. It is simply
            // not used to skip the network path.
            return null;
        }

        try {
            long t0 = System.nanoTime();
            byte[] bytes = readAll(f);
            long tRead = System.nanoTime();
            if (bytes.length == 0) return null;

            JSONObject root = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
            if (root.optInt("v", -1) != FORMAT_VERSION) {
                Log.d(TAG, "snapshot format v=" + root.optInt("v", -1) + ", discarding");
                //noinspection ResultOfMethodCallIgnored
                f.delete();
                return null;
            }
            List<FeedVideo> videos = deserialize(root.optJSONArray("items"));
            String pinnedKey = root.optString("pin", "");
            String pinnedId = root.optString("pinId", "");
            @Nullable String pinnedAudio = root.has("pinA") ? root.optString("pinA", "") : null;
            long pinnedVideoBytes = root.optLong("pinVB", 0);
            long pinnedAudioBytes = root.optLong("pinAB", 0);
            Pin storedPin = null;
            if (!pinnedKey.isEmpty() && !pinnedId.isEmpty()) {
                storedPin = new Pin(pinnedId, pinnedKey, pinnedAudio,
                        pinnedVideoBytes, pinnedAudioBytes);
                currentPin = storedPin;
            }
            long tParse = System.nanoTime();
            Log.d(TAG, "snapshot loaded items=" + (videos == null ? 0 : videos.size())
                    + " age=" + ageMs + "ms"
                    + " pinned=" + (pinnedKey.isEmpty() ? "no" : "yes")
                    + " bytes=" + bytes.length
                    + " fileMs=" + ((tRead - t0) / 1_000_000)
                    + " parseMs=" + ((tParse - tRead) / 1_000_000));

            // A URL-only snapshot is only good for the few hours its signature
            // lasts. With pinned bytes it stays usable until the outer bound.
            if (pinnedKey.isEmpty() && ageMs > MAX_URL_ONLY_AGE_MS) {
                Log.d(TAG, "snapshot has no pinned video and is older than "
                        + MAX_URL_ONLY_AGE_MS + "ms, ignoring");
                return null;
            }
            if (pinOut != null && pinOut.length > 0) {
                pinOut[0] = storedPin;
            }
            // The pinned item was written first by the prefetch path, but a
            // later capture may have re-ordered the list; hoist it so the cold
            // start opens on the one video that is guaranteed to play.
            return hoistPinned(videos, pinnedId.isEmpty() ? null : pinnedId);
        } catch (Exception e) {
            Log.w(TAG, "snapshot unreadable, discarding", e);
            // A corrupt file would otherwise fail on every launch.
            //noinspection ResultOfMethodCallIgnored
            f.delete();
            return null;
        }
    }

    /**
     * Stores the given videos for the next cold start.
     * <p>
     * Writes from a background thread and never from the caller's, because the
     * pump delivers this on the main thread while the user is waiting for the
     * first frame.
     */
    public static void write(Context context, List<FeedVideo> videos) {
        write(context, videos, (Pin) null);
    }

    /**
     * Stores the given videos for the next cold start.
     *
     * @param pin the video whose media is guaranteed to be on disk, or
     *            {@code null} to keep whatever pin is already recorded. A
     *            capture-driven write must not erase the prefetch's result -
     *            see {@link #currentPin}.
     */
    public static void write(Context context, List<FeedVideo> videos, @Nullable Pin pin) {
        if (videos == null || videos.isEmpty()) return;
        // A capture without a pin of its own must not silently drop the one
        // already on disk. The pinned item is moved to the front so the fast
        // path stays the first thing played.
        if (pin == null) pin = currentPin;
        if (pin != null) {
            int idx = indexOfAweme(videos, pin.awemeId);
            if (idx > 0) videos = hoist(videos, idx);
        }

        final Context app = context.getApplicationContext();
        // Snapshot the list on the caller's thread: the repository's copy is
        // free to be mutated (drained by the player) before the worker runs.
        final List<FeedVideo> copy = new ArrayList<>(videos);
        final Pin pinned = pin;
        // One write at a time; later captures win because they are newer, and a
        // dropped write only costs the next launch its fast path.
        if (!WRITE_IN_FLIGHT.compareAndSet(false, true)) return;
        if (pinned != null) currentPin = pinned;

        new Thread(() -> {
            // Trimming and serialising happen here, not in the caller: this is
            // invoked from the pump's main-thread capture handler, on top of the
            // video the user is watching.
            String payload = serialize(copy, pinned);
            commit(app, payload, copy.size(), pinned);
        }, "feed-snapshot-write").start();
    }

    /**
     * Writes a snapshot whose first item is already serialised.
     * <p>
     * For the prefetch path: that item's JSON was built on the prefetch thread,
     * and re-serialising it here would put a {@code toSnapshotJson} call back
     * on the main thread - the very cost the prefetch exists to avoid at
     * startup.
     *
     * @param firstJson the pinned video's {@code toSnapshotJson}, or
     *                  {@code null} to fall back to deriving it.
     */
    public static void writePrebuilt(Context context, FeedVideo first, @Nullable JSONObject firstJson,
                                     List<FeedVideo> rest, Pin pin) {
        if (first == null || pin == null) return;
        final Context app = context.getApplicationContext();
        final List<FeedVideo> copy = rest == null ? new ArrayList<>() : new ArrayList<>(rest);
        final JSONObject head = firstJson;
        final Pin pinned = pin;
        // Record the pin before contending for the write lock. The pump writes
        // a snapshot every few videos while this runs, and if it wins the lock
        // it must still see the pin and carry it into its own file - otherwise
        // the prefetch's whole result is lost to a concurrent capture.
        currentPin = pinned;
        if (!WRITE_IN_FLIGHT.compareAndSet(false, true)) {
            Log.d(TAG, "snapshot write busy, pin recorded for the next write");
            return;
        }

        new Thread(() -> {
            String payload;
            try {
                JSONArray items = new JSONArray();
                if (head != null) items.put(head);
                else items.put(first.toSnapshotJson());
                for (int i = 0; i < copy.size() && items.length() < MAX_ITEMS; i++) {
                    FeedVideo video = copy.get(i);
                    if (video == null || video.awemeId.equals(first.awemeId)) continue;
                    items.put(video.toSnapshotJson());
                }
                JSONObject root = new JSONObject();
                root.put("v", FORMAT_VERSION);
                putPin(root, pinned);
                root.put("items", items);
                payload = root.toString();
            } catch (Exception e) {
                Log.w(TAG, "snapshot serialise failed", e);
                WRITE_IN_FLIGHT.set(false);
                return;
            }
            commit(app, payload, copy.size() + 1, pinned);
        }, "feed-snapshot-write").start();
    }

    /** Atomic replace + logging, shared by both write paths. */
    private static void commit(Context app, String payload, int itemCount, @Nullable Pin pinned) {
        try {
            if (payload == null) {
                WRITE_IN_FLIGHT.set(false);
                return;
            }

            File tmp = new File(app.getFilesDir(), FILE_NAME + TMP_SUFFIX);
            try {
                try (FileOutputStream out = new FileOutputStream(tmp)) {
                    out.write(payload.getBytes(StandardCharsets.UTF_8));
                    out.getFD().sync();
                }
                // Atomic replace: a reader either sees the old file or the new
                // one, never a half-written snapshot.
                File dest = file(app);
                if (!tmp.renameTo(dest)) {
                    //noinspection ResultOfMethodCallIgnored
                    dest.delete();
                    if (!tmp.renameTo(dest)) {
                        Log.w(TAG, "snapshot rename failed");
                    }
                }
                Log.d(TAG, "snapshot saved items=" + itemCount
                        + " bytes=" + payload.length()
                        + " pinned=" + (pinned == null ? "no" : pinned));
            } catch (Exception e) {
                Log.w(TAG, "snapshot write failed", e);
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            } finally {
                WRITE_IN_FLIGHT.set(false);
            }
        } catch (Exception e) {
            Log.w(TAG, "snapshot commit failed", e);
            WRITE_IN_FLIGHT.set(false);
        }
    }

    /**
     * Serialises up to {@link #MAX_ITEMS} videos to the on-disk form.
     * <p>
     * Pure and {@code Context}-free so the format can be round-tripped in a
     * JVM unit test.
     *
     * @return the JSON text, or {@code null} if nothing survived the trim.
     */
    static String serialize(List<FeedVideo> videos) {
        return serialize(videos, (Pin) null);
    }

    /**
     * Serialises the playlist plus the pin describing the video whose bytes
     * are on disk, so a later read can tell "this will play from disk" apart
     * from "this is just a stale signature".
     */
    static String serialize(List<FeedVideo> videos, @Nullable Pin pin) {
        try {
            JSONArray items = new JSONArray();
            for (int i = 0; i < videos.size() && i < MAX_ITEMS; i++) {
                FeedVideo video = videos.get(i);
                if (video != null) items.put(video.toSnapshotJson());
            }
            if (items.length() == 0) return null;

            JSONObject root = new JSONObject();
            root.put("v", FORMAT_VERSION);
            putPin(root, pin);
            root.put("items", items);
            return root.toString();
        } catch (Exception e) {
            Log.w(TAG, "snapshot serialise failed", e);
            return null;
        }
    }

    private static void putPin(JSONObject root, @Nullable Pin pin) throws Exception {
        if (pin == null || pin.videoKey == null || pin.videoKey.isEmpty()) return;
        root.put("pin", pin.videoKey);
        root.put("pinId", pin.awemeId);
        if (pin.audioKey != null && !pin.audioKey.isEmpty()) root.put("pinA", pin.audioKey);
        if (pin.videoBytes > 0) root.put("pinVB", pin.videoBytes);
        if (pin.audioBytes > 0) root.put("pinAB", pin.audioBytes);
    }

    /** Package-private for {@code FeedSnapshotStoreTest}. */
    static List<FeedVideo> hoistPinned(List<FeedVideo> videos, String awemeId) {
        int at = indexOfAweme(videos, awemeId);
        return at > 0 ? hoist(videos, at) : videos;
    }

    /** @return index of {@code awemeId} in {@code videos}, or -1. */
    private static int indexOfAweme(List<FeedVideo> videos, String awemeId) {
        if (videos == null || awemeId == null) return -1;
        for (int i = 0; i < videos.size(); i++) {
            FeedVideo video = videos.get(i);
            if (video != null && awemeId.equals(video.awemeId)) return i;
        }
        return -1;
    }

    /** Copy of {@code videos} with index {@code at} moved to the front. */
    private static List<FeedVideo> hoist(List<FeedVideo> videos, int at) {
        if (at <= 0 || at >= videos.size()) return videos;
        List<FeedVideo> out = new ArrayList<>(videos.size());
        out.add(videos.get(at));
        for (int i = 0; i < videos.size(); i++) {
            if (i != at) out.add(videos.get(i));
        }
        return out;
    }

    /** Inverse of {@link #serialize}; {@code null} when nothing is playable. */
    static List<FeedVideo> deserialize(JSONArray items) {
        if (items == null) return null;
        List<FeedVideo> videos = new ArrayList<>(items.length());
        for (int i = 0; i < items.length(); i++) {
            FeedVideo video = FeedVideo.fromSnapshotJson(items.optJSONObject(i));
            if (video != null) videos.add(video);
        }
        return videos.isEmpty() ? null : videos;
    }

    private static byte[] readAll(File f) throws Exception {
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            long len = raf.length();
            if (len <= 0 || len > MAX_FILE_BYTES) return new byte[0];
            byte[] buf = new byte[(int) len];
            raf.readFully(buf);
            return buf;
        }
    }
}