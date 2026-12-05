package mulin.tvdy.data;

import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Turns one {@link FeedApi} page request into a blocking call.
 * <p>
 * {@code FeedApi} is callback-driven, and its callers are threads that want to
 * walk several pages in sequence: {@link FeedBackfill} fills a snapshot, and
 * {@link FeedWalkProbe} measures the endpoint. Both need the same hand-off
 * between {@code FeedApi}'s worker thread and their own, so it lives here
 * instead of being re-implemented per caller.
 * <p>
 * Single-flight, exactly like {@code FeedApi} itself: a second call while one
 * is in flight returns immediately with {@link Page#reason} set to
 * {@code busy}. A walker calls this from one thread and waits for each answer,
 * which is what it wants anyway — pages are only meaningful in order.
 */
final class FeedPageFetcher {

    private FeedPageFetcher() {
    }

    /**
     * One request's outcome, plus the response fields a walker needs to judge
     * whether the feed is still extending.
     */
    static final class Page {
        /** Playable videos, after {@link FeedVideo#fromAwemeItem} filtering. */
        final List<FeedVideo> videos = new ArrayList<>();
        /**
         * Length of the raw {@code aweme_list}, i.e. before the playable-url
         * filter. Kept separately because the filter drops ads and live cards,
         * and a page of 6 raw items that yields 3 videos is a different thing
         * from a page of 3 — see {@link FeedWalkProbe}.
         */
        int rawItems;
        /** The response's {@code has_more}, or {@code -1} when it carries none. */
        int hasMore = -1;
        /** Whether the request completed, i.e. whether {@link #videos} means anything. */
        boolean ok;
        /** Rejected on identity grounds; the case that warrants a WebView fallback. */
        boolean blocked;
        /** Why the request failed, or empty on success. */
        String reason = "";

        @Override
        public String toString() {
            return ok
                    ? "ok raw=" + rawItems + " playable=" + videos.size()
                            + " hasMore=" + hasMore
                    : "fail blocked=" + blocked + " reason=" + reason;
        }
    }

    /**
     * Requests one page and blocks until it lands.
     *
     * @param count     the requested page size. The server ignores it for
     *                  {@code tab/feed} (measured), so this is only for parity
     *                  with what the page's own client sends.
     * @param timeoutMs how long to wait before giving up. Hold this above
     *                  {@code FeedApi}'s own 15s connect + 30s read so the
     *                  callback, not the clock, is what normally ends the wait.
     * @return never {@code null}. Check {@link Page#ok}.
     */
    static Page fetch(long refreshIndex, int count, long timeoutMs) {
        final Page page = new Page();
        final Latch latch = new Latch();

        boolean dispatched = FeedApi.requestFeedPage(refreshIndex, count,
                new FeedApi.Callback() {
                    @Override
                    public void onPage(JSONObject root, @Nullable JSONArray awemeList,
                                       String url) {
                        // A late callback after a timeout must not write: the
                        // caller has already read (and may be reading) `page`.
                        if (latch.abandoned()) return;
                        page.rawItems = awemeList != null ? awemeList.length() : 0;
                        page.hasMore = root.optInt("has_more", -1);
                        if (awemeList != null) {
                            for (int i = 0; i < awemeList.length(); i++) {
                                JSONObject item = awemeList.optJSONObject(i);
                                FeedVideo video = FeedVideo.fromAwemeItem(item);
                                // Same bar as the pump: no playable url means it
                                // is an ad or a live card, not a feed video.
                                if (video != null) page.videos.add(video);
                            }
                        }
                        page.ok = true;
                        latch.complete();
                    }

                    @Override
                    public void onFailed(String reason, boolean blocked) {
                        if (latch.abandoned()) return;
                        page.blocked = blocked;
                        page.reason = reason;
                        latch.complete();
                    }
                });

        if (!dispatched) {
            // The single-flight client was busy, so no callback will ever run.
            page.reason = "busy";
            return page;
        }
        if (!latch.await(timeoutMs)) {
            page.reason = "timed out after " + timeoutMs + "ms";
            return page;
        }
        return page;
    }

    /**
     * One-shot hand-off between {@code FeedApi}'s worker thread and the calling
     * thread. Completed exactly once, by whichever of the two callbacks runs.
     */
    private static final class Latch {
        private boolean done;
        private boolean abandoned;

        synchronized void complete() {
            if (abandoned) return;
            done = true;
            notifyAll();
        }

        /** @return {@code false} if the timeout elapsed first. */
        synchronized boolean await(long timeoutMs) {
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (!done) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) {
                    abandoned = true;
                    return false;
                }
                try {
                    wait(remaining);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    abandoned = true;
                    return false;
                }
            }
            return true;
        }

        synchronized boolean abandoned() {
            return abandoned;
        }
    }
}
