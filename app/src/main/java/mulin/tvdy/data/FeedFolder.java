package mulin.tvdy.data;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * One douyin collection ("收藏夹") — the first of the two levels the favorites
 * API exposes. Its items are only reachable via
 * {@code /aweme/v1/web/collects/video/list/?collects_id=…}, keyed on
 * {@link #id}, so the folder itself carries only display metadata.
 */
public final class FeedFolder {

    /** {@code collects_id_str} — a 19-digit snowflake, kept as a string. */
    public final String id;
    public final String name;
    public final String coverUrl;
    /** {@code total_number}: how many videos the folder holds. */
    public final long count;

    public FeedFolder(String id, String name, String coverUrl, long count) {
        this.id = id;
        this.name = name;
        this.coverUrl = coverUrl;
        this.count = count;
    }

    /** @return the parsed folder, or {@code null} when the item has no usable id. */
    public static FeedFolder fromCollectsItem(JSONObject item) {
        if (item == null) return null;
        String id = item.optString("collects_id_str", "");
        if (id.isEmpty()) {
            long numeric = item.optLong("collects_id", 0);
            if (numeric == 0) return null;
            id = String.valueOf(numeric);
        }
        return new FeedFolder(
                id,
                item.optString("collects_name", ""),
                firstCoverUrl(item.optJSONObject("collects_cover")),
                item.optLong("total_number", 0));
    }

    /** Reads {@code collects_cover.url_list[0]}, falling back to {@code uri}. */
    private static String firstCoverUrl(JSONObject cover) {
        if (cover == null) return null;
        JSONArray urls = cover.optJSONArray("url_list");
        if (urls != null) {
            for (int i = 0; i < urls.length(); i++) {
                String url = urls.optString(i, "");
                if (!url.isEmpty()) return url;
            }
        }
        String uri = cover.optString("uri", "");
        return uri.isEmpty() ? null : uri;
    }
}
