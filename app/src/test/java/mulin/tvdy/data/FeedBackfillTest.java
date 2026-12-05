package mulin.tvdy.data;

import org.junit.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Guards {@link FeedBackfill}'s walk of {@code refresh_index} values.
 * <p>
 * Both properties asserted here encode measured server behaviour, so a change
 * to either is a change to an assumption that was paid for with a run on the TV
 * — see {@link FeedBackfill}'s comment on the walk for the raw figures.
 */
public class FeedBackfillTest {

    /**
     * The walk must not start at 1. That value is the feed's first page and
     * returned 2 items where every later value returned 4-6, and it is the sole
     * reason this endpoint was believed to cap at 2 items.
     */
    @Test
    public void startsAtTwoNotOne() {
        assertEquals(2, FeedBackfill.refreshIndexAt(0));
    }

    /**
     * Sequential, not spread out. Widely spaced values were tried as a hedge
     * against the server deduping cursors it had already served; measurement
     * refuted that (repeating 14 returned 4 then 6, repeating 99 returned 6
     * then 6), and successive values were found to overlap not at all. So there
     * is nothing to hedge against and plain paging is what the walk means.
     */
    @Test
    public void walksSequentially() {
        Set<Long> seen = new HashSet<>();
        for (int i = 0; i < 10; i++) {
            long ri = FeedBackfill.refreshIndexAt(i);
            assertEquals("walk must be sequential from 2", 2 + i, ri);
            assertTrue("refresh_index must be distinct", seen.add(ri));
        }
    }

    /**
     * Past the end of the sequence the last value repeats rather than throwing
     * or wrapping to 0 — the run is normally bounded by the item target, and a
     * repeat is the harmless outcome if it is not.
     */
    @Test
    public void pastTheEndRepeatsTheLastValue() {
        long last = FeedBackfill.refreshIndexAt(9);
        assertEquals(last, FeedBackfill.refreshIndexAt(10));
        assertEquals(last, FeedBackfill.refreshIndexAt(999));
        // A negative index must not throw either; it falls back to the start.
        assertEquals(2, FeedBackfill.refreshIndexAt(-1));
    }

    /**
     * The diagnostic walk is what the measurements were taken with, so it is
     * pinned too: 14 and 99 each appear twice (the dedupe test) and 2 closes the
     * sequence (the served-then-requested-again test). If this drifts, the
     * figures in {@link FeedBackfill}'s comment no longer describe it.
     */
    @Test
    public void diagnosticWalkKeepsItsProbeShape() {
        assertEquals(2, FeedBackfill.diagnosticIndexAt(0));
        assertEquals(14, FeedBackfill.diagnosticIndexAt(2));
        assertEquals(14, FeedBackfill.diagnosticIndexAt(3));
        assertEquals(99, FeedBackfill.diagnosticIndexAt(4));
        assertEquals(99, FeedBackfill.diagnosticIndexAt(5));
        assertEquals(2, FeedBackfill.diagnosticIndexAt(6));
    }
}
