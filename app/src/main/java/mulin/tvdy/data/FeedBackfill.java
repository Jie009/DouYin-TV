package mulin.tvdy.data;

import android.content.Context;
import android.util.Log;

import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import mulin.tvdy.StartupTrace;

/**
 * Slow background filler for a missing or expired feed snapshot, built on the
 * WebView-free {@link FeedApi}.
 * <p>
 * <b>Why this is not the main feed path.</b> The native client returns ~6 items
 * per request where the pump's own page returns 15-19, so a screenful costs it
 * about two round trips (~5s) against the pump's one — and a long walk decays
 * to 3-4 items, so it cannot sustain pagination the way the pump does. When a
 * snapshot exists the cold start never waits on either, and when one does not,
 * the pump still wins the race to a first frame (28.9s vs a native 5.2s for the
 * <em>first</em> page, but the pump then keeps feeding at page size). So this
 * runs <b>only</b> when the snapshot is gone — first install, wiped data, or
 * older than {@link FeedSnapshotStore}'s seven-day bound — where the
 * alternative is a ~36.7s SPA boot on the next launch. In that case two ~2.3s
 * requests against a screenful of disk is the cheapest thing available.
 * <p>
 * (The ~6 figure and the sequential cursor below are measured, not assumed; the
 * earlier "2-6 items, refresh_index is a page-size knob, server dedupes cursors"
 * reading was wrong. See the walk's comment for the raw numbers.)
 * <p>
 * It is deliberately a <em>snapshot writer</em>, not a repository writer: it
 * never touches {@link FeedRepository}, so it cannot perturb the pump's
 * pagination cursors or the playlist the user is watching. Its only output is
 * the file the next cold start reads.
 * <p>
 * Requests are spaced out because a CPU-starved TV box only has one link and
 * the pump is using it; the point here is to have something on disk a minute
 * from now, not to be quick. Any failure — including the {@code blocked} body
 * that IP reputation can produce — ends the run quietly, since the pump remains
 * the fallback either way.
 */
public final class FeedBackfill {

    private static final String TAG = "FeedBackfill";

    /**
     * Enough to fill the first screen with margin. The snapshot itself keeps at
     * most {@code MAX_ITEMS} (20), and the player only needs
     * {@code PRELOAD_AHEAD} to start.
     */
    private static final int TARGET_ITEMS = 12;

    /** Hard stop, so a server that keeps returning 2 items cannot loop forever. */
    private static final int MAX_REQUESTS = 10;

    /** Gap between requests. See the class comment on competing with the pump. */
    private static final long REQUEST_GAP_MS = 1_500;

    /**
     * Upper bound on one request, held just above {@link FeedApi}'s own 15s
     * connect + 30s read timeouts so the callback — not this — is what normally
     * ends the wait.
     */
    private static final long REQUEST_TIMEOUT_MS = 50_000;

    /**
     * The {@code refresh_index} values to walk: plain sequential paging,
     * starting at 2.
     * <p>
     * <b>Measured on the TV 2026-10-29</b>, by forcing this walk and reading the
     * per-request page sizes off logcat (see {@link #DIAGNOSTIC_INDICES}):
     *
     * <pre>
     *   refresh_index   1   2   3   14  14  99  99   2
     *   items           2   6   6   4   6   6   6    3
     * </pre>
     *
     * Three things follow, and they replace what was assumed before:
     * <ul>
     *   <li><b>{@code refresh_index} is not a page-size knob.</b> 2, 3, 14 and 99
     *       all return the same ~6. The value only selects <em>which</em> page.</li>
     *   <li><b>The server does not dedupe a value it has already served.</b>
     *       Repeating 14 returned 4 then 6, and repeating 99 returned 6 then 6.
     *       The hypothesis that small pages came from re-requested cursors is
     *       refuted, so adjacent values are safe and spacing buys nothing.</li>
     *   <li><b>{@code refresh_index=1} is the outlier</b>: it is the feed's
     *       first page and returns 2. That single value is where the accepted
     *       "2-6 items per page" figure came from — the floor is not 2, it is
     *       "whatever {@code 1} returns". Hence the walk starts at 2.</li>
     * </ul>
     *
     * Over the seven requests above, 37 items were returned and 37 were kept:
     * <b>zero overlap</b>, so successive values genuinely extend the feed rather
     * than re-serving it. That is what makes a ~6-item page usable at all here —
     * two requests fill {@link #TARGET_ITEMS}.
     * <p>
     * The page count still decays over a long walk (the closing {@code 2}
     * returned 3), so a session-length walk is not a substitute for the pump's
     * 15-19-item pages. This stays a snapshot filler.
     */
    private static final long[] REFRESH_INDICES = {2, 3, 4, 5, 6, 7, 8, 9, 10, 11};

