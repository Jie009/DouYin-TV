package mulin.tvdy.data;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Buffer for one of the account-scoped, browsable lists reached from the
 * long-press menu: 喜欢 (likes), 历史观看 (watch history) and 收藏
 * (collections). Structurally a sibling of {@link CreatorVideoRepository} —
 * same shape, same single-flight paging contract — but parameterised on
 * {@link Kind} so one instance serves all three instead of three near-identical
 * classes.
 * <p>
 * <b>Deliberately never touches {@link FeedRepository} or
 * {@link WatchedAwemeStore}.</b> Everything here is already-seen content, and
 * the for-you pipeline has three separate guards whose whole job is keeping it
 * out (see {@code FeedResponseInterceptor.shouldMirror},
 * {@code FeedPumpController.acceptsAwemeListCapture} and
 * {@code FeedHookScripts.isFeedReportUrl}): routing a like/collection body into
 * the for-you queue would rewrite its pagination cursors, and into
 * {@code WatchedAwemeStore} would poison the per-account watched set — and
 * eventually flip {@code FeedRepository} into its all-filtered bypass.
 * <p>
 * All three are flat video lists here. 收藏 is assembled by the pump from its
 * 视频 tab and its 素材 folders into one stream, so the folder records
 * ({@link #addCollectFolderList}) are only a waypoint for reaching those
 * folders' videos — nothing in the UI browses them directly.
 */
public final class ScopedVideoRepository {

    private static final String TAG = "ScopedVideoRepo";
    private static final int MAX_SEEN_IDS = 2000;
    private static final long PAGE_REQUEST_COOLDOWN_MS = 1_200;

    /** Which account list this repository is currently holding. */
    public enum Kind {
        LIKE,
        HISTORY,
        COLLECTION
    }

    private static ScopedVideoRepository instance;

    public static synchronized ScopedVideoRepository getInstance() {
        if (instance == null) {
            instance = new ScopedVideoRepository();
        }
        return instance;
    }

    public interface Listener {
        /** Video count changed (likes/history/inside a folder). */
        void onScopedVideosChanged(int size);

        /** Folder list changed — only for {@link Kind#COLLECTION} before a folder is opened. */
        default void onCollectFoldersChanged(int size) {
        }
    }

    private final List<FeedVideo> videos = new ArrayList<>();
    private final List<FeedFolder> folders = new ArrayList<>();
    private final LinkedHashSet<String> seenAwemeIds = new LinkedHashSet<>();
    private final LinkedHashSet<String> seenFolderIds = new LinkedHashSet<>();
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();

    private Kind kind;
    private String title;

    private PageRequester pageRequester;
    private boolean pageRequestInFlight;
    private long lastPageRequestAt;
    private boolean hasMore = true;
    /** 收藏 › 素材 folder-list pagination; unused by likes/history. */
    private boolean foldersHaveMore = true;

    private ScopedVideoRepository() {
    }

    public void setPageRequester(PageRequester requester) {
        this.pageRequester = requester;
    }

    public void addListener(Listener listener) {
        listeners.add(listener);
    }

    public void removeListener(Listener listener) {
        listeners.remove(listener);
    }

    /** Begins a flat list session. Any previous session's data is dropped. */
    public void startFlatSession(Kind kind, String title) {
        reset();
        this.kind = kind;
        this.title = title;
    }

    public Kind getKind() {
        return kind;
    }

    public String getTitle() {
        return title;
    }

    public boolean hasMore() {
        return hasMore;
    }

    public void setHasMore(boolean hasMore) {
        this.hasMore = hasMore;
    }

    public boolean foldersHaveMore() {
        return foldersHaveMore;
    }

    public void setFoldersHaveMore(boolean more) {
        this.foldersHaveMore = more;
    }

    // ---- video layer ------------------------------------------------------

    public void addAwemeList(JSONArray awemeList) {
        if (awemeList == null) {
            pageRequestInFlight = false;
            return;
        }
        int added = 0;
        for (int i = 0; i < awemeList.length(); i++) {
            JSONObject item = awemeList.optJSONObject(i);
            if (item == null) continue;
            FeedVideo video = FeedVideo.fromAwemeItem(item);
            if (video == null) continue;
            // History payloads wrap some items; unwrap before giving up on them.
            if (video.awemeId.isEmpty()) continue;
            if (enqueue(video)) added++;
        }
        Log.d(TAG, "addAwemeList kind=" + kind + " +" + added + " total=" + videos.size());
        pageRequestInFlight = false;
        if (added > 0) notifyChanged();
    }

    public int size() {
        return videos.size();
    }

    public List<FeedVideo> snapshot() {
        return Collections.unmodifiableList(new ArrayList<>(videos));
    }

    public FeedVideo getAt(int index) {
        if (index < 0 || index >= videos.size()) return null;
        return videos.get(index);
    }

    public int indexOf(String awemeId) {
        if (awemeId == null) return -1;
        for (int i = 0; i < videos.size(); i++) {
            if (awemeId.equals(videos.get(i).awemeId)) return i;
        }
        return -1;
    }

    // ---- folder layer -----------------------------------------------------

    public void addCollectFolderList(JSONArray collectsList) {
        if (collectsList == null) {
            pageRequestInFlight = false;
            return;
        }
        int added = 0;
        for (int i = 0; i < collectsList.length(); i++) {
            FeedFolder folder = FeedFolder.fromCollectsItem(collectsList.optJSONObject(i));
            if (folder == null || folder.id == null || folder.id.isEmpty()) continue;
            if (!seenFolderIds.add(folder.id)) continue;
            folders.add(folder);
            added++;
        }
        Log.d(TAG, "addCollectFolderList +" + added + " total=" + folders.size());
        pageRequestInFlight = false;
        if (added > 0) notifyFoldersChanged();
    }

    public int folderCount() {
        return folders.size();
    }

    public List<FeedFolder> folderSnapshot() {
        return Collections.unmodifiableList(new ArrayList<>(folders));
    }

    public FeedFolder getFolderAt(int index) {
        if (index < 0 || index >= folders.size()) return null;
        return folders.get(index);
    }

    // ---- session lifecycle ------------------------------------------------

    public void reset() {
        videos.clear();
        folders.clear();
        seenAwemeIds.clear();
        seenFolderIds.clear();
        kind = null;
        title = null;
        pageRequestInFlight = false;
        hasMore = true;
        foldersHaveMore = true;
        notifyChanged();
    }

    public void releasePageRequest() {
        pageRequestInFlight = false;
    }

    /** Asks the pump for the next page of the live list. */
    public void kickstartPaging() {
        if (pageRequester == null || pageRequestInFlight) return;
        if (!hasMore) return;
        long now = System.currentTimeMillis();
        if (now - lastPageRequestAt < PAGE_REQUEST_COOLDOWN_MS) return;
        pageRequestInFlight = true;
        lastPageRequestAt = now;
        Log.d(TAG, "request next page kind=" + kind
                + " videos=" + videos.size() + " folders=" + folders.size());
        pageRequester.requestNextPage();
    }

    private boolean enqueue(FeedVideo video) {
        if (video == null || video.awemeId == null || video.awemeId.isEmpty()) return false;
        if (!seenAwemeIds.add(video.awemeId)) return false;
        trimSeenIdsIfNeeded();
        videos.add(video);
        return true;
    }

    private void trimSeenIdsIfNeeded() {
        while (seenAwemeIds.size() > MAX_SEEN_IDS) {
            Iterator<String> it = seenAwemeIds.iterator();
            it.next();
            it.remove();
        }
    }

    private void notifyChanged() {
        int size = videos.size();
        for (Listener listener : listeners) {
            listener.onScopedVideosChanged(size);
        }
    }

    private void notifyFoldersChanged() {
        int size = folders.size();
        for (Listener listener : listeners) {
            listener.onCollectFoldersChanged(size);
        }
    }
}
