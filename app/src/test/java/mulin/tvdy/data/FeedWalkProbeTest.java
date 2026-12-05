package mulin.tvdy.data;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Checks the two halves of {@link FeedWalkProbe} that decide what its run
 * means: which {@code refresh_index} values it asks for, and how it turns the
 * answers into a verdict.
 * <p>
 * The arithmetic matters because it is what the "can native replace the pump"
 * decision is read off, and it is read once, on a device, from a single log
 * line. A summary that quietly averages the wrong pages would not show up as a
 * failure anywhere else.
 */
public class FeedWalkProbeTest {

    /**
     * The walk steps sequentially from 2, never from 1: {@code refresh_index=1}
     * is the feed's first page and returned 2 items where every later value
     * returned 4-6, which is the sole reason this endpoint is believed to cap at
     * tiny pages. A walk that started at 1 would reproduce that artefact.
     */
    @Test
    public void walksSequentiallyFromTwo() {
        assertEquals(2, FeedWalkProbe.refreshIndexAt(0));
        assertEquals(3, FeedWalkProbe.refreshIndexAt(1));
        assertEquals(31, FeedWalkProbe.refreshIndexAt(29));
    }

    /** A negative index must not throw or wrap; it floors at the walk's start. */
    @Test
    public void negativesFloorAtTheStart() {
        assertEquals(2, FeedWalkProbe.refreshIndexAt(-1));
    }

    /**
     * The decay comparison is the headline number, so it is pinned against a
     * walk whose shape is known by construction: 6 items per page for the first
     * five pages, 3 per page for the last five. Head and tail must not be
     * averaged over the same pages, which is what an off-by-one in either bound
     * would produce.
     */
    @Test
    public void headAndTailAveragesSeparateTheDecay() {
        FeedWalkProbe.Walk walk = new FeedWalkProbe.Walk();
        for (int i = 0; i < 10; i++) {
            walk.recordPage(6, videos("a" + i), 100);
        }
        for (int i = 0; i < 10; i++) {
            walk.recordPage(3, videos("b" + i), 100);
        }
        assertEquals(6.0, walk.headAverage(), 0.001);
        assertEquals(3.0, walk.tailAverage(), 0.001);
    }

    /**
     * A walk shorter than the decay window must still produce averages over
     * what it has rather than dividing by the window's width.
     */
    @Test
    public void shortWalksAverageOverTheirOwnLength() {
        FeedWalkProbe.Walk walk = new FeedWalkProbe.Walk();
        walk.recordPage(6, videos("a"), 100);
        walk.recordPage(4, videos("b"), 100);
        assertEquals(5.0, walk.headAverage(), 0.001);
        assertEquals(5.0, walk.tailAverage(), 0.001);
    }

    /** An empty walk must not divide by zero while building its summary. */
    @Test
    public void emptyWalkSummarisesWithoutDividingByZero() {
        String summary = new FeedWalkProbe.Walk().summary();
        assertTrue(summary, summary.contains("ok=0"));
        assertTrue(summary, summary.contains("stop=none"));
    }

    /**
     * {@code dup} is the server re-serving a window: it is every playable video
     * counted, minus the distinct ids among them. Two pages that each return the
     * same two videos must read as {@code playable=4 unique=2 dup=2}, because a
     * walk that never extends the feed is the failure mode this whole probe
     * exists to detect.
     */
    @Test
    public void repeatedItemsShowUpAsDuplicates() {
        FeedWalkProbe.Walk walk = new FeedWalkProbe.Walk();
        walk.recordPage(2, videos("x", "y"), 100);
        walk.recordPage(2, videos("x", "y"), 100);
        String summary = walk.summary();
        assertTrue(summary, summary.contains("playable=4"));
        assertTrue(summary, summary.contains("unique=2"));
        assertTrue(summary, summary.contains("dup=2"));
        assertEquals(2, walk.uniqueCount());
    }