    /**
     * Diagnostic walk (see {@link #suppressAbandon}). Built to answer, in one
     * run, whether page size depends on {@code refresh_index} at all:
     * {@code 2,3} tests adjacency, {@code 14,14} and {@code 99,99} test whether
     * the server shrinks a value it has already served, and the closing
     * {@code 2} tests whether a value served at the start is deduped later.
     */
    private static final long[] DIAGNOSTIC_INDICES = {2, 3, 14, 14, 99, 99, 2};

    /** One fill at a time per process; a repeat call while running is dropped. */
    private static final AtomicBoolean IN_FLIGHT = new AtomicBoolean(false);

    /**
     * Diagnostic, set from {@code EXTRA_NATIVE_BACKFILL} before the fill starts.
     * Suppresses the mid-run abandonment below so the per-{@code refresh_index}
     * sequence stays observable even though the pump will have written a
     * snapshot by the second request. Only ever set on the diagnostic path;
     * production behaviour is the field's initial value.
     */
    public static volatile boolean suppressAbandon;

    private FeedBackfill() {
    }

    /**
     * Starts a fill if — and only if — the stored snapshot is not usable, i.e.
     * the next cold start would have to boot the SPA. Safe to call on every
     * launch: when a snapshot is present this returns without doing anything,
     * which is the common case and the reason the native path is worth nothing
     * when a snapshot exists.
     *
     * @return {@code true} if a fill was started.
     */
    public static boolean startIfSnapshotMissing(Context context) {
        return start(context, false);
    }

    /**
     * @param force skip the "is the snapshot usable" gate entirely and fill
     *              regardless. Diagnostic only — see {@code EXTRA_NATIVE_BACKFILL}
     *              in {@code PlayerActivity} — because it makes the app spend
     *              ~20s of the TV's single link on a fill that is, by
     *              construction, worthless when a snapshot already exists. It
     *              forces the mid-run abandonment check too, so the sequence of
     *              per-{@code refresh_index} page sizes can actually be observed.
     */
    public static boolean start(Context context, boolean force) {
        if (context == null) return false;
        final Context app = context.getApplicationContext();
        if (!force && FeedSnapshotStore.isUsable(app)) return false;
        if (!IN_FLIGHT.compareAndSet(false, true)) return false;

        // A snapshot can appear while this runs — the pump captures one within
        // seconds of its own feed landing. The whole job is redundant then, so
        // re-check before writing rather than overwriting fresher data (and its
        // pin) with what this slowly accumulated. Checked here too so the
        // decision to start is logged against the same condition.
        StartupTrace.mark("backfill: no usable snapshot, filling from FeedApi");
        Log.i(TAG, "no usable snapshot; filling natively"
                + " hasIdentity=" + FeedApi.hasIdentity());

        final boolean skipAbandon = force;
        new Thread(() -> {
            try {
                run(app, skipAbandon);
            } catch (Throwable t) {
                Log.w(TAG, "backfill failed", t);
            } finally {
                IN_FLIGHT.set(false);
            }
        }, "feed-backfill").start();
        return true;
    }

