package mulin.tvdy.data;

import android.util.Log;
import android.webkit.CookieManager;

import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import mulin.tvdy.DouyinConstants;

/**
 * Native (WebView-free) client for douyin's web APIs — feed, creator posts, and
 * the account lists behind the long-press menu.
 * <p>
 * <b>Why this can exist at all.</b> Measured on the TV on 2026-10-29 by
 * replaying the same URL inside the pump WebView while changing one variable at
 * a time: the gate on these endpoints is the <b>{@code Referer} header</b>, not
 * the {@code a_bogus}/{@code X-Bogus} signature the pump's JS goes to such
 * lengths to obtain. Signed and unsigned requests returned identical
 * {@code aweme_list} bodies; dropping {@code Referer} returned a 7-byte
 * {@code blocked} in both cases. An empty cookie jar was fine too, and
 * {@code ?aid=6383} alone still returned a full feed.
 * <p>
 * Independent corroboration lives in this same package tree:
 * {@code FeedResponseInterceptor} already re-issues mirrored feed requests over
 * a plain {@link HttpURLConnection} with no signing at all, and its logcat line
 * reads {@code status=200 bytes=~230000}.
 * <p>
 * <b>Two things this must never do, both measured:</b>
 * <ul>
 *   <li><b>Never send {@code timestamp}.</b> Its presence makes Argus actually
 *       validate the signature, which then fails on any request we originate:
 *       {@code 403 Blocked by ArgusSecurityPlugin Sign Invalid}. Every variant
 *       carrying it failed — signed/fresh, signed/stale, and even
 *       <em>unsigned</em> with a stale timestamp. This is why the mirrored
 *       {@code HttpURLConnection} in {@code FeedResponseInterceptor}
 *       intermittently 403s: it replays the page's own
 *       {@code timestamp}+{@code a_bogus}+{@code x-secsdk-web-signature}
 *       triple. Sending neither a timestamp nor a signature is both simpler and
 *       strictly more reliable than sending a signed request.</li>
 *   <li><b>Never send {@code a_bogus}/{@code X-Bogus}.</b> Same reason; there is
 *       no benefit to offset the risk. {@link #buildUrl} is the choke point and
 *       a unit test asserts this.</li>
 * </ul>
 * <p>
 * <b>The residual gate is the {@code ttwid} cookie, and it can be self-issued.</b>
 * This was previously attributed to IP reputation: the same unsigned request
 * returned {@code blocked} from a Malaysian egress while succeeding from the TV.
 * Measured 2026-10-29, that was mostly the missing cookie. {@link #ensureIdentity()}
 * registers a {@code ttwid} with a plain POST — no WebView, no signature — and
 * after that the identical request succeeds from the dev machine too, which had
 * never received a feed response before.
 * <p>
 * So the native path no longer depends on the pump having booted once. It still
 * is not a drop-in replacement for the pump, for a different reason: page size.
 * {@code tab/feed} returns ~6 items where the pump's own page returns 15-19, so
 * a long session costs ~3x the requests and the feed does not extend as far per
 * round trip. See {@code FeedBackfill} for the measurement and the resulting
 * decision to use this as a background filler rather than the main path.
 * <p>
 * Callers should still keep the WebView available: signing can be switched on
 * server-side at any time, and this is a snapshot of one day's behaviour.
 * <p>
 * Requests run on a single worker thread and are single-flight, mirroring
 * {@link FeedRepository}'s "one batch at a time, applied in order" contract.
 */
public final class FeedApi {

    private static final String TAG = "FeedApi";

    private static final String BASE = "https://www.douyin.com";

    /**
     * The one header this whole approach depends on. Without it the server
     * answers a 200 whose body is literally {@code blocked}.
     */
    private static final String REFERER = BASE + "/";

    private static final int CONNECT_TIMEOUT_MS = 15_000;
    private static final int READ_TIMEOUT_MS = 30_000;

