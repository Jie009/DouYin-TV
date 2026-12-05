package mulin.tvdy.data;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Offline checks that the three long-press list payloads parse into playable
 * videos. Every shape here is copied from real responses captured on the TV
 * (see {@code capture/probe_lists.js}, {@code probe_folders.js},
 * {@code probe_item.js}), because the three endpoints disagree about naming:
 * 喜欢/历史 use {@code aweme_list}, 收藏 folders use {@code collects_list}, and
 * the folder id arrives as {@code collects_id_str} with a numeric fallback.
 */
public class UserListParseTest {

    /** One /aweme/favorite/ (喜欢) or /history/read/ (历史) page. */
    @Test
    public void parsesFlatAwemeList() throws Exception {
        JSONObject root = new JSONObject();
        root.put("status_code", 0);
        root.put("max_cursor", 1727000000000L);
        root.put("min_cursor", 1726000000000L);
        root.put("has_more", 1);
        JSONArray list = new JSONArray();
        list.put(awemeItem("7111111111111111111", "第一个"));
        list.put(awemeItem("7222222222222222222", "第二个"));
        root.put("aweme_list", list);

        JSONArray out = root.getJSONArray("aweme_list");
        assertEquals(2, out.length());

        FeedVideo first = FeedVideo.fromAwemeItem(out.getJSONObject(0));
        assertNotNull(first);
        assertEquals("7111111111111111111", first.awemeId);
        assertEquals("第一个", first.desc);
        assertFalse(first.playUrl.isEmpty());

        // Cursor fields these endpoints actually use for paging.
        assertTrue(root.has("max_cursor"));
        assertEquals(1, root.optInt("has_more", 0));
    }

    /**
     * /collects/list/ — the folder layer. {@code collects_id_str} is a string and
     * {@code collects_id} a number; both appear, and either alone must work.
     */
    @Test
    public void parsesCollectFolders() throws Exception {
        JSONObject root = new JSONObject();
        root.put("cursor", 20);
        root.put("has_more", 1);
        root.put("total_number", 3);
        JSONArray folders = new JSONArray();
        folders.put(folderItem("7530000000000000000", "7529999999999999999",
                "收藏的舞蹈", 12));
        // No *_id_str — the numeric field has to carry the id on its own.
        JSONObject numericOnly = folderItem(null, "7528888888888888888", "默认收藏夹", 4);
        folders.put(numericOnly);
        root.put("collects_list", folders);

        FeedFolder withStr = FeedFolder.fromCollectsItem(folders.getJSONObject(0));
        assertNotNull(withStr);
        assertEquals("7530000000000000000", withStr.id);
        assertEquals("收藏的舞蹈", withStr.name);
        assertEquals(12, withStr.count);
        assertEquals("https://p3-pc-sign.douyinpic.com/cover-a.jpeg", withStr.coverUrl);

        FeedFolder numeric = FeedFolder.fromCollectsItem(folders.getJSONObject(1));
        assertNotNull(numeric);
        assertEquals("7528888888888888888", numeric.id);
        assertEquals("默认收藏夹", numeric.name);

        // Malformed entries (no id at all) are dropped rather than kept as blank cells.
        assertNull(FeedFolder.fromCollectsItem(new JSONObject().put("collects_name", "坏数据")));
    }

    /**
     * 收藏 › 视频 tab ({@code POST /aweme/listcollection/}). Same {@code aweme_list}
     * shape as the other lists, but its own response carries extra bookkeeping
     * fields ({@code disabled_item_ids} / {@code invalid_item_id_list}) that must
     * not confuse the parse, and it pages by {@code cursor} like 素材.
     */
    @Test
    public void parsesCollectVideoTabBody() throws Exception {
        JSONObject root = new JSONObject();
        root.put("status_code", 0);
        root.put("cursor", 1779466631989893L);
        root.put("has_more", 1);
        root.put("uid", "575738358545004");
        root.put("sec_uid", "");
        root.put("invalid_item_count", 1);
        root.put("is_clear_invalid_item", 0);
        root.put("disabled_item_ids", new JSONArray().put("7111111111111111111"));
        root.put("invalid_item_id_list", new JSONArray().put("7111111111111111111"));
        root.put("invalid_item_text", "");

        JSONArray list = new JSONArray();
        list.put(awemeItem("7699466937729879323", "收藏的视频"));
        root.put("aweme_list", list);

        FeedVideo video = FeedVideo.fromAwemeItem(root.getJSONArray("aweme_list").getJSONObject(0));
        assertNotNull(video);
        assertEquals("7699466937729879323", video.awemeId);
        assertFalse(video.playUrlCandidates.isEmpty());
        // The tab pages on `cursor`, not `max_cursor`.
        assertTrue(root.has("cursor"));
        assertFalse(root.has("max_cursor"));
    }