    /** Fresh ids are reported per page, so the log shows which page stopped extending. */
    @Test
    public void newPerPageCountsOnlyUnseenIds() {
        FeedWalkProbe.Walk walk = new FeedWalkProbe.Walk();
        assertEquals(2, walk.recordPage(2, videos("x", "y"), 100));
        assertEquals(1, walk.recordPage(2, videos("y", "z"), 100));
        assertEquals(0, walk.recordPage(2, videos("x", "z"), 100));
    }

    /**
     * Stopping needs a run of failures, not one. Four in a row is noise; the
     * fifth is an answer of some kind.
     */
    @Test
    public void stoppingNeedsFiveConsecutiveFailures() {
        FeedWalkProbe.Walk walk = new FeedWalkProbe.Walk();
        for (int i = 0; i < 4; i++) {
            walk.recordFailure(true, 100);
            assertNull("failures=" + (i + 1), walk.stopReason());
        }
        walk.recordFailure(true, 100);
        assertNotNull(walk.stopReason());
    }

    /**
     * The distinction the whole verdict rests on: a run of <em>blocked</em>
     * responses is the server rate-limiting us and rules the native path out,
     * while a run of plain failures is the network and says nothing about the
     * endpoint. A walk cut short by a DNS outage must not be reported as a
     * rejection — an earlier version reported exactly that.
     */
    @Test
    public void serverRejectionAndNetworkFailureAreNotConflated() {
        FeedWalkProbe.Walk rejected = new FeedWalkProbe.Walk();
        for (int i = 0; i < 5; i++) {
            rejected.recordFailure(true, 100);
        }
        assertEquals("blocked", rejected.stopReason());

        FeedWalkProbe.Walk offline = new FeedWalkProbe.Walk();
        for (int i = 0; i < 5; i++) {
            offline.recordFailure(false, 100);
        }
        assertEquals("network", offline.stopReason());
    }

    /**
     * A network failure inside a run of rejections resets the rejection count:
     * the server did not refuse that one, so what follows is not evidence of a
     * limit being enforced.
     */
    @Test
    public void aNetworkFailureBreaksTheRejectionRun() {
        FeedWalkProbe.Walk walk = new FeedWalkProbe.Walk();
        for (int i = 0; i < 4; i++) {
            walk.recordFailure(true, 100);
        }
        walk.recordFailure(false, 100);
        for (int i = 0; i < 4; i++) {
            walk.recordFailure(true, 100);
        }
        // Nine failures total but never five rejections in a row.
        assertEquals("network", walk.stopReason());
    }

    /** A single success clears the run, so an endpoint that recovers is not called stopped. */
    @Test
    public void aSuccessResetsTheFailureRun() {
        FeedWalkProbe.Walk walk = new FeedWalkProbe.Walk();
        for (int i = 0; i < 4; i++) {
            walk.recordFailure(true, 100);
        }
        walk.recordPage(6, videos("a"), 100);
        for (int i = 0; i < 4; i++) {
            walk.recordFailure(true, 100);
        }
        assertNull(walk.stopReason());
    }

    /** {@code blocked} is counted apart from plain failures: it is the WebView-fallback case. */
    @Test
    public void blockedFailuresAreCountedSeparately() {
        FeedWalkProbe.Walk walk = new FeedWalkProbe.Walk();
        walk.recordFailure(true, 100);
        walk.recordFailure(false, 100);
        String summary = walk.summary();
        assertTrue(summary, summary.contains("fail=2"));
        assertTrue(summary, summary.contains("blocked=1"));
    }

    private static List<FeedVideo> videos(String... ids) {
        List<FeedVideo> out = new ArrayList<>();
        for (String id : ids) {
            out.add(FeedVideo.forSnapshotTest(id, "d", null,
                    "https://cdn.example/" + id + ".mp4", null, null,
                    "alice", null, "sec", "uid", 1L, 2L, 3L, 4L, false));
        }
        return out;
    }
}