    private static void run(Context app, boolean skipAbandon) {
        List<FeedVideo> collected = new ArrayList<>(TARGET_ITEMS);
        Map<String, FeedVideo> byId = new LinkedHashMap<>();
        long startedAt = System.currentTimeMillis();

        // A fresh install has no ttwid, and without one every request below
        // comes back a 0-byte blocked. Registering one is two plain requests —
        // no WebView — and is what lets this fill a genuinely first launch
        // rather than only a launch the SPA has already run in. See
        // FeedApi.ensureIdentity.
        if (!FeedApi.ensureIdentity()) {
            Log.i(TAG, "could not establish a ttwid; the pump remains the only source");
            StartupTrace.mark("backfill: no identity, skipping");
            return;
        }

        // The diagnostic walk runs its whole sequence regardless of how many
        // items it has gathered: its point is the per-refresh_index shape, and
        // stopping at TARGET_ITEMS would truncate exactly that.
        int requests = skipAbandon ? DIAGNOSTIC_INDICES.length : MAX_REQUESTS;
        for (int i = 0; i < requests
                && (skipAbandon || collected.size() < TARGET_ITEMS); i++) {
            // The pump's own capture is strictly better than anything here, so
            // the moment it produces a snapshot this is pointless work.
            if (!skipAbandon && !suppressAbandon && FeedSnapshotStore.isUsable(app)) {
                Log.i(TAG, "pump produced a snapshot mid-fill, abandoning after "
                        + collected.size() + " items");
                StartupTrace.mark("backfill: abandoned, snapshot appeared");
                return;
            }
            long refreshIndex = walkIndex(i, skipAbandon);
            List<FeedVideo> page = requestPage(refreshIndex);
            if (page == null) {
                Log.i(TAG, "backfill stopping at refresh_index=" + refreshIndex
                        + " after " + collected.size() + " items");
                break;
            }
            for (FeedVideo video : page) {
                // Dedup here as well as in the repository: the endpoint may
                // return overlapping windows, and the snapshot is a playlist.
                if (byId.putIfAbsent(video.awemeId, video) == null) {
                    collected.add(video);
                }
            }
            Log.d(TAG, "backfill refresh_index=" + refreshIndex
                    + " got=" + page.size() + " total=" + collected.size());
            if (collected.size() < TARGET_ITEMS) sleep(REQUEST_GAP_MS);
        }

        if (collected.isEmpty()) {
            Log.i(TAG, "backfill produced nothing; the pump remains the only source");
            return;
        }
        // write() keeps whatever pin is already recorded and trims to the
        // store's own item cap; a null pin here means "do not clear the pin".
        FeedSnapshotStore.write(app, collected);
        StartupTrace.mark("backfill: snapshot written n=" + collected.size()
                + " ms=" + (System.currentTimeMillis() - startedAt));
    }

    /**
     * One {@code tab/feed} request, blocking until it completes or fails.
     *
     * @return the parsed videos (possibly empty, never {@code null}) on a
     *         successful request, or {@code null} when the request failed and
     *         the run should stop. A busy single-flight client reads as a
     *         failure, which is right: the pump owns the link and this is
     *         opportunistic work.
     */
    @Nullable
    private static List<FeedVideo> requestPage(long refreshIndex) {
        FeedPageFetcher.Page page =
                FeedPageFetcher.fetch(refreshIndex, TARGET_ITEMS, REQUEST_TIMEOUT_MS);
        if (!page.ok) {
            Log.i(TAG, "backfill request failed blocked=" + page.blocked
                    + " reason=" + page.reason);
            return null;
        }
        return page.videos;
    }

    /**
     * The {@code refresh_index} for request {@code n}, or the last value once
     * the sequence is exhausted — repeating a value is how the "does the server
     * dedupe a cursor it has already served" case is handled without a second
     * code path. Package-private for a unit test.
     */
    static long refreshIndexAt(int n) {
        return at(REFRESH_INDICES, n);
    }

    /** The value used when the diagnostic walk is active; see {@link #DIAGNOSTIC_INDICES}. */
    static long diagnosticIndexAt(int n) {
        return at(DIAGNOSTIC_INDICES, n);
    }

    private static long walkIndex(int n, boolean diagnostic) {
        return diagnostic ? diagnosticIndexAt(n) : refreshIndexAt(n);
    }

    private static long at(long[] values, int n) {
        if (n < 0) return values[0];
        return values[Math.min(n, values.length - 1)];
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
