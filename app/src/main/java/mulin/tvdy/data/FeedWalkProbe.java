package mulin.tvdy.data;

import android.content.Context;
import android.util.Log;

import androidx.annotation.Nullable;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import mulin.tvdy.StartupTrace;

/**
 * Diagnostic stress walk of {@link FeedApi}'s {@code tab/feed} endpoint.
 * <p>
 * <b>Why this exists.</b> Everything about the native client is settled except
 * one thing: {@code tab/feed} returns ~6 items where the pump's page returns
 * 15-19, and nobody has measured what happens when it is asked for page after
 * page. That number decides whether the native path can ever replace the
 * WebView — if 20-30 consecutive requests hold their page size and never get
 * rate-limited, a full-API feed is viable; if the pages decay to 3-4 or the
 * requests start coming back {@code blocked}, the native path is a cold-start
 * trick and nothing more. This is step 0 of {@code docs/native-api-migration.md},
 * and it is deliberately built before anything is wired into the playback path.
 * <p>
 * <b>What it does not do.</b> It touches neither {@link FeedRepository} nor
 * {@link FeedSnapshotStore}, so it cannot perturb the playlist the user is
 * watching or the file the next launch reads. Its only side effects are a log
 * trail and a result file (see {@link #RESULT_FILE}).
 * <p>
 * <b>Requests are back to back, with no gap.</b> That is on purpose: it is the
 * worst case for the server and therefore the fastest way to find out whether
 * there is a limit. A production client would space its requests out — the
 * repository pages only when its buffer drops below {@code LOW_WATER_MARK} —
 * so a walk that survives this also survives that.
 * <p>
 * <p>
 * <b>Network failures are retried; server rejections are not.</b> This TV's
 * Wi-Fi reassociates every minute or so — measured, twice cutting an early
 * version of this walk short at pages 12 and 23 with {@code UnknownHostException}
 * — which is noise about the endpoint, not an answer from it. A
 * {@code blocked} response is the opposite: it is the answer, and retrying it
 * would be abuse. See {@link #walkOnePage}.
 * <p>
 * It is started from {@code PlayerActivity} by the {@code tvdy_native_walk}
 * intent extra, <b>instead of</b> the pump: both paths share {@code FeedApi}'s
 * single-flight client and the TV's single network link, so measuring them
 * together would measure neither. Collect with
 * <pre>adb shell am start -n mulin.tvdy/.player.PlayerActivity --ei tvdy_native_walk 30</pre>
 * then {@code adb logcat -s NativeWalk:I}, or pull {@link #RESULT_FILE}.
 */
public final class FeedWalkProbe {

    private static final String TAG = "NativeWalk";

    /**
     * Written to external app storage so it can be pulled without {@code
     * run-as} — and because the logcat ring buffer can wrap over a walk this
     * long, which is exactly the "probe returned nothing" misread the migration
     * notes warn about.
     */
    private static final String RESULT_FILE = "native-walk.txt";

    /**
     * The walk: sequential from {@link FeedApi#FIRST_FEED_REFRESH_INDEX}, one
     * value per request, exactly as a pager would step. That it is 2 and not 1
     * is a measured property of the endpoint, so it lives on {@code FeedApi}
     * where the pager can share it.
     */
    static long refreshIndexAt(int n) {
        return FeedApi.FIRST_FEED_REFRESH_INDEX + Math.max(0, n);
    }

    /** Page size asked for. Ignored by the server for this endpoint; parity only. */
    private static final int COUNT = 12;

    /**
     * Upper bound on one request, above {@code FeedApi}'s own 15s connect + 30s
     * read so the callback is what normally ends the wait.
     */
    private static final long REQUEST_TIMEOUT_MS = 60_000;

    /**
     * Stop the walk after this many failures in a row. One failure is noise; a
     * run of them is an answer of some kind, and continuing would only spend the
     * link re-proving it. <b>Which</b> answer depends on the failures, so see
     * {@link Walk#stopReason()} — a run of network errors and a run of server
     * rejections must not be reported as the same thing.
     */
    private static final int MAX_CONSECUTIVE_FAILURES = 5;

    /**
     * How many times one {@code refresh_index} is retried after a failure that
     * is not a server rejection — i.e. how long the walk rides out a network
     * flap before giving up on that page. Three retries with the gap below
     * covers a reassociation, which on this TV takes a few seconds.
     */
    private static final int NETWORK_RETRIES = 3;

    /** Gap before a retry. Long enough for a reassociating interface to come back. */
    private static final long NETWORK_RETRY_GAP_MS = 3_000;

    /**
     * How many leading and trailing pages the decay comparison averages over.
     * Wide enough to smooth the per-page jitter (measured 3-6 for the same
     * endpoint) and narrow enough that a decay partway through the walk shows
     * up as a difference between the two.
     */
    private static final int DECAY_WINDOW = 5;

    private FeedWalkProbe() {
    }

