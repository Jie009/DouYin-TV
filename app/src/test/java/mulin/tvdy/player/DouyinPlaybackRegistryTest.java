package mulin.tvdy.player;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

/**
 * The registry decides which {@code Referer} a CDN request carries. It resolves
 * by exact URL first and falls back to a looser "same resource" match, which is
 * what handles a re-signed or redirected URL.
 * <p>
 * That fallback matches on path, and every {@code /aweme/v1/play/} gateway URL
 * shares one path — so without the gateway special case, any two videos would
 * "match" and one would be sent with the other's awemeId.
 */
public class DouyinPlaybackRegistryTest {

    private static String gateway(String videoId, String fileId) {
        return "https://www.douyin.com/aweme/v1/play/?video_id=" + videoId
                + "&line=0&file_id=" + fileId + "&sign=abc&is_play_url=1";
    }

    @Test
    public void exactUrlResolvesToItsOwnAweme() {
        String url = gateway("v0d00fgAAA", "fileAAA");
        DouyinPlaybackRegistry.register(url, "111");

        assertEquals("111", DouyinPlaybackRegistry.findAwemeId(url));
    }

    /**
     * The regression this guards: two gateway URLs for different videos share
     * {@code /aweme/v1/play/}, so a path-based match would hand the second
     * video's request the first video's Referer.
     */
    @Test
    public void differentGatewayVideosDoNotCrossResolve() {
        DouyinPlaybackRegistry.register(gateway("v0d00fgAAA", "fileAAA"), "111");
        DouyinPlaybackRegistry.register(gateway("v0d00fgBBB", "fileBBB"), "222");

        // Re-signed, so not an exact hit: must resolve by identity, not path.
        String reSigned = gateway("v0d00fgBBB", "fileBBB").replace("sign=abc", "sign=zzz");
        assertEquals("222", DouyinPlaybackRegistry.findAwemeId(reSigned));
    }

    /** A re-signed gateway URL for a known video still finds it. */
    @Test
    public void reSignedGatewayStillResolves() {
        DouyinPlaybackRegistry.register(gateway("v0d00fgAAA", "fileAAA"), "111");
        String reSigned = gateway("v0d00fgAAA", "fileAAA").replace("sign=abc", "sign=qqq");
        assertEquals("111", DouyinPlaybackRegistry.findAwemeId(reSigned));
    }

    /** An unregistered gateway must not be attributed to some other video. */
    @Test
    public void unknownGatewayResolvesToNothing() {
        DouyinPlaybackRegistry.register(gateway("v0d00fgAAA", "fileAAA"), "111");
        assertNull(DouyinPlaybackRegistry.findAwemeId(gateway("v0d00fgZZZ", "fileZZZ")));
    }
}