    /**
     * A response this small that isn't the JSON we asked for is the block page,
     * not a feed. The observed block body is 7 bytes ({@code blocked}); the
     * Argus rejection is 43. Real feed pages here are ~150-270KB, so anything
     * under this is a rejection of some kind.
     */
    private static final int MIN_PLAUSIBLE_BODY = 512;

    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "feed-api");
        t.setPriority(Thread.NORM_PRIORITY - 1);
        return t;
    });

    /** One request at a time; a second caller is rejected rather than queued. */
    private static final AtomicBoolean IN_FLIGHT = new AtomicBoolean(false);

    private FeedApi() {
    }

    public interface Callback {
        /**
         * @param root      the whole decoded response object
         * @param awemeList {@code aweme_list}, or {@code null} when the endpoint
         *                  does not carry one (e.g. the collection-folders list)
         * @param url       the URL actually requested, for the pump's existing
         *                  URL-keyed routing (it keys off {@code /tab/feed},
         *                  {@code /history/read}, …)
         */
        void onPage(JSONObject root, @Nullable JSONArray awemeList, String url);

        /**
         * @param blocked {@code true} when the server rejected the request on
         *                identity grounds (the {@code blocked} body, an Argus
         *                {@code 403}, or an unexpected empty/short body) rather
         *                than a decoding or network error. This is the case that
         *                warrants falling back to the WebView, so the two are
         *                kept distinct.
         */
        void onFailed(String reason, boolean blocked);
    }

    // ---- identity ---------------------------------------------------------

    /**
     * Whether this process holds a cookie that makes it look like a real
     * session to douyin.
     * <p>
     * {@code ttwid} is the specific one that matters here: it is douyin's
     * device/anti-abuse identity cookie. <b>Corrected 2026-10-29:</b> this used
     * to claim plain anonymous use worked without it. It does not — measured on
     * the TV, a genuinely empty jar (after {@code pm clear}) returns a 0-byte
     * body where the same request with {@code ttwid} returns a full feed. The
     * earlier "empty cookie jar is fine" result was obtained by replaying a
     * request <em>inside the pump's page</em>, which had already been issued one.
     * <p>
     * A caller that needs this and does not have it should call
     * {@link #ensureIdentity()} first — the cookie can be obtained with a plain
     * request, with no WebView involved. See {@link #registerTtwid}.
     */
    public static boolean hasIdentity() {
        String cookie = cookieHeader(BASE);
        if (cookie == null || cookie.isEmpty()) return false;
        return cookie.contains("ttwid=") || cookie.contains("sessionid=");
    }

    /**
     * The {@code __ac_nonce} douyin's edge expects to see on a ttwid
     * registration, carried over from a plain page fetch as a cookie.
     */
    private static final String NONCE_COOKIE = "__ac_nonce";

    private static final String TTWID_REGISTER_URL =
            "https://ttwid.bytedance.com/ttwid/union/register/";

    /**
     * Makes the self-registered {@code ttwid} a persistent cookie rather than a
     * session one. See {@link #ensureIdentity()} — without this Chromium keeps
     * it in memory only and the identity is re-registered on every cold start.
     */
    private static final String TTWID_PERSIST_ATTRS = "; Max-Age=31536000; Path=/";

    /**
     * Registration body. {@code aid} and {@code service} name douyin itself, so
     * the issued cookie is scoped for {@code www.douyin.com} rather than some
     * sibling property.
     */
    private static final String TTWID_REGISTER_BODY =
            "{\"region\":\"cn\",\"aid\":6383,\"needFid\":false,"
                    + "\"service\":\"www.douyin.com\","
                    + "\"migrate_info\":{\"ticket\":\"\",\"source\":\"node\"},"
                    + "\"cbUrlProtocol\":\"https\",\"union\":true}";

    /**
     * True once {@link #ensureIdentity()} has run in this process, so the
     * bootstrap is attempted at most once per launch rather than on every
     * request that finds the jar empty.
     */
    private static final AtomicBoolean IDENTITY_ATTEMPTED = new AtomicBoolean(false);

    /**
     * Makes sure the jar holds a {@code ttwid}, registering one over HTTP if
     * not, and reports whether the jar now has an identity.
     * <p>
     * <b>Blocking</b> — one or two network round trips. Callers on the main
     * thread must move off it; {@link FeedBackfill} runs on its own thread.
     * <p>
     * This is what makes the native path independent of the WebView. Measured
     * 2026-10-29: a fresh install has no {@code ttwid} and every feed request
     * comes back a 0-byte {@code blocked}; the registration below returns one,
     * and the identical feed request then succeeds. It worked from the dev
     * machine's Malaysian egress too, which had never got a feed response
     * before — so the earlier reading that the residual gate was IP reputation
     * was at least partly the missing cookie.
     */
    public static boolean ensureIdentity() {
        if (hasIdentity()) return true;
        if (!IDENTITY_ATTEMPTED.compareAndSet(false, true)) return hasIdentity();

        try {
            // Step 1: a plain GET for the nonce cookie. Its body is irrelevant;
            // only the Set-Cookie matters, and it is what the registration
            // endpoint checks for.
            String nonce = fetchNonce();
            if (nonce == null || nonce.isEmpty()) {
                Log.w(TAG, "no __ac_nonce issued; cannot register ttwid");
                return false;
            }

            // Step 2: the registration itself. The ttwid comes back as a
            // Set-Cookie on the response, scoped to .bytedance.com — it is
            // re-scoped to douyin.com below, which is the domain the API calls
            // actually read.
            String ttwid = registerTtwid(nonce);
            if (ttwid == null || ttwid.isEmpty()) {
                Log.w(TAG, "ttwid registration returned no cookie");
                return false;
            }

            // Max-Age/Path for the same reason CookieImportHelper writes them:
            // a cookie with no expiry is a session cookie, which Chromium never
            // persists to disk. Without this the identity is re-registered on
            // every cold start — two extra network round-trips on the critical
            // path, and a fresh anonymous identity each launch. It used to be
            // refreshed implicitly by the page loading douyin.com; the native
            // transport loads no page, so the expiry has to be explicit.
            CookieManager.getInstance().setCookie(
                    BASE, "ttwid=" + ttwid + TTWID_PERSIST_ATTRS);
            Log.i(TAG, "registered ttwid len=" + ttwid.length()
                    + " accepted=" + hasIdentity());
            return hasIdentity();
        } catch (Exception e) {
            Log.w(TAG, "ttwid bootstrap failed: " + e);
            return false;
        }
    }

    /** @return the {@code __ac_nonce} value from a plain page fetch, or null. */
    @Nullable
    private static String fetchNonce() throws Exception {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(BASE + "/").openConnection();
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestProperty("User-Agent", DouyinConstants.DESKTOP_USER_AGENT);
            conn.setRequestProperty("Accept", "text/html,application/xhtml+xml,*/*");
            conn.getResponseCode();
            return findCookie(conn, NONCE_COOKIE);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** @return the {@code ttwid} value from the registration response, or null. */
    @Nullable
    private static String registerTtwid(String nonce) throws Exception {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(TTWID_REGISTER_URL).openConnection();
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("User-Agent", DouyinConstants.DESKTOP_USER_AGENT);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Cookie", NONCE_COOKIE + "=" + nonce);
            conn.getOutputStream().write(TTWID_REGISTER_BODY.getBytes(StandardCharsets.UTF_8));

            int status = conn.getResponseCode();
            if (status != 200) {
                Log.w(TAG, "ttwid register http " + status);
                return null;
            }
            return findCookie(conn, "ttwid");
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /**
     * Scans a response's {@code Set-Cookie} headers for {@code name}.
     * <p>
     * Hand-rolled because {@link HttpURLConnection} exposes the headers as an
     * unparsed map and drops the cookie attributes — only the first token before
     * the first {@code ;} is wanted here.
     */
    @Nullable
    private static String findCookie(HttpURLConnection conn, String name) {
        Map<String, List<String>> headers = conn.getHeaderFields();
        if (headers == null) return null;
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            String key = entry.getKey();
            if (key == null || !"set-cookie".equalsIgnoreCase(key)) continue;
            for (String value : entry.getValue()) {
                if (value == null) continue;
                String prefix = name + "=";
                if (!value.regionMatches(true, 0, prefix, 0, prefix.length())) continue;
                int end = value.indexOf(';');
                String raw = end >= 0 ? value.substring(0, end) : value;
                return raw.substring(prefix.length());
            }
        }
        return null;
    }

    /**
     * The process-wide cookie jar, which is the same store the pump WebView and
     * ExoPlayer's data source already read — so a session imported by
     * {@code CookieImportHelper} reaches this client with no extra plumbing.
     */
    @Nullable
    private static String cookieHeader(String url) {
        try {
            // No flush() on purpose: this runs per request and flush() is a
            // blocking disk write. getCookie() returns the live in-memory value.
            return CookieManager.getInstance().getCookie(url);
        } catch (Exception e) {
            return null;
        }
    }

    // ---- URL construction -------------------------------------------------

    /**
     * Builds a request URL from a path and the params the endpoint actually
     * needs.
     * <p>
     * Deliberately small. The pump builds a ~40-parameter environment block
     * ({@code browser_version}, {@code cpu_core_num}, {@code device_memory},
     * {@code engine_name}, …), but measurement showed it is ceremony:
     * {@code ?aid=6383} alone returns a full feed. Sending the minimum also
     * avoids implying capabilities the device does not have.
     * <p>
     * Package-private and {@code String}-returning so a JVM unit test can
     * assert the anti-patterns ({@code timestamp}, {@code a_bogus},
     * {@code X-Bogus}) never appear.
     */
    static String buildUrl(String path, Map<String, String> params) {
        StringBuilder sb = new StringBuilder(BASE).append(path);
        // LinkedHashMap at every call site, so param order is the insertion
        // order and the URL is stable for logging and tests.
        sb.append('?');
        boolean first = true;
        for (Map.Entry<String, String> e : params.entrySet()) {
            if (e.getValue() == null) continue;
            if (!first) sb.append('&');
            first = false;
            sb.append(encode(e.getKey())).append('=').append(encode(e.getValue()));
        }
        return sb.toString();
    }

    /** The params every one of these endpoints wants, and nothing more. */
    private static Map<String, String> baseParams() {
        Map<String, String> p = new LinkedHashMap<>();
        p.put("device_platform", "webapp");
        p.put("aid", "6383");
        p.put("channel", "channel_pc_web");
        p.put("version_code", "170400");
        p.put("version_name", "17.4.0");
        p.put("platform", "PC");
        return p;
    }

    private static String encode(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    // ---- endpoints --------------------------------------------------------

    /**
     * For-you feed. Paginates with {@code refresh_index}.
     * <p>
     * {@code tab/feed} rather than {@code module/feed} (精选): measured,
     * {@code module/feed} answers {@code status_code 4} ("啊哦，服务器打瞌睡了")
     * both signed and unsigned, so it is not a signature problem and is simply
     * not usable as a standalone API. {@code tab/feed} is what the app's own
     * captured traffic uses.
     */
    public static boolean requestFeedPage(long refreshIndex, int count, Callback cb) {
        return get(feedPageUrl(refreshIndex, count), false, cb);
    }

    /** The for-you page URL. Shared with native transports that fetch it themselves. */
    public static String feedPageUrl(long refreshIndex, int count) {
        return buildUrl("/aweme/v1/web/tab/feed/", feedPageParams(refreshIndex, count));
    }

    /** The path {@link #requestFeedPage} hits, exposed so callers can match it. */
    public static final String FEED_PATH = "/aweme/v1/web/tab/feed/";

    /**
     * The {@code refresh_index} a pager should start from.
     * <p>
     * Not 1. Measured on the TV: {@code refresh_index=1} is the feed's first
     * page and returns 2 items where every later value returns 3-6, and it is
     * the sole reason this endpoint was believed to cap at two items per page —
     * every early probe used it. It is the value's own outlier, not the floor,
     * so a pager that starts at 2 never sees it.
     */
    public static final long FIRST_FEED_REFRESH_INDEX = 2;

    /**
     * {@link Callback#onFailed}'s reason when the single-flight client was
     * already busy, i.e. the request was never attempted.
     * <p>
     * Worth naming: callers must not count this as the endpoint failing, since
     * it says nothing about the endpoint at all.
     */
    public static final String REASON_BUSY = "busy";

    /**
     * The feed request's params, separated from the request so a JVM test can
     * assert what a non-diagnostic caller would actually send.
     * <p>
     * {@code count} is passed through even though measurement showed the server
     * ignores it for this endpoint (10/20/50 all returned 2 items) — it is what
     * the page's own client sends, and dropping it would be a change with no
     * evidence behind it. <b>What matters is what is absent:</b> see the class
     * comment on {@code timestamp}/{@code a_bogus}.
     */
    static Map<String, String> feedPageParams(long refreshIndex, int count) {
        Map<String, String> p = baseParams();
        p.put("count", String.valueOf(count));
        p.put("refresh_index", String.valueOf(refreshIndex));
        return p;
    }

    /**
     * One creator's posted videos, paginated by {@code max_cursor}.
     * <p>
     * The URL builders below are the single source of truth for what this class
     * requests: {@code requestX} uses one, and so does the pump's native
     * transport, which needs the URL itself in order to route the body. Every
     * one of the pump's URL matchers is a path substring, so a URL built here
     * dispatches exactly as the in-page fetch it replaces did.
     */
    public static String creatorPostUrl(String secUid, long maxCursor) {
        Map<String, String> p = baseParams();
        p.put("sec_user_id", secUid);
        p.put("max_cursor", String.valueOf(maxCursor));
        p.put("min_cursor", "0");
        p.put("count", "18");
        return buildUrl("/aweme/v1/web/aweme/post/", p);
    }

    public static boolean requestCreatorPost(String secUid, long maxCursor, Callback cb) {
        if (secUid == null || secUid.isEmpty()) {
            cb.onFailed("no sec_user_id", false);
            return false;
        }
        return get(creatorPostUrl(secUid, maxCursor), false, cb);
    }

    /** Watch history — doubles as the watched-store sync source. */
    public static String historyUrl(long maxCursor) {
        Map<String, String> p = baseParams();
        p.put("count", "20");
        p.put("max_cursor", String.valueOf(maxCursor));
        p.put("min_cursor", "0");
        return buildUrl("/aweme/v1/web/history/read/", p);
    }

    public static boolean requestHistory(long maxCursor, Callback cb) {
        return get(historyUrl(maxCursor), false, cb);
    }

    /** 喜欢 — the user's liked videos. */
    public static String likesUrl(long maxCursor) {
        Map<String, String> p = baseParams();
        p.put("count", "18");
        p.put("max_cursor", String.valueOf(maxCursor));
        p.put("min_cursor", "0");
        return buildUrl("/aweme/v1/web/aweme/favorite/", p);
    }

    public static boolean requestLikes(long maxCursor, Callback cb) {
        return get(likesUrl(maxCursor), false, cb);
    }

    /**
     * 收藏 › 素材 — the collection folders.
     * <p>
     * Note the cursor param is {@code cursor}, not {@code max_cursor} like its
     * siblings.
     */
    public static String collectFoldersUrl(long cursor) {
        Map<String, String> p = baseParams();
        p.put("count", "20");
        p.put("cursor", String.valueOf(cursor));
        return buildUrl("/aweme/v1/web/collects/list/", p);
    }

    public static boolean requestCollectFolders(long cursor, Callback cb) {
        return get(collectFoldersUrl(cursor), false, cb);
    }

    /**
     * 收藏 › 视频 — the flat list of collected videos.
     * <p>
     * <b>POST.</b> A GET to this same path 404s with
     * {@code Unsupported path(Janus)} — confirmed both in the pump's own code
     * comment and by direct measurement. The signed URL covers the query only,
     * and an empty JSON object is what the page's client sends.
     */
    public static String collectVideosUrl(long cursor) {
        Map<String, String> p = baseParams();
        p.put("count", "18");
        p.put("cursor", String.valueOf(cursor));
        return buildUrl("/aweme/v1/web/aweme/listcollection/", p);
    }

    /** The one account list served over POST; see {@link #collectVideosUrl}. */
    public static final boolean COLLECT_VIDEOS_IS_POST = true;

    public static boolean requestCollectVideos(long cursor, Callback cb) {
        return get(collectVideosUrl(cursor), COLLECT_VIDEOS_IS_POST, cb);
    }

    /** The videos inside one 素材 folder. */
    public static String collectItemsUrl(String collectsId, long cursor) {
        Map<String, String> p = baseParams();
        p.put("collects_id", collectsId);
        p.put("count", "18");
        p.put("cursor", String.valueOf(cursor));
        return buildUrl("/aweme/v1/web/collects/video/list/", p);
    }

    public static boolean requestCollectItems(String collectsId, long cursor, Callback cb) {
        if (collectsId == null || collectsId.isEmpty()) {
            cb.onFailed("no collects_id", false);
            return false;
        }
        return get(collectItemsUrl(collectsId, cursor), false, cb);
    }

    /**
     * The signed-in account's own profile — what {@code LoginStatusChecker}
     * asks to decide whether the current cookie is a live session.
     * <p>
     * Verified 2026-10-31 in a real session: {@code status_code=0} with a
     * {@code user} object carrying the real nickname, unsigned and with no
     * {@code uifid}. Unlike the account <em>list</em> endpoints (likes,
     * collections, creator posts) this one is not behind the signature gate,
     * and it answers {@code status_code=8} with {@code user=null} when signed
     * out rather than refusing the request — so the signed-out case is a
     * definite answer, not an error. See {@code docs/webview-removal-plan.md}.
     */
    public static String profileSelfUrl() {
        return buildUrl("/aweme/v1/web/user/profile/self/", baseParams());
    }

    // ---- transport --------------------------------------------------------

    /**
     * What {@link #dispatch} hands a request's outcome to. Two implementations:
     * one that parses a feed page into {@code aweme_list}, and one that passes
     * the body through untouched.
     */
    private interface ResponseHandler {
        void ok(String url, byte[] bytes, String body);

        void fail(String reason, boolean blocked);
    }

    /**
     * Runs one request on the single worker, single-flight.
     * <p>
     * The seam every caller goes through, so the busy/worker/timeout policy is
     * stated once.
     */
    private static boolean dispatch(String url, boolean post, ResponseHandler handler) {
        return dispatch(url, post, handler, false);
    }

    /** @param allowSmallBody see {@link #requestSmallBody}; the default is the strict feed rule. */
    private static boolean dispatch(String url, boolean post, ResponseHandler handler,
                                    boolean allowSmallBody) {
        if (!IN_FLIGHT.compareAndSet(false, true)) {
            Log.d(TAG, "busy, dropping " + pathOf(url));
            handler.fail(REASON_BUSY, false);
            return false;
        }
        WORKER.execute(() -> {
            try {
                fetch(url, post, handler, allowSmallBody);
            } finally {
                IN_FLIGHT.set(false);
            }
        });
        return true;
    }

    private static boolean get(String url, boolean post, Callback cb) {
        return dispatch(url, post, new ResponseHandler() {
            @Override
            public void ok(String url, byte[] bytes, String body) {
                onFeedBody(url, bytes, body, cb);
            }

            @Override
            public void fail(String reason, boolean blocked) {
                cb.onFailed(reason, blocked);
            }
        });
    }

    /**
     * The raw-body half of the seam: hands the response through unparsed.
     * <p>
     * This exists so {@code FeedPumpController} can keep its own response
     * routing, which is keyed on the request URL and already handles every
     * endpoint — feed pages, history, the account lists, creator posts. Feeding
     * it bodies from here is what replaces the pump's WebView <em>transport</em>
     * without touching any of its state machine: the pump already builds the
     * same URLs, and every one of its matchers is a path substring, so a
     * natively fetched body routes exactly as a captured one did.
     */
    public static boolean requestBody(String url, boolean post, BodyCallback cb) {
        if (url == null || url.isEmpty()) {
            cb.onFailed("no url", false);
            return false;
        }
        return dispatch(url, post, new ResponseHandler() {
            @Override
            public void ok(String requested, byte[] bytes, String body) {
                cb.onBody(requested, body);
            }

            @Override
            public void fail(String reason, boolean blocked) {
                cb.onFailed(reason, blocked);
            }
        });
    }

    /** Receives one API response verbatim, keyed by the URL that produced it. */
    public interface BodyCallback {
        /**
         * @param url  the URL actually requested, so a URL-keyed router can
         *             dispatch on it exactly as it does for a captured body
         * @param body the response text, unparsed
         */
        void onBody(String url, String body);

        /** @param blocked see {@link Callback#onFailed} */
        void onFailed(String reason, boolean blocked);
    }

    /**
     * Like {@link #requestBody} but without the block-page size gate.
     * <p>
     * The gate in {@link #fetch} exists because a rejected <em>feed</em> request
     * is a fixed short body ({@code blocked}, 7 bytes) and a 200 is otherwise
     * indistinguishable from a real answer. It is not a general rule about
     * douyin's API: {@code /user/profile/self/} legitimately answers a signed-out
     * caller with a 343-byte {@code status_code=8} document, which the gate would
     * misreport as {@code blocked}. Measured 2026-10-31 —
     * {@code tools/probe/ProfileSelfShape.java}.
     * <p>
     * So this does <em>not</em> relax the rule for the feed; it asks for it to be
     * skipped for one endpoint whose small-body semantics are known. Callers here
     * must therefore interpret {@code status_code} themselves rather than relying
     * on the transport to have classified the response. A real {@code blocked}
     * body still fails: it is not JSON.
     */
    public static boolean requestSmallBody(String url, BodyCallback cb) {
        if (url == null || url.isEmpty()) {
            cb.onFailed("no url", false);
            return false;
        }
        return dispatch(url, false, new ResponseHandler() {
            @Override
            public void ok(String requested, byte[] bytes, String body) {
                cb.onBody(requested, body);
            }

            @Override
            public void fail(String reason, boolean blocked) {
                cb.onFailed(reason, blocked);
            }
        }, /* allowSmallBody= */ true);
    }

    /**
     * Parses a feed-shaped body and reports it through the caller's {@link Callback}.
     * <p>
     * Only the feed endpoints go through here — {@link #requestBody} callers get
     * the bytes untouched. Both arrive from {@link #fetch}, which is the only
     * place that knows about status codes and the cookie jar.
     */
    private static void onFeedBody(String url, byte[] bytes, String body, Callback cb) {
        try {
            JSONObject root = new JSONObject(body);
            JSONArray list = root.optJSONArray("aweme_list");
            if (list == null) list = root.optJSONArray("awemeList");

            int code = root.optInt("status_code", 0);
            if (code != 0 && list == null) {
                String msg = root.optString("status_msg", "");
                Log.w(TAG, "api error " + pathOf(url) + " code=" + code + " msg=" + msg);
                cb.onFailed("status_code " + code + " " + msg, false);
                return;
            }

            Log.d(TAG, "ok " + pathOf(url) + " code=" + code
                    + " items=" + (list != null ? list.length() : -1)
                    + " bytes=" + bytes.length);
            cb.onPage(root, list, url);

        } catch (Exception e) {
            // A malformed body lands here too, which is the right call: an
            // unparseable response is a failure of this path regardless of why.
            Log.w(TAG, "unparseable body from " + pathOf(url) + ": " + e);
            cb.onFailed(String.valueOf(e), false);
        }
    }

    /** Performs one request and reports the body, without interpreting it. */
    private static void fetch(String url, boolean post, ResponseHandler handler) {
        fetch(url, post, handler, false);
    }

    private static void fetch(String url, boolean post, ResponseHandler handler,
                              boolean allowSmallBody) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", DouyinConstants.DESKTOP_USER_AGENT);
            // The load-bearing header. See the class comment.
            conn.setRequestProperty("Referer", REFERER);
            conn.setRequestProperty("Accept", "application/json, text/plain, */*");
            conn.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en-US;q=0.8");
            String cookie = cookieHeader(BASE);
            if (cookie != null && !cookie.isEmpty()) {
                conn.setRequestProperty("Cookie", cookie);
            }

            if (post) {
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json");
                // The signed URL covers the query string only, so the body is
                // an empty object — what the page's own client sends.
                conn.getOutputStream().write("{}".getBytes(StandardCharsets.UTF_8));
            }

            int status = conn.getResponseCode();
            InputStream raw = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
            byte[] bytes = raw != null ? readAll(raw) : new byte[0];
            String body = new String(bytes, StandardCharsets.UTF_8);

            if (status == 403) {
                // Argus. Almost always a timestamp/signature we should not have
                // sent, or an identity the edge does not like.
                Log.w(TAG, "403 for " + pathOf(url) + " body=" + brief(body));
                handler.fail("http 403 " + brief(body), true);
                return;
            }
            if (status != 200) {
                handler.fail("http " + status, status >= 500);
                return;
            }
            if (bytes.length < MIN_PLAUSIBLE_BODY && !allowSmallBody) {
                // "blocked" (7 bytes) and friends land here.
                Log.w(TAG, "short body for " + pathOf(url) + " len=" + bytes.length
                        + " body=" + brief(body));
                handler.fail("short body " + brief(body), true);
                return;
            }

            handler.ok(url, bytes, body);

        } catch (Exception e) {
            Log.w(TAG, "request failed " + pathOf(url) + ": " + e);
            handler.fail(String.valueOf(e), false);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) >= 0) {
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    /** Path without the query, for log lines that stay readable. */
    private static String pathOf(String url) {
        int q = url.indexOf('?');
        return q >= 0 ? url.substring(0, q) : url;
    }

    private static String brief(String body) {
        if (body == null) return "";
        String flat = body.replaceAll("\\s+", " ").trim();
        return flat.length() > 120 ? flat.substring(0, 120) : flat;
    }
}