    /**
     * Runs the walk on its own thread.
     *
     * @param pages how many requests to make. 20-30 is the range that answers
     *              the question; anything less is a longer version of the walk
     *              already measured in {@link FeedBackfill}.
     * @return {@code false} if {@code pages} is not positive.
     */
    public static boolean start(Context context, int pages) {
        if (context == null || pages <= 0) return false;
        final Context app = context.getApplicationContext();
        StartupTrace.mark("native walk: starting pages=" + pages);
        new Thread(() -> {
            try {
                run(app, pages);
            } catch (Throwable t) {
                Log.w(TAG, "walk failed", t);
            }
        }, "native-walk").start();
        return true;
    }

    private static void run(Context app, int pages) {
        List<String> lines = new ArrayList<>();
        Walk walk = new Walk();

        // A fresh install has no ttwid, and without one every request below is
        // a 0-byte blocked. Two plain requests, no WebView.
        if (!FeedApi.ensureIdentity()) {
            lines.add("ABORT no ttwid; nothing measured");
            finish(app, walk, lines);
            return;
        }

        for (int i = 0; i < pages; i++) {
            if (!walkOnePage(walk, i, lines)) break;
        }
        finish(app, walk, lines);
    }

    /**
     * Makes the request for one {@code refresh_index}, retrying it while the
     * failure looks like the network rather than the server, and records the
     * outcome on {@code walk}.
     *
     * @return {@code false} when the walk should stop.
     */
    private static boolean walkOnePage(Walk walk, int i, List<String> lines) {
        long refreshIndex = refreshIndexAt(i);
        for (int attempt = 0; ; attempt++) {
            long startedAt = System.currentTimeMillis();
            FeedPageFetcher.Page page =
                    FeedPageFetcher.fetch(refreshIndex, COUNT, REQUEST_TIMEOUT_MS);
            long ms = System.currentTimeMillis() - startedAt;

            if (page.ok) {
                int fresh = walk.recordPage(page.rawItems, page.videos, ms);
                report(lines, String.format(Locale.US,
                        "i=%d ri=%d ok raw=%d playable=%d new=%d uniq=%d hasMore=%d ms=%d",
                        i, refreshIndex, page.rawItems, page.videos.size(), fresh,
                        walk.uniqueCount(), page.hasMore, ms));
                return true;
            }

            // The two failure kinds are handled differently on purpose. A
            // **blocked** response is the server's own answer about this
            // endpoint, so it is recorded and never retried: asking again would
            // be abuse and could not change the answer. A plain failure is the
            // network — measured on this TV, its Wi-Fi drops and reassociates
            // every minute or so — and says nothing about the endpoint, so it is
            // retried rather than being allowed to end the walk. The retries are
            // logged, so a walk that only completed because of them is not
            // mistaken for a clean one.
            if (!page.blocked && attempt < NETWORK_RETRIES) {
                report(lines, String.format(Locale.US,
                        "i=%d ri=%d RETRY %d/%d reason=%s ms=%d",
                        i, refreshIndex, attempt + 1, NETWORK_RETRIES, page.reason, ms));
                sleep(NETWORK_RETRY_GAP_MS);
                continue;
            }

            walk.recordFailure(page.blocked, ms);
            report(lines, String.format(Locale.US,
                    "i=%d ri=%d FAIL blocked=%s reason=%s ms=%d",
                    i, refreshIndex, page.blocked, page.reason, ms));

            String stop = walk.stopReason();
            if (stop != null) {
                // Not an error: a run of failures is one of the things the walk
                // was built to look for. Which thing is what `stop` names.
                report(lines, "STOPPED after " + MAX_CONSECUTIVE_FAILURES
                        + " consecutive failures at i=" + i + " (" + stop + ")");
                return false;
            }
            return true;
        }
    }