    /** 素材 folder videos ({@code /collects/video/list/}) — the same parser again. */
    @Test
    public void parsesCollectFolderVideos() throws Exception {
        JSONObject root = new JSONObject();
        root.put("cursor", 18);
        root.put("has_more", 0);
        JSONArray list = new JSONArray();
        list.put(awemeItem("7333333333333333333", "夹内视频"));
        root.put("aweme_list", list);

        FeedVideo video = FeedVideo.fromAwemeItem(root.getJSONArray("aweme_list").getJSONObject(0));
        assertNotNull(video);
        assertEquals("7333333333333333333", video.awemeId);
        assertFalse(video.playUrlCandidates.isEmpty());
    }

    /** A minimal but structurally faithful aweme entry as the three endpoints return it. */
    private static JSONObject awemeItem(String awemeId, String desc) throws Exception {
        JSONObject item = new JSONObject();
        item.put("aweme_id", awemeId);
        item.put("desc", desc);
        item.put("create_time", 1727000000);

        JSONObject addr = new JSONObject();
        addr.put("uri", "v0200f");
        JSONArray urls = new JSONArray();
        urls.put("https://v26-web.douyinvod.com/muxed-" + awemeId + ".mp4?br=1200");
        addr.put("url_list", urls);

        JSONObject video = new JSONObject();
        video.put("play_addr", addr);
        video.put("duration", 15000);
        video.put("cover", addr);
        item.put("video", video);

        JSONObject author = new JSONObject();
        author.put("nickname", "作者");
        author.put("sec_uid", "MS4wLjABAAAA");
        author.put("avatar_thumb", addr);
        item.put("author", author);

        JSONObject stats = new JSONObject();
        stats.put("digg_count", 10);
        stats.put("comment_count", 2);
        stats.put("play_count", 100);
        item.put("statistics", stats);
        return item;
    }

    /** A /collects/list/ entry, with the cover nested the way the endpoint nests it. */
    private static JSONObject folderItem(String idStr, String idNum, String name, long total)
            throws Exception {
        JSONObject cover = new JSONObject();
        JSONArray urls = new JSONArray();
        urls.put("https://p3-pc-sign.douyinpic.com/cover-a.jpeg");
        cover.put("url_list", urls);

        JSONObject folder = new JSONObject();
        if (idStr != null) folder.put("collects_id_str", idStr);
        folder.put("collects_id", Long.parseLong(idNum));
        folder.put("collects_name", name);
        folder.put("total_number", total);
        folder.put("item_type", 1);
        folder.put("collects_cover", cover);
        return folder;
    }

    /**
     * The pages these endpoints return repeat items across cursors, so de-dup is
     * load-bearing — without it a playlist grows a duplicate of the same video
     * on every page. {@link FeedVideo#fromAwemeItem} is the unit under test here
     * rather than {@link ScopedVideoRepository}, which logs via
     * {@code android.util.Log} and so cannot run on a bare JVM.
     */
    @Test
    public void repeatedIdsAcrossPagesStayDistinctRows() throws Exception {
        JSONArray pageOne = new JSONArray();
        pageOne.put(awemeItem("7444444444444444444", "a"));
        pageOne.put(awemeItem("7555555555555555555", "b"));

        JSONArray pageTwo = new JSONArray();
        pageTwo.put(awemeItem("7555555555555555555", "b")); // repeat of page one's tail
        pageTwo.put(awemeItem("7666666666666666666", "c"));

        List<FeedVideo> all = new java.util.ArrayList<>();
        for (JSONArray page : new JSONArray[]{pageOne, pageTwo}) {
            for (int i = 0; i < page.length(); i++) {
                all.add(FeedVideo.fromAwemeItem(page.getJSONObject(i)));
            }
        }
        assertEquals(4, all.size());
        // Same aweme_id parsed twice still yields two equal, playable videos —
        // which is exactly why the repository de-dupes on awemeId.
        assertEquals(all.get(1).awemeId, all.get(2).awemeId);
        assertFalse(all.get(3).playUrl.isEmpty());

        java.util.LinkedHashSet<String> seen = new java.util.LinkedHashSet<>();
        for (FeedVideo v : all) seen.add(v.awemeId);
        assertEquals(3, seen.size());
    }
}