    /** Puts a line on logcat and into the result file alike. */
    private static void report(List<String> lines, String line) {
        lines.add(line);
        Log.i(TAG, line);
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Reports the walk once, to both logcat and the pullable result file. */
    private static void finish(Context app, Walk walk, List<String> lines) {
        String summary = walk.summary();
        lines.add(summary);
        Log.i(TAG, summary);
        StartupTrace.mark("native walk: " + summary);
        writeResult(app, lines);
    }

    private static void writeResult(Context app, List<String> lines) {
        StringBuilder sb = new StringBuilder();
        for (String line : lines) {
            sb.append(line).append('\n');
        }
        // External app storage is the pullable one; the internal dir is the
        // fallback for a device where external storage is unavailable.
        File dir = app.getExternalFilesDir(null);
        if (dir == null) dir = app.getFilesDir();
        File out = new File(dir, RESULT_FILE);
        try (FileOutputStream fos = new FileOutputStream(out)) {
            fos.write(sb.toString().getBytes(StandardCharsets.UTF_8));
            Log.i(TAG, "walk written to " + out.getAbsolutePath());
        } catch (Exception e) {
            Log.w(TAG, "could not write " + out + ": " + e);
        }
    }

    /**
     * Everything one walk measured, plus the arithmetic that turns it into the
     * yes/no the migration asks for.
     * <p>
     * Pure data and pure functions — no Android, no clock, no network — so the
     * summary that the decision rests on can be checked by a JVM unit test
     * rather than only by reading a log off the TV.
     */
    static final class Walk {
        /** Raw {@code aweme_list} length of each successful page, in order. */
        private final List<Integer> rawSizes = new ArrayList<>();
        /** Wall time of every request, success or failure, in order. */
        private final List<Long> latenciesMs = new ArrayList<>();
        /** {@code aweme_id} of every playable video, for the overlap check. */
        private final Set<String> uniqueIds = new LinkedHashSet<>();
        private int playableTotal;
        private int failures;
        private int blockedFailures;
        private int consecutiveFailures;
        private int consecutiveBlocked;

        /**
         * @return how many of this page's videos had not been seen before. A
         *         page that is all repeats is the server handing back the same
         *         window, which would mean the endpoint is not really paging.
         */
        int recordPage(int rawItems, List<FeedVideo> videos, long ms) {
            rawSizes.add(rawItems);
            latenciesMs.add(ms);
            consecutiveFailures = 0;
            consecutiveBlocked = 0;
            int fresh = 0;
            for (FeedVideo video : videos) {
                if (video != null && uniqueIds.add(video.awemeId)) fresh++;
            }
            playableTotal += videos.size();
            return fresh;
        }

        void recordFailure(boolean blocked, long ms) {
            latenciesMs.add(ms);
            failures++;
            consecutiveFailures++;
            if (blocked) {
                blockedFailures++;
                consecutiveBlocked++;
            } else {
                // A non-blocked failure breaks the rejection run: the server did
                // not refuse this one, the network did.
                consecutiveBlocked = 0;
            }
        }

        /**
         * Why the walk stopped short of its page count, or {@code null} if it
         * ran to the end.
         * <p>
         * A run of failures means two very different things and the measurement
         * is worthless if they are conflated. A run of <b>blocked</b> responses
         * is the server refusing this identity — the rate limiting that would
         * rule the native path out. A run of plain failures is the network, and
         * says nothing about the endpoint. Measured on the TV 2026-10-29: a walk
         * of 30 was cut short at page 12 by five
         * {@code UnknownHostException}s, which an earlier version of this class
         * reported as {@code rateLimited=true} — exactly the misread this
         * distinction exists to prevent.
         */
        @Nullable
        String stopReason() {
            if (consecutiveFailures < MAX_CONSECUTIVE_FAILURES) return null;
            return consecutiveBlocked >= MAX_CONSECUTIVE_FAILURES ? "blocked" : "network";
        }

        int uniqueCount() {
            return uniqueIds.size();
        }

        private int okCount() {
            return rawSizes.size();
        }

        private int rawTotal() {
            int total = 0;
            for (int size : rawSizes) total += size;
            return total;
        }

        private double meanLatencyMs() {
            if (latenciesMs.isEmpty()) return 0;
            long total = 0;
            for (long ms : latenciesMs) total += ms;
            return (double) total / latenciesMs.size();
        }

        private long maxLatencyMs() {
            long max = 0;
            for (long ms : latenciesMs) max = Math.max(max, ms);
            return max;
        }

        /** Mean raw page size over the walk's first {@link #DECAY_WINDOW} pages. */
        double headAverage() {
            return average(0, Math.min(DECAY_WINDOW, rawSizes.size()));
        }

        /** Mean raw page size over the walk's last {@link #DECAY_WINDOW} pages. */
        double tailAverage() {
            return average(Math.max(0, rawSizes.size() - DECAY_WINDOW), rawSizes.size());
        }

        private double average(int from, int to) {
            if (to <= from) return 0;
            int total = 0;
            for (int i = from; i < to; i++) total += rawSizes.get(i);
            return (double) total / (to - from);
        }

        /**
         * The one line the walk is run for.
         * <p>
         * {@code dup} rather than a second list: {@code playable} counts every
         * video served and {@code unique} counts distinct ids, so a non-zero
         * difference is the server re-serving a window it has already served.
         */
        String summary() {
            String stop = stopReason();
            return String.format(Locale.US,
                    "SUMMARY ok=%d fail=%d blocked=%d rawItems=%d playable=%d unique=%d"
                            + " dup=%d avgMs=%.0f maxMs=%d head%d=%.1f tail%d=%.1f stop=%s",
                    okCount(), failures, blockedFailures, rawTotal(), playableTotal,
                    uniqueIds.size(), playableTotal - uniqueIds.size(),
                    meanLatencyMs(), maxLatencyMs(),
                    DECAY_WINDOW, headAverage(), DECAY_WINDOW, tailAverage(),
                    stop != null ? stop : "none");
        }
    }
}
