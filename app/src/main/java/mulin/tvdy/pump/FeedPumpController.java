package mulin.tvdy.pump;



import android.app.Activity;

import android.graphics.Bitmap;

import android.os.Build;

import android.os.Handler;

import android.os.Looper;

import android.os.SystemClock;

import android.util.Log;

import android.view.View;

import android.view.ViewGroup;

import android.webkit.ConsoleMessage;

import android.webkit.CookieManager;

import android.webkit.JavascriptInterface;

import android.webkit.RenderProcessGoneDetail;

import android.webkit.WebChromeClient;

import android.webkit.WebResourceRequest;

import android.webkit.WebResourceResponse;

import android.webkit.WebSettings;

import android.webkit.WebView;

import android.webkit.WebViewClient;



import androidx.webkit.ServiceWorkerClientCompat;

import androidx.webkit.ServiceWorkerControllerCompat;

import androidx.webkit.WebViewCompat;

import androidx.webkit.WebViewFeature;



import org.json.JSONArray;

import org.json.JSONObject;



import java.util.ArrayList;

import java.util.Collections;

import java.util.List;



import mulin.tvdy.DeviceUtils;

import mulin.tvdy.data.FeedApi;

import mulin.tvdy.DouyinConstants;

import mulin.tvdy.StartupTrace;

import mulin.tvdy.data.CreatorVideoRepository;
import mulin.tvdy.data.FeedFolder;

import mulin.tvdy.data.FeedRepository;

import mulin.tvdy.data.FeedVideo;

import mulin.tvdy.data.PageRequester;

import mulin.tvdy.data.ScopedVideoRepository;

import mulin.tvdy.data.WatchedAwemeStore;



/**

 * Hidden WebView "data pump": loads douyin.com, hooks fetch/XHR to capture feed

 * JSON the page fetches with valid Argus signatures, and buffers items for native

 * ExoPlayer playback.

 * <p>

 * Pagination never rebuilds or re-signs feed URLs — that path is rejected by

 * Douyin (404/403). When the buffer runs low we nudge the page (scroll / next

 * button) so its own client requests the next page.

 */

public final class FeedPumpController implements PageRequester {



    private static final String TAG = "FeedPump";

    private static final int MAX_RENDERER_REBUILDS = 3;

    private static final long[] KICKSTART_DELAYS_PHONE_MS = {800, 2_000, 5_000, 10_000};

    // The first entry is a bare floor before the very first nudge, not a
    // retry: a fast box can have douyin's page runtime up in a few hundred
    // ms, and waiting a fixed 800ms just added that to the cold start.
    private static final long[] KICKSTART_DELAYS_TV_MS = {300, 1_000, 2_500, 6_000, 12_000, 20_000, 30_000};

    private static final long PAGE_INTERACTIVE_FALLBACK_MS = 20_000;

    // 精选 usually boots straight into the feed, which is why the pump starts
    // there (home reaches interactive and then redirects itself to 精选, so it
    // pays the whole SPA boot twice). For anonymous sessions it occasionally
    // serves only the page shell and never runs the SPA at all - measured, 1
    // of 3 cold starts sat at bodyLen=760 with zero API calls for 40s. Home
    // always converges on 精选, so a reload to it costs the double boot we were
    // avoiding but does recover.
    private static final long JINGXUAN_FALLBACK_MS = 5_000;

    /**
     * First check for the 精选 guard. The check re-arms while the document is
     * still loading, so this is when the guard starts looking, not when it
     * gives up - see {@link #scheduleJingxuanFallback()}.
     */
    private static final long JINGXUAN_FALLBACK_RECHECK_MS = 2_000;

    /** Ceiling on the re-arming 精选 guard: past this, reload home regardless. */
    private static final long JINGXUAN_FALLBACK_HARD_CAP_MS = 30_000;

    /**
     * Silence required after the document finishes loading before the 精选
     * guard may conclude the page will never call. Reloading the moment
     * {@code onPageFinished} lands would abort pages that call just after it.
     */
    private static final long JINGXUAN_FALLBACK_GRACE_MS = 5_000;

    private static final long PAGE_FETCH_TIMEOUT_MS = 20_000;

    private static final long PAGE_FETCH_TIMEOUT_ACTIVE_MS = 45_000;

    private static final int MAX_PAGE_FETCH_RETRIES = 3;

    private static final int MAX_PAGE_FETCH_TIMEOUT_EXTENSIONS = 4;

    private static final long PAGE_FETCH_RETRY_DELAY_MS = 2_000;

    // How long we trust the page to follow its binary feed response with a
    // JSON one before nudging again. While this is pending, nudgePageForFeed()
    // refuses to act, so this value is a hard floor on how long a cold start
    // can sit doing nothing if that follow-up never comes.
    //
    // Tried cutting this to 2.5s on the theory that the window was dead time.
    // Measured on the TV: the nudge did move earlier (lite binary +24.0s, nudge
    // +25.3s instead of +32.0s) but the feed still arrived at +33.8s against a
    // +33.4s baseline. The nudge was not the gate - the page needs ~7s on this
    // CPU to answer the pagination nudge, and that latency is not ours to
    // tune. Left at 8s rather than changed for no measured gain.
    private static final long LITE_JSON_FALLBACK_MS = 8_000;

    private static final int PUMP_LOW_WATER_MARK = 5;



    public interface Listener {

        void onPumpStatus(String message);



        void onPumpError(String message);



        /** Watch-history store grew; purge already-queued watched items. */
        default void onWatchHistoryUpdated() {
        }

    }



    private final Activity host;

    private final Handler handler = new Handler(Looper.getMainLooper());

    private final FeedRepository repository = FeedRepository.getInstance();

    private final boolean television;

    private final long[] kickstartDelays;

    private final List<Runnable> kickstartRunnables = new ArrayList<>();

    private ViewGroup container;

    private WebView webView;

    private Listener listener;

    private int rendererRebuilds = 0;

    private int kickstartGeneration = 0;

    private int apiCallsSeen = 0;

    /** Count of images/fonts never fetched because the pump view is invisible. */

    private int blockedResourceCount = 0;

    /**
     * Diagnostic A/B switch. When set, the pump injects no JavaScript into the
     * page at all - no document-start hooks, no service-worker interception,
     * no synthetic nudge events. The page then behaves exactly as it would in
     * a plain WebView, which is what separates "our injection breaks douyin's
     * SPA" from "this box cannot run douyin's SPA".
     * <p>
     * Set from {@code PlayerActivity} via {@code am start -e tvdy_skip_hooks 1}.
     * Static because the pump is built during {@code onCreate}, before there is
     * anywhere else to carry the flag.
     */
    public static boolean skipHookInjection = false;

    /**
     * Run the pump without a WebView: every request it would have made through
     * the loaded page's own signed XHR is made by {@link FeedApi} instead, and
     * the response is handed to the same {@link #handleFeedData} the page's
     * capture used to go through.
     * <p>
     * <b>Why this is a mode on the pump and not a second feed source.</b>
     * {@code handleFeedData} routes on the URL and parses the body, and nothing
     * else in it knows or cares where the bytes came from — the WebView was only
     * ever the transport for douyin's own signed requests. So the migration is a
     * transport swap behind one seam, not a rewrite of the feed pipeline: the
     * dedup, the watched filter, the snapshot persistence and the cursor bookkeeping
     * all stay exactly where they were, and every endpoint the pump already
     * understood (for-you, creator posts, 喜欢/历史/收藏, 素材 folders) becomes
     * native the moment its URL can be built without the page. That is why a
     * separate {@code PageRequester} for the feed was the wrong shape — it would
     * have been a second router for one of the endpoints, drifting from this one.
     * <p>
     * <b>What is still WebView-only, and therefore broken in this mode:</b>
     * anything that reads the <em>page</em> rather than an endpoint — the login
     * probe and {@code SCRAPE_EMBEDDED_FEED} — plus the boot machinery
     * (kickstart ladder, hook ticker, 精选 fallback, page-fetch timeouts) which
     * exists only to coax the SPA into making its first request. None of it is
     * started here. The account lists fetch natively but their cursors still
     * come from {@code FeedPaginationState}, which is fed by the same captures,
     * so they work; see {@code docs/native-api-migration.md} for what is left.
     * <p>
     * <b>This is the default since 2026-10-31.</b> {@code PlayerActivity} sets
     * it from its own launch resolution, which yields {@code true} unless
     * {@code --ez tvdy_webview_feed true} opted back into the SPA. The field
     * itself stays {@code false} as a declared value only so a path that never
     * reaches {@code PlayerActivity} (a test, a future entry point) keeps the
     * conservative WebView behaviour rather than silently going native.
     * <p>
     * Static for the same reason as {@link #skipHookInjection}: the mode has to
     * be known during {@code onCreate}, before there is anywhere else to keep it.
     */
    public static boolean nativeTransport = false;

    /**
     * Diagnostic override for {@link #JINGXUAN_FALLBACK_MS}: {@code 0} keeps the
     * constant, a positive value changes the window, and a negative value
     * disables the fallback so the first page load is never interrupted. Set
     * from {@code PlayerActivity} via {@code -e tvdy_jingxuan_fallback_ms N}.
     */
    public static long jingxuanFallbackMsOverride = 0;

    /** Reset per document so {@link #injectHooks()} sends INSTALL_HOOKS once. */

    private boolean hooksInjectedForDocument = false;

    private boolean pageInteractive = false;

    /**
     * When the current document reached {@code onPageFinished}, or 0 while it is
     * still loading. {@link #pageInteractive} is not this signal: it flips at
     * 50% progress, which a TV box reports while the document is still empty.
     * The 精选 guard needs the real one - see {@link #scheduleJingxuanFallback()}.
     */
    private long documentLoadedAtMs = 0;

    private final FeedPaginationState paginationState = new FeedPaginationState();

    private final FeedPaginationState creatorPaginationState = new FeedPaginationState();

    private final CreatorVideoRepository creatorRepository = CreatorVideoRepository.getInstance();

    private final ScopedVideoRepository scopedRepository = ScopedVideoRepository.getInstance();

    private boolean creatorMode = false;

    /**
     * True while the pump is fetching one of the account-scoped browsable lists
     * (喜欢 / 历史观看 / 收藏) rather than the for-you feed or a creator's posts.
     * See {@link ScopedVideoRepository} for why these never touch the
     * {@code FeedRepository} queue.
     */
    private boolean listMode = false;

    /** Cursor for the currently-loading list layer. */
    private long listCursor = 0;

    private int listPagesFetched = 0;

    private int listFetchFailures = 0;

    /**
     * 收藏 is browsed as one flat video grid assembled from two sources: the
     * 视频 tab (flat), then each 素材 folder. These track the folder pass.
     * {@code materialFolderId} is null during the 视频 tab and set once the
     * folder pass begins; {@code materialFoldersRequested} records whether the
     * folder list has been asked for, so an empty result is not re-requested.
     */
    private String materialFolderId;
    private int materialFolderIndex = -1;
    private boolean materialFoldersRequested = false;

    private static final int MAX_LIST_PAGES = 5;

    private static final int MAX_LIST_FETCH_FAILURES = 6;

    /** True only when we fell back to loading {@code /user/{sec_uid}} in the WebView. */
    private boolean creatorNavigatedToProfile = false;

    private String activeCreatorSecUid;

    private Runnable hookTicker;

    private Runnable pageInteractiveFallback;

    private Runnable jingxuanFallback;

    /** One fallback per pump, so a reload that also stalls cannot loop. */
    private boolean jingxuanFallbackUsed = false;

    private Runnable pageFetchTimeout;

    private boolean pageFetchInFlight = false;

    private int pageFetchRetryCount = 0;

    private int apiCallsSeenAtNudge = 0;

    private int pageFetchTimeoutExtensions = 0;

    /**
     * Page size asked of the native feed endpoint. The server largely ignores
     * it — measured ~5 items per page regardless, see
     * {@code FeedWalkProbe} — and it is sent only so the request looks like the
     * page's own. {@code NATIVE_MAX_CONSECUTIVE_FAILURES} is the thing that
     * actually governs this transport's behaviour under load.
     */
    private static final int NATIVE_PAGE_SIZE = 12;

    /**
     * Non-{@code busy} failures tolerated in a row before the native transport
     * gives up and says so. Three, for the same reason {@code FeedWalkProbe}
     * retries: this TV's Wi-Fi reassociates about once a minute, and a dropped
     * packet is not an answer from the endpoint. A {@code blocked} response is
     * an answer, but it still takes this many to stop — one 403 can be a
     * transient edge node, and the cost of continuing is one more request.
     */
    private static final int NATIVE_MAX_CONSECUTIVE_FAILURES = 3;

    /** True while a native page request of ours is outstanding. */
    private boolean nativePageInFlight = false;

    /** How many native pages have been asked for, so the first can seed the cursor. */
    private int nativePagesRequested = 0;

    /** Consecutive non-{@code busy} native failures; reset by any delivered page. */
    private int nativeFailures = 0;

    /**
     * Set once {@link #NATIVE_MAX_CONSECUTIVE_FAILURES} have been reached, and
     * never cleared: it stops the transport from being restarted by the
     * repository's next refill. Latching is the point — a run of failures is a
     * verdict, and re-running it would only spend the link re-proving it.
     */
    private boolean nativeGivenUp = false;

    /**
     * True while the WebView exists only to give the page a context that can
     * sign, not to carry the for-you feed.
     * <p>
     * In {@link #nativeTransport} mode there is no WebView at startup at all —
     * that is the whole point of the native feed. The account-scoped features
     * (creator posts, 喜欢/收藏/历史 lists) still need a real page to produce
     * {@code a_bogus}/{@code X-Bogus}, so one is built on demand the first time
     * the user opens one of them. In that state the boot ladder that exists to
     * coax the SPA into fetching the feed must stay off: the native transport
     * already owns the queue, and a kickstart or a 精选 reload here would spend
     * the link re-fetching pages we then drop.
     */
    private boolean signerOnly = false;

    /**
     * Runs once the lazily-built signer WebView can actually sign. Set by
     * {@link #loadCreatorProfile}/{@link #loadUserList} when they had to build
     * the WebView themselves, and invoked by {@link #pollSignerReady}.
     */
    private Runnable pendingSignerAction;

    /** True while a {@link #pollSignerReady} chain is running, so the two page
     *  callbacks cannot start overlapping chains for the same document. */
    private boolean signerPollInFlight = false;

    /**
     * True only while {@link #handleFeedData} is processing a body the native
     * transport itself fetched.
     * <p>
     * The native drop-gate below keys on the URL, and a natively fetched feed
     * page carries the same {@code /tab/feed/} URL a captured one does — so
     * without this the gate would discard the native transport's own replies and
     * the queue would never fill. The body arrives on the main thread inside one
     * {@code handler.post}, so a plain set/clear around the call is enough.
     */
    private boolean handlingNativeBody = false;

    private boolean awaitingLiteJsonFeed = false;

    private Runnable liteJsonFallback;

    private boolean historyFetchInFlight = false;

    private boolean loggedIn = false;

    private boolean feedApiSeen = false;

    private boolean historySyncRequested = false;

    private boolean pendingHistorySync = false;

    private boolean playbackStartedNotified = false;

    private long historyCursor = 0;

    private int historyPagesFetched = 0;

    private int historyFetchFailures = 0;

    private String lastHistoryBatchKey = "";

    // Startup-time cost control: these pages are fetched through the same
    // WebView that is still bringing the feed up, right as the first video
    // starts buffering, so the cap trades "older history is filtered" for
    // "the first video is not competing with 10 page fetches".
    private static final int MAX_HISTORY_PAGES = 5;

    /** Gap between history pages so they interleave instead of bursting. */
    private static final long HISTORY_PAGE_GAP_MS = 600;

    private static final int MAX_HISTORY_FETCH_FAILURES = 8;

    /**
     * How long to wait for a lazily-built signer WebView to report it can sign:
     * 20 polls of {@link #SIGNER_READY_POLL_MS} ≈ 10s, past the point a TV SPA
     * has normally loaded its security bundle. See {@link #pollSignerReady}.
     */
    private static final int SIGNER_READY_MAX_ATTEMPTS = 20;

    private static final long SIGNER_READY_POLL_MS = 500;



    public FeedPumpController(Activity host) {

        this.host = host;

        this.television = DeviceUtils.isTelevision(host);

        this.kickstartDelays = television ? KICKSTART_DELAYS_TV_MS : KICKSTART_DELAYS_PHONE_MS;

    }



    public void setListener(Listener listener) {

        this.listener = listener;

    }



    public void setLoggedIn(boolean loggedIn) {

        this.loggedIn = loggedIn;

        if (loggedIn) {

            WatchedAwemeStore.getInstance().bindSession();

            // Sync history as soon as the pump has a chance to sign — do not
            // wait for first-frame playback (feed often fills the queue first).
            pendingHistorySync = true;

            tryStartWatchHistorySync(1_200);

        }

        injectLoggedInFlag();

    }



    public void syncWatchHistory() {

        historySyncRequested = true;

        historyCursor = 0;

        historyPagesFetched = 0;

        historyFetchFailures = 0;

        lastHistoryBatchKey = "";

        pendingHistorySync = false;

    }



    public void scheduleWatchHistorySync() {

        pendingHistorySync = true;

        tryStartWatchHistorySync(800);

    }



    private void tryStartWatchHistorySync(long delayMs) {

        if (!loggedIn || historySyncRequested) return;

        handler.postDelayed(() -> {

            // The native transport needs no page for this endpoint, so the
            // `webView == null` guard only applies to the script path.
            if (!loggedIn || historySyncRequested) return;

            if (webView == null && !nativeTransport) return;

            syncWatchHistory();

            fetchNextHistoryPage();

        }, Math.max(0, delayMs));

    }



    /**
     * Reports a play back to douyin so its own counters see it.
     * <p>
     * <b>Deliberately not attempted in {@link #nativeTransport} mode.</b> This
     * endpoint ({@code /aweme/v1/web/aweme/stats/}) is behind the signature gate
     * — measured 403 unsigned even with a real session — and unlike the feed or
     * history it has no unsigned fallback. Reproducing the signature is the one
     * thing a page context exists to do, so a native-mode report would either
     * need the signer WebView built at playback time (a whole SPA boot per
     * video, far worse than the report is worth) or would fail silently. It is
     * recorded here as a deliberate omission rather than a silent no-op: local
     * playback and the local watched-store are unaffected, only douyin's own
     * view counter misses these plays.
     * <p>
     * If a signer WebView happens to be alive (the user is browsing a creator or
     * a list), the report still goes through it.
     */
    public void reportPlay(String awemeId, long playMs) {

        if (webView == null || awemeId == null || awemeId.isEmpty()) return;

        webView.evaluateJavascript(FeedHookScripts.buildReportPlayScript(awemeId, playMs), null);

    }



    public void start(ViewGroup container) {

        if (webView != null) return;

        this.container = container;

        repository.setPageRequester(this);

        creatorRepository.setPageRequester(this::requestCreatorNextPage);

        scopedRepository.setPageRequester(this::requestListNextPage);

        if (nativeTransport) {

            startNativeTransport();

            return;

        }

        notifyStatus(television ? "正在加载抖音页面（TV 模式）…" : "正在加载抖音页面…");

        createWebView();

        if (periodicProbe) {

            handler.post(periodicProbeRunnable);

        }

    }



    /**
     * The native transport's counterpart to {@link #createWebView()}: no view,
     * no boot ladder, just the identity and the first page.
     * <p>
     * It runs on its own thread because {@code ensureIdentity()} and the page
     * request both block on the network and this is called from {@code onCreate}.
     * The requesters were already installed by {@link #start}, so a repository
     * that runs low while this is in flight joins the outstanding request rather
     * than racing it — see {@link #nativePageInFlight}.
     */
    private void startNativeTransport() {

        notifyStatus("正在加载视频…");

        StartupTrace.mark("native transport: starting (no WebView)");

        new Thread(() -> {

            // A fresh install has no ttwid, and without one every request below
            // comes back a 0-byte blocked. Two plain requests; no WebView.
            if (!FeedApi.ensureIdentity()) {

                Log.w(TAG, "native transport: no ttwid");

                StartupTrace.mark("native transport: identity FAILED");

                handler.post(() -> notifyError("无法获取抖音身份，请检查网络"));

                return;

            }

            StartupTrace.mark("native transport: identity ok");

            handler.post(this::requestNativeFeedPage);

        }, "native-transport-boot").start();

    }



    /**
     * Asks for the next for-you page natively.
     * <p>
     * The {@code refresh_index} comes from {@link #paginationState}, which is
     * fed by {@link #handleFeedData} from the URL of the page just delivered —
     * the same bookkeeping the page's own captures used to drive, so the two
     * transports page identically and a reply from either advances the cursor
     * for both. The first request is the exception: nothing has been captured
     * yet, so it uses {@link FeedApi#FIRST_FEED_REFRESH_INDEX} directly.
     */
    private void requestNativeFeedPage() {

        if (!nativeTransport || nativeGivenUp || nativePageInFlight) return;

        if (repository.bufferSize() >= PUMP_LOW_WATER_MARK) {

            repository.releasePageRequest();

            return;

        }

        long refreshIndex = nativePagesRequested == 0

                ? FeedApi.FIRST_FEED_REFRESH_INDEX

                : paginationState.getRefreshIndex();

        nativePagesRequested++;

        nativePageInFlight = true;

        Log.d(TAG, "native feed page refresh_index=" + refreshIndex);

        String url = FeedApi.feedPageUrl(refreshIndex, NATIVE_PAGE_SIZE);

        fetchNative(url, false);

    }



    /**
     * One native request, routed into the pump's existing capture path.
     * <p>
     * The body is logged and parsed on the main thread because
     * {@link #handleFeedData} touches {@code WebView}-adjacent state and the
     * repositories, all of which are main-thread objects; only the transfer
     * itself is off it.
     */
    private void fetchNative(String url, boolean post) {

        if (!FeedApi.requestBody(url, post, new FeedApi.BodyCallback() {

            @Override

            public void onBody(String bodyUrl, String body) {

                handler.post(() -> {

                    nativePageInFlight = false;

                    nativeFailures = 0;

                    // Mark this body as ours so the native drop-gate in
                    // handleFeedData does not mistake it for a page capture —
                    // they share the /tab/feed/ URL.
                    handlingNativeBody = true;

                    try {

                        handleFeedData(bodyUrl, body);

                    } finally {

                        handlingNativeBody = false;

                    }

                });

            }

            @Override

            public void onFailed(String reason, boolean blocked) {

                handler.post(() -> {

                    nativePageInFlight = false;

                    Log.w(TAG, "native fetch failed blocked=" + blocked

                            + " reason=" + reason + " url=" + url);

                    // A `busy` client never made the request, so it is not a
                    // fact about the endpoint: no status message, no strike
                    // against the run, just back to the repository to retry.
                    if (FeedApi.REASON_BUSY.equals(reason)) {

                        repository.releasePageRequest();

                        return;

                    }

                    if (++nativeFailures < NATIVE_MAX_CONSECUTIVE_FAILURES) {

                        notifyError(blocked ? "抖音拒绝了请求，正在重试…" : "网络请求失败，正在重试…");

                        repository.releasePageRequest();

                        return;

                    }

                    // Out of patience. Stop asking rather than letting the
                    // repository's next refill start the same run again — a
                    // `blocked` endpoint does not unblock by being asked more.
                    nativeGivenUp = true;

                    StartupTrace.mark("native transport: gave up after "

                            + nativeFailures + " failures blocked=" + blocked

                            + " reason=" + reason);

                    notifyError(blocked ? "抖音拒绝了请求，请稍后再试" : "网络不可用，请检查网络");

                    repository.releasePageRequest();

                });

            }

        })) {

            // Busy at dispatch time, so no callback will arrive to clear it.

            nativePageInFlight = false;

            repository.releasePageRequest();

        }

    }



    public void onResume() {

        if (webView != null) webView.onResume();

    }



    public void onPause() {

        if (webView != null) webView.onPause();

    }



    public void onDestroy() {

        cancelKickstart();

        stopHookTicker();

        cancelPageInteractiveFallback();

        cancelPageFetchTimeout();

        cancelLiteJsonFallback();

        handler.removeCallbacksAndMessages(null);

        pendingSignerAction = null;

        if (webView != null) {

            container.removeView(webView);

            webView.destroy();

            webView = null;

        }

    }



    @Override

    public void requestNextPage() {

        if (creatorMode) {

            requestCreatorNextPage();

            return;

        }

        if (listMode) {

            requestListNextPage();

            return;

        }

        // The two transports diverge only here and in start(): the for-you
        // feed's cursor, dedup and snapshot all live downstream of
        // handleFeedData, which neither of them can tell apart.
        if (nativeTransport) {

            requestNativeFeedPage();

            return;

        }

        if (webView == null) return;

        if (repository.bufferSize() >= PUMP_LOW_WATER_MARK) {

            repository.releasePageRequest();

            return;

        }

        nudgePageForFeed();

    }



    /** Ask the loaded douyin.com page to fetch the next feed batch itself. */

    private void nudgePageForFeed() {

        nudgePageForFeed(false);

    }



    private void nudgePageForFeed(boolean forceInitial) {

        if (skipHookInjection) return;

        if (webView == null || pageFetchInFlight || creatorMode || listMode) return;

        if (awaitingLiteJsonFeed) {

            Log.d(TAG, "awaiting lite JSON follow-up, skipping nudge");

            return;

        }

        boolean paginate = paginationState.isReady();

        if (!paginate && apiCallsSeen == 0 && !forceInitial) {

            Log.d(TAG, "deferring initial nudge until page runtime is alive");

            return;

        }

        pageFetchInFlight = true;

        apiCallsSeenAtNudge = apiCallsSeen;

        pageFetchTimeoutExtensions = 0;

        schedulePageFetchTimeout();



        String script = paginate
                ? FeedHookScripts.TRIGGER_PAGE_FEED
                : FeedHookScripts.TRIGGER_INITIAL_FEED;

        if (paginate) {

            Log.d(TAG, "nudge page pagination refresh_index=" + paginationState.getRefreshIndex());

            notifyStatus("正在加载更多视频…");

        } else {

            Log.d(TAG, "nudge page initial feed");

        }

        webView.evaluateJavascript(script, null);

    }



    private void handleLiteFeedBinary(String url) {

        if (repository.bufferSize() > 0) return;

        feedApiSeen = true;

        paginationState.seedFromUrl(url);

        awaitingLiteJsonFeed = true;

        StartupTrace.mark("feed: lite binary, awaiting JSON follow-up");

        // Deliberately NOT cancelKickstart() any more. Killing the whole
        // ladder here also killed the status updates and every recovery
        // attempt, so a page that never sent the JSON follow-up left the
        // splash sitting silent for the entire LITE_JSON_FALLBACK_MS window.

        cancelLiteJsonFallback();

        cancelPageFetchTimeout();

        pageFetchInFlight = false;

        pageFetchRetryCount = 0;

        pageFetchTimeoutExtensions = 0;

        repository.releasePageRequest();

        liteJsonFallback = () -> {

            if (!awaitingLiteJsonFeed || repository.bufferSize() > 0) return;

            Log.w(TAG, "lite JSON follow-up slow, allowing pagination nudge");

            awaitingLiteJsonFeed = false;

            requestNextPage();

        };

        handler.postDelayed(liteJsonFallback, LITE_JSON_FALLBACK_MS);

        Log.d(TAG, "lite binary feed seeded refresh_index=" + paginationState.getRefreshIndex()

                + ", page will send JSON feed next");

    }



    private void cancelLiteJsonFallback() {

        if (liteJsonFallback != null) {

            handler.removeCallbacks(liteJsonFallback);

            liteJsonFallback = null;

        }

    }



    public void notifyPlaybackStarted() {

        if (playbackStartedNotified) return;

        playbackStartedNotified = true;

        // Fallback if early login sync never ran (signer not ready yet).
        if (loggedIn && !historySyncRequested) {

            tryStartWatchHistorySync(500);

        }

    }



    public void reloadFeed() {

        // Native mode reloads by re-requesting the feed, not by reloading a page
        // it never built. A signer-only page must not be reloaded into feed duty.
        if (nativeTransport) {

            resetPumpSession();

            notifyStatus("正在重新加载…");

            nativeGivenUp = false;

            nativeFailures = 0;

            nativePagesRequested = 0;

            requestNativeFeedPage();

            return;

        }

        if (webView == null) return;

        resetPumpSession();

        notifyStatus("正在重新加载…");

        webView.reload();

    }



    public void hardRestart() {

        cancelKickstart();

        stopHookTicker();

        cancelPageInteractiveFallback();

        resetPumpSession();

        rendererRebuilds = 0;

        if (webView != null) {

            container.removeView(webView);

            webView.destroy();

            webView = null;

        }

        notifyStatus("正在重新初始化…");

        // Native mode restarts the feed by asking for a fresh native page; it has
        // no page to rebuild. A signer WebView, if one had been built for a
        // browse, is torn down above and will be rebuilt on demand.
        if (nativeTransport) {

            signerOnly = false;

            pendingSignerAction = null;

            nativeGivenUp = false;

            nativeFailures = 0;

            nativePagesRequested = 0;

            requestNativeFeedPage();

            return;

        }

        createWebView();

    }



    /**
     * After cookie login: reload home in-place so the same anonymous feed
     * pipeline runs with session cookies attached.
     */
    public void softReloadAfterLogin() {

        cancelKickstart();

        stopHookTicker();

        cancelPageInteractiveFallback();

        resetPumpSession();

        feedApiSeen = false;

        notifyStatus("登录成功，正在刷新推荐…");

        // The native transport carries the feed in this mode; a login just means
        // the next native page is requested with the session cookie attached.
        // Building or reloading a page here would be the old pump's way of doing
        // the same thing, and would re-enter the SPA the native mode avoids.
        if (nativeTransport) {

            nativeGivenUp = false;

            nativeFailures = 0;

            nativePagesRequested = 0;

            requestNativeFeedPage();

            return;

        }

        if (webView != null) {

            injectLoggedInFlag();

            webView.loadUrl(DouyinConstants.pumpStartUrl(loggedIn));

        } else {

            createWebView();

        }

    }



    private void resetPumpSession() {

        apiCallsSeen = 0;

        pageInteractive = false;

        documentLoadedAtMs = 0;

        paginationState.reset();

        cancelPageFetchTimeout();

        cancelLiteJsonFallback();

        pageFetchInFlight = false;

        pageFetchRetryCount = 0;

        apiCallsSeenAtNudge = 0;

        pageFetchTimeoutExtensions = 0;

        awaitingLiteJsonFeed = false;

        feedApiSeen = false;

        historyFetchInFlight = false;

        historySyncRequested = false;

        historyCursor = 0;

        historyPagesFetched = 0;

        historyFetchFailures = 0;

        lastHistoryBatchKey = "";

        pendingHistorySync = false;

        playbackStartedNotified = false;

    }



    private void fetchNextHistoryPage() {

        if (!historySyncRequested) return;

        // Native mode has no WebView to sign a page fetch, but this endpoint
        // does not need one: it answers an unsigned request in a real session
        // (measured 200 items=20, see docs/webview-removal-plan.md). It is the
        // one piece of the watched-store sync that survives without a page, so
        // it must not be gated on `webView != null` like the script path below.
        if (nativeTransport) {

            if (historyPagesFetched >= MAX_HISTORY_PAGES) {

                historySyncRequested = false;

                return;

            }

            Log.d(TAG, "fetching watch history page natively cursor=" + historyCursor);

            historyFetchInFlight = true;

            String url = FeedApi.historyUrl(historyCursor);

            if (!FeedApi.requestBody(url, false, new FeedApi.BodyCallback() {

                @Override

                public void onBody(String bodyUrl, String body) {

                    handler.post(() -> {

                        historyFetchInFlight = false;

                        handleHistoryData(bodyUrl, body);

                    });

                }

                @Override

                public void onFailed(String reason, boolean blocked) {

                    handler.post(() -> onNativeHistoryFailed(reason, blocked));

                }

            })) {

                // Busy at dispatch: the shared client is in flight for the feed.
                // Back off and retry rather than counting it as the endpoint
                // failing — same rule the native feed transport follows.
                historyFetchInFlight = false;

                handler.postDelayed(this::fetchNextHistoryPage, HISTORY_PAGE_GAP_MS);

            }

            return;

        }

        if (webView == null) return;

        if (historyPagesFetched >= MAX_HISTORY_PAGES) {

            historySyncRequested = false;

            return;

        }

        Log.d(TAG, "fetching watch history page cursor=" + historyCursor);

        historyFetchInFlight = true;

        webView.evaluateJavascript(FeedHookScripts.buildFetchHistoryScript(historyCursor), null);

    }

    /**
     * A native history page failed. Mirrors the WebView bridge's
     * {@code onHistoryFetchFailed}: a {@code blocked} answer is the endpoint
     * refusing, which asking again will not change, so it consumes the retry
     * budget; a network failure is this TV's Wi-Fi reassociating and is worth
     * another try.
     */
    private void onNativeHistoryFailed(String reason, boolean blocked) {

        historyFetchInFlight = false;

        if (!loggedIn || !historySyncRequested) return;

        historyFetchFailures++;

        Log.w(TAG, "native history fetch failed blocked=" + blocked + " reason=" + reason

                + " (" + historyFetchFailures + "/" + MAX_HISTORY_FETCH_FAILURES + ")");

        if (historyFetchFailures >= MAX_HISTORY_FETCH_FAILURES) {

            historySyncRequested = false;

            Log.w(TAG, "native history sync gave up after repeated failures");

            return;

        }

        handler.postDelayed(this::fetchNextHistoryPage, 1_500);

    }



    /**
     * Builds the page context the account-scoped features need to sign, on
     * demand, without disturbing the native feed.
     * <p>
     * In native mode {@link #start} never builds a WebView, so the first call to
     * {@link #loadCreatorProfile} or {@link #loadUserList} finds
     * {@code webView == null} and would otherwise return silently — which is
     * exactly the regression this restores. The view is built here instead and
     * the boot ladder is put in {@link #signerOnly} mode: it installs the signer
     * helpers and polls for readiness, and does nothing else, so the SPA it
     * loads cannot start feeding the queue the native transport owns.
     * <p>
     * {@code onReady} runs once signing is actually possible (or after a timeout,
     * so a captcha interstitial fails loudly instead of hanging).
     */
    private void ensureSignerWebView(Runnable onReady) {

        if (webView != null) {

            // A pump WebView already exists (WebView transport, or a signer view
            // from an earlier browse) and is already signing-capable.
            onReady.run();

            return;

        }

        signerOnly = true;

        pendingSignerAction = onReady;

        notifyStatus("正在准备账号功能…");

        StartupTrace.mark("signer WebView: building on demand");

        createWebView();

    }

    /**
     * Injects the signer helpers into the current document and polls until the
     * page reports it can sign.
     * <p>
     * {@link #injectHooks} still runs: the account-scoped fetch scripts sign
     * with {@code byted_acrawler}, but they also overlay {@code webid}/{@code uifid}
     * from {@code window.__tvdyEnvUrl}, which only the installed hooks populate
     * by watching the page's own requests. Skipping the hooks would leave those
     * params off a signed request — the signature is the real gate, but there is
     * no reason to also drop the identity params the working WebView path sends.
     * What is suppressed in this mode is the <em>boot ladder</em> (kickstart,
     * hook ticker, 精选 reload), not the hooks themselves.
     */
    private void injectSignerHelpers() {

        if (webView == null) return;

        injectHooks();

        if (signerPollInFlight) return;

        signerPollInFlight = true;

        pollSignerReady(0);

    }

    /**
     * Waits for {@code tvdyCanSign()} to become true, then runs the action the
     * browse parked in {@link #pendingSignerAction}.
     * <p>
     * The signer arrives with the SPA's security bundle, seconds after the
     * document finishes, and a captcha interstitial can keep it away entirely —
     * so this polls on a budget rather than assuming readiness at
     * {@code onPageFinished}. On timeout it gives up with a status message
     * instead of leaving the overlay spinning forever.
     */
    private void pollSignerReady(int attempt) {

        if (webView == null || !signerOnly || pendingSignerAction == null) {

            signerPollInFlight = false;

            return;

        }

        if (attempt >= SIGNER_READY_MAX_ATTEMPTS) {

            Log.w(TAG, "signer WebView: gave up waiting for signer");

            notifyError("账号功能暂不可用，请稍后重试");

            Runnable parked = pendingSignerAction;

            pendingSignerAction = null;

            signerPollInFlight = false;

            // Still run it: the fetch script has its own sign check and will
            // report its failure through the normal path.
            parked.run();

            return;

        }

        webView.evaluateJavascript(FeedHookScripts.SIGN_HELPERS + FeedHookScripts.URL_HELPERS

                + "(function(){try{return (typeof tvdyCanSign==='function'"

                + "&&tvdyCanSign())?'1':'0';}catch(e){return '0';}})();",

                value -> {

                    if (webView == null || !signerOnly || pendingSignerAction == null) {

                        signerPollInFlight = false;

                        return;

                    }

                    if (value != null && value.contains("1")) {

                        StartupTrace.mark("signer WebView: ready at attempt " + attempt);

                        Runnable ready = pendingSignerAction;

                        pendingSignerAction = null;

                        signerPollInFlight = false;

                        ready.run();

                    } else {

                        handler.postDelayed(() -> pollSignerReady(attempt + 1),

                                SIGNER_READY_POLL_MS);

                    }

                });

    }

    @SuppressWarnings("SetJavaScriptEnabled")

    private void createWebView() {

        hooksInjectedForDocument = false;

        long webViewConstructStartMs = SystemClock.uptimeMillis();

        webView = new WebView(host);

        StartupTrace.markDelta("pump new WebView()",
                SystemClock.uptimeMillis() - webViewConstructStartMs);

        webView.setAlpha(0f);

        webView.setFocusable(false);

        webView.setFocusableInTouchMode(false);

        webView.setClickable(false);

        webView.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);

        if (television) {

            webView.setLayerType(View.LAYER_TYPE_NONE, null);

        } else {

            webView.setLayerType(View.LAYER_TYPE_HARDWARE, null);

        }

        container.addView(webView, 0, new ViewGroup.LayoutParams(

                DouyinConstants.PUMP_VIEWPORT_WIDTH,

                DouyinConstants.PUMP_VIEWPORT_HEIGHT));



        WebSettings settings = webView.getSettings();

        settings.setJavaScriptEnabled(true);

        settings.setDomStorageEnabled(true);

        // Tried flipping this to true to keep the pump's <video> elements from
        // allocating decoders: measured, it changed nothing. The page feeds
        // video to the element through MediaSource, which Chromium prepares a
        // decoder for on load() regardless of the autoplay gesture rule. Left
        // as the original false rather than kept as an unproven change.
        settings.setMediaPlaybackRequiresUserGesture(false);

        settings.setUserAgentString(DouyinConstants.DESKTOP_USER_AGENT);

        settings.setCacheMode(WebSettings.LOAD_DEFAULT);

        settings.setUseWideViewPort(true);

        settings.setLoadWithOverviewMode(true);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {

            settings.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);

        }



        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {

            webView.setRendererPriorityPolicy(

                    WebView.RENDERER_PRIORITY_IMPORTANT, /* waivedWhenNotVisible= */ false);

        }



        CookieManager cookieManager = CookieManager.getInstance();

        cookieManager.setAcceptCookie(true);

        cookieManager.setAcceptThirdPartyCookies(webView, true);

        cookieManager.flush();



        webView.addJavascriptInterface(new JsBridge(), "AndroidBridge");

        installDocumentStartHooks();

        setupServiceWorkerInterception();



        webView.setWebChromeClient(new WebChromeClient() {

            @Override

            public boolean onConsoleMessage(ConsoleMessage consoleMessage) {

                if (consoleMessage != null) {

                    Log.d(TAG, "console: " + consoleMessage.message());

                }

                return true;

            }



            @Override

            public void onProgressChanged(WebView view, int newProgress) {

                // markPageInteractive arms the feed kickstart ladder; a
                // signer-only page is not feeding anyone, so it must not.
                if (newProgress >= 50 && !signerOnly) {

                    markPageInteractive("页面加载 " + newProgress + "%，等待视频…");

                }

            }

        });



        webView.setWebViewClient(new WebViewClient() {

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                if (request == null || !request.isForMainFrame()) {
                    return false;
                }
                android.net.Uri uri = request.getUrl();
                if (uri == null) return false;
                String path = uri.getPath() != null ? uri.getPath() : "";
                // Soft SPA pushes may still slip through; hooks pin those.
                if (loggedIn && !creatorMode && path.contains("/user/self")) {
                    Log.d(TAG, "blocked pump navigation to user/self");
                    return true;
                }
                return false;
            }

            @Override

            public void onPageStarted(WebView view, String url, Bitmap favicon) {

                super.onPageStarted(view, url, favicon);

                StartupTrace.mark("pump onPageStarted");

                pageInteractive = false;

                documentLoadedAtMs = 0;

                // New document: its window (and therefore its hook flags) reset.
                hooksInjectedForDocument = false;

                if (signerOnly) {
                    // The page is here to sign, not to feed: install the signer
                    // helpers and stop. No hook ticker, no kickstart ladder, no
                    // 精选 reload — those exist to make the SPA fetch the feed,
                    // which the native transport is already doing.
                    // A new document invalidates any poll chain from the last one.
                    signerPollInFlight = false;
                    injectSignerHelpers();
                    return;
                }

                injectHooks();

                startHookTicker();

                schedulePageInteractiveFallback();

            }



            @Override

            public void onPageFinished(WebView view, String url) {

                super.onPageFinished(view, url);

                StartupTrace.mark("pump onPageFinished");

                documentLoadedAtMs = SystemClock.uptimeMillis();

                if (signerOnly) {
                    // Document is up, but the signer is not necessarily ready —
                    // it lands with the SPA's security bundle, seconds later.
                    // injectSignerHelpers() starts the poll that waits for it.
                    injectSignerHelpers();
                    return;
                }

                injectHooks();

                probePageState();

                markPageInteractive("页面已加载，等待视频…");

                if (loggedIn && pendingHistorySync && !historySyncRequested) {

                    tryStartWatchHistorySync(400);

                }

                if (loggedIn && repository.bufferSize() == 0 && !feedApiSeen) {

                    scrapeEmbeddedFeed();

                }

            }



            @Override

            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {

                // Splits the loadUrl -> onPageStarted gap into "Chromium took
                // this long to issue the request" vs "the server took this
                // long to answer", which need completely different fixes.
                if (request != null && request.isForMainFrame()) {
                    StartupTrace.mark("main document request issued");
                }

                // Images/fonts are fetched only to be painted into a view that
                // is never visible; drop them before they eat bandwidth the
                // feed request and the first video segment need.
                WebResourceResponse noise = PumpResourceFilter.blockIfNoise(request);
                if (noise != null) {
                    blockedResourceCount++;
                    // Log the URL, not just a count - when this went wrong it
                    // silently ate the main document and the count alone gave
                    // no way to see that.
                    if (blockedResourceCount <= 10 || blockedResourceCount % 100 == 0) {
                        Log.d(TAG, "blocked invisible subresource #" + blockedResourceCount
                                + " " + request.getUrl());
                    }
                    return noise;
                }

                WebResourceResponse mirrored = FeedResponseInterceptor.mirror(
                        request,
                        (url, status, body) -> handler.post(() -> {
                            apiCallsSeen++;
                            Log.d(TAG, "mirrored feed api: " + url + " status=" + status
                                    + " bytes=" + (body != null ? body.length() : 0));
                            if (status == 200 && body != null && !body.isEmpty()) {
                                handleFeedData(url, body);
                            }
                        }));
                if (mirrored != null) {
                    return mirrored;
                }

                return super.shouldInterceptRequest(view, request);

            }



            @SuppressWarnings("deprecation")

            @Override

            public void onReceivedError(WebView view, int errorCode, String description, String failingUrl) {

                super.onReceivedError(view, errorCode, description, failingUrl);

                if (failingUrl == null || !failingUrl.contains("douyin.com")) return;

                Log.w(TAG, "main frame load error: " + description);

                notifyError("页面加载失败：" + description);

            }



            @Override

            public void onReceivedError(WebView view, WebResourceRequest request, android.webkit.WebResourceError error) {

                super.onReceivedError(view, request, error);

                if (request == null || !request.isForMainFrame()) return;

                String desc = error != null ? error.getDescription().toString() : "unknown";

                Log.w(TAG, "main frame load error: " + desc);

                notifyError("页面加载失败：" + desc);

            }



            @Override

            public void onReceivedHttpError(WebView view, WebResourceRequest request, WebResourceResponse errorResponse) {

                super.onReceivedHttpError(view, request, errorResponse);

                if (request == null || !request.isForMainFrame()) return;

                int code = errorResponse != null ? errorResponse.getStatusCode() : -1;

                Log.w(TAG, "main frame HTTP error: " + code);

                if (code >= 400) {

                    notifyError("页面请求失败 (HTTP " + code + ")");

                }

            }



            @Override

            public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {

                Log.w(TAG, "renderer process gone (crashed=" + detail.didCrash() + "), rebuilding pump");

                container.removeView(view);

                view.destroy();

                webView = null;

                rendererRebuilds++;

                if (rendererRebuilds > MAX_RENDERER_REBUILDS) {

                    notifyError("WebView 多次崩溃，请更新系统 WebView");

                    return true;

                }

                notifyStatus("WebView 重启中…");

                handler.post(() -> createWebView());

                return true;

            }

        });



        StartupTrace.mark("pump loadUrl " + DouyinConstants.pumpStartUrl(loggedIn));

        webView.loadUrl(DouyinConstants.pumpStartUrl(loggedIn));

        // The 精选 fallback reloads the page when it issues no API call — a
        // remedy for the SPA failing to feed itself. A signer-only page is not
        // supposed to feed anyone, so arming it would reload the page out from
        // under the signer we are waiting for.
        if (!signerOnly) {

            scheduleJingxuanFallback();

        }

    }



    private void schedulePageInteractiveFallback() {

        cancelPageInteractiveFallback();

        pageInteractiveFallback = () -> {

            if (!pageInteractive && webView != null && repository.bufferSize() == 0) {

                Log.w(TAG, "forcing interactive kickstart (onPageFinished slow or missing)");

                markPageInteractive("页面加载较慢，继续等待视频…");

            }

        };

        handler.postDelayed(pageInteractiveFallback, PAGE_INTERACTIVE_FALLBACK_MS);

    }



    private void cancelPageInteractiveFallback() {

        if (pageInteractiveFallback != null) {

            handler.removeCallbacks(pageInteractiveFallback);

            pageInteractiveFallback = null;

        }

    }



    private void schedulePageFetchTimeout() {

        cancelPageFetchTimeout();

        pageFetchTimeout = () -> handlePageFetchTimeout();

        long timeoutMs = (apiCallsSeen > apiCallsSeenAtNudge)

                ? PAGE_FETCH_TIMEOUT_ACTIVE_MS : PAGE_FETCH_TIMEOUT_MS;

        handler.postDelayed(pageFetchTimeout, timeoutMs);

    }



    private void cancelPageFetchTimeout() {

        if (pageFetchTimeout != null) {

            handler.removeCallbacks(pageFetchTimeout);

            pageFetchTimeout = null;

        }

    }



    private void handlePageFetchTimeout() {

        if (creatorMode) {

            handleCreatorPageFetchTimeout();

            return;

        }

        if (listMode) {

            handleListPageFetchTimeout();

            return;

        }

        if (repository.bufferSize() >= PUMP_LOW_WATER_MARK) {

            pageFetchInFlight = false;

            pageFetchRetryCount = 0;

            pageFetchTimeoutExtensions = 0;

            repository.releasePageRequest();

            return;

        }

        if (apiCallsSeen > apiCallsSeenAtNudge

                && pageFetchTimeoutExtensions < MAX_PAGE_FETCH_TIMEOUT_EXTENSIONS) {

            pageFetchTimeoutExtensions++;

            Log.d(TAG, "page active after nudge (apiCallsSeen=" + apiCallsSeen

                    + "), extending fetch timeout " + pageFetchTimeoutExtensions

                    + "/" + MAX_PAGE_FETCH_TIMEOUT_EXTENSIONS);

            schedulePageFetchTimeout();

            return;

        }

        pageFetchInFlight = false;

        if (pageFetchRetryCount < MAX_PAGE_FETCH_RETRIES) {

            pageFetchRetryCount++;

            Log.w(TAG, "page feed nudge timeout, retry " + pageFetchRetryCount

                    + "/" + MAX_PAGE_FETCH_RETRIES);

            repository.releasePageRequest();

            handler.postDelayed(this::requestNextPage, PAGE_FETCH_RETRY_DELAY_MS);

            return;

        }

        pageFetchRetryCount = 0;

        pageFetchTimeoutExtensions = 0;

        repository.releasePageRequest();

        Log.w(TAG, "page feed nudge timed out, will retry when buffer drains");

    }



    private void handleCreatorPageFetchTimeout() {

        pageFetchInFlight = false;

        creatorRepository.releasePageRequest();

        if (creatorRepository.size() >= 8) {

            pageFetchRetryCount = 0;

            return;

        }

        if (pageFetchRetryCount < MAX_PAGE_FETCH_RETRIES) {

            pageFetchRetryCount++;

            Log.w(TAG, "creator post fetch timeout, retry " + pageFetchRetryCount

                    + "/" + MAX_PAGE_FETCH_RETRIES);

            handler.postDelayed(this::requestCreatorNextPage, PAGE_FETCH_RETRY_DELAY_MS);

            return;

        }

        pageFetchRetryCount = 0;

        if (!creatorNavigatedToProfile && activeCreatorSecUid != null) {

            Log.w(TAG, "creator post fetch timed out, falling back to profile page");

            fallbackLoadCreatorProfilePage(activeCreatorSecUid);

        } else {

            Log.w(TAG, "creator post fetch timed out");

        }

    }

    private void handleListPageFetchTimeout() {

        pageFetchInFlight = false;

        scopedRepository.releasePageRequest();

        // Enough already buffered to keep browsing — do not hammer the pump.
        if (scopedRepository.size() >= 8) {

            pageFetchRetryCount = 0;

            return;

        }

        if (pageFetchRetryCount < MAX_PAGE_FETCH_RETRIES) {

            pageFetchRetryCount++;

            Log.w(TAG, "list fetch timeout, retry " + pageFetchRetryCount
                    + "/" + MAX_PAGE_FETCH_RETRIES);

            handler.postDelayed(this::requestListNextPage, PAGE_FETCH_RETRY_DELAY_MS);

            return;

        }

        pageFetchRetryCount = 0;

        Log.w(TAG, "list fetch timed out");

    }



    private void markPageInteractive(String status) {

        if (pageInteractive) return;

        pageInteractive = true;

        cancelPageInteractiveFallback();

        notifyStatus(status);

        scheduleFeedKickstart();

    }



    private void startHookTicker() {

        stopHookTicker();

        hookTicker = new Runnable() {

            @Override

            public void run() {

                if (repository.bufferSize() > 0 || webView == null) return;

                injectHooks();

                handler.postDelayed(this, 2_000);

            }

        };

        handler.postDelayed(hookTicker, 2_000);

    }



    private void stopHookTicker() {

        if (hookTicker != null) {

            handler.removeCallbacks(hookTicker);

            hookTicker = null;

        }

    }



    private static boolean isFeedApiUrl(String url) {

        if (url == null || !url.contains("douyin.com")) return false;

        if (url.contains("/history/")) return false;

        return url.contains("/tab/feed")

                || url.contains("/module/feed")

                || (url.contains("/aweme/") && url.contains("/feed"));

    }



    /**
     * Only real recommend/feed APIs fill the for-you queue. Favorites / posts /
     * collections are intentionally excluded — they are already-seen content and
     * used to pollute cold-start playback when the WebView visits profile pages.
     */
    private static boolean acceptsAwemeListCapture(String url) {

        return isFeedApiUrl(url);

    }



    private static boolean isHistoryApiUrl(String url) {

        return url != null && url.contains("douyin.com") && url.contains("history/read");

    }



    private void installDocumentStartHooks() {

        if (skipHookInjection) return;

        try {

            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {

                WebViewCompat.addDocumentStartJavaScript(

                        webView,

                        FeedHookScripts.INSTALL_HOOKS,

                        Collections.singleton("*"));

                Log.d(TAG, "document-start hooks installed");

            }

        } catch (Exception e) {

            Log.w(TAG, "document-start hooks unavailable", e);

        }

    }



    private void scheduleFeedKickstart() {

        cancelKickstart();

        final int generation = kickstartGeneration;

        for (int i = 0; i < kickstartDelays.length; i++) {

            final int attempt = i + 1;

            Runnable runnable = () -> runFeedKickstart(generation, attempt);

            kickstartRunnables.add(runnable);

            handler.postDelayed(runnable, kickstartDelays[i]);

        }

    }



    private void cancelKickstart() {

        kickstartGeneration++;

        for (Runnable runnable : kickstartRunnables) {

            handler.removeCallbacks(runnable);

        }

        kickstartRunnables.clear();

    }



    /**
     * Guards the 精选 fast path: if the page never gets as far as issuing any
     * API call, reload home, which redirects itself back to 精选 once its SPA
     * is up. Skipped when a feed is already arriving, and fires at most once.
     * <p>
     * The check re-arms while the first document is still in flight instead of
     * firing on a bare wall clock. A fixed 5s window is meaningless on a TV box,
     * where the SPA is not interactive until 10-18s: it aborted the very load
     * that was about to succeed, and the reload never recovered inside the
     * startup timeout. Waiting for {@link #pageInteractive} means the reload
     * only happens once the page has settled and still said nothing.
     */
    private void scheduleJingxuanFallback() {

        cancelJingxuanFallback();

        if (jingxuanFallbackUsed) return;

        final long delayMs = jingxuanFallbackMsOverride != 0
                ? jingxuanFallbackMsOverride
                : JINGXUAN_FALLBACK_MS;
        if (delayMs < 0) {
            Log.d(TAG, "jingxuan fallback disabled by diagnostic override");
            return;
        }

        final long armedAtMs = SystemClock.uptimeMillis();
        final long deadlineMs = armedAtMs + JINGXUAN_FALLBACK_HARD_CAP_MS;

        jingxuanFallback = new Runnable() {
            @Override
            public void run() {

                if (webView == null || creatorMode) return;

                if (apiCallsSeen > 0 || repository.bufferSize() > 0) return;

                // Nothing can be concluded while the document is still loading,
                // and a page that just finished deserves the grace period before
                // being written off.
                if (SystemClock.uptimeMillis() < deadlineMs) {

                    boolean stillLoading = documentLoadedAtMs == 0;

                    boolean withinGrace = !stillLoading
                            && SystemClock.uptimeMillis() - documentLoadedAtMs
                                    < JINGXUAN_FALLBACK_GRACE_MS;

                    if (stillLoading || withinGrace) {

                        Log.d(TAG, "精选 still loading, deferring fallback check");

                        handler.postDelayed(this, JINGXUAN_FALLBACK_RECHECK_MS);

                        return;

                    }

                }

                jingxuanFallbackUsed = true;

                Log.w(TAG, "精选 issued no API call after "
                        + (SystemClock.uptimeMillis() - armedAtMs)
                        + "ms, reloading home as fallback");

                StartupTrace.mark("pump fallback -> home");

                notifyStatus("正在重新加载…");

                webView.loadUrl(DouyinConstants.FEED_URL);

            }
        };

        handler.postDelayed(jingxuanFallback, delayMs);

    }



    private void cancelJingxuanFallback() {

        if (jingxuanFallback != null) {

            handler.removeCallbacks(jingxuanFallback);

            jingxuanFallback = null;

        }

    }



    private void runFeedKickstart(int generation, int attempt) {

        if (generation != kickstartGeneration || webView == null) return;

        if (creatorMode) return;

        if (repository.bufferSize() > 0) return;



        Log.d(TAG, "feed kickstart attempt " + attempt + " apiCallsSeen=" + apiCallsSeen
                + " feedApiSeen=" + feedApiSeen + " loggedIn=" + loggedIn);

        injectHooks();

        if (apiCallsSeen == 0 && !pageFetchInFlight && !awaitingLiteJsonFeed) {

            repository.releasePageRequest();

            nudgePageForFeed(true);

        } else if (apiCallsSeen > 0 && !paginationState.isReady() && !awaitingLiteJsonFeed) {

            repository.releasePageRequest();

            requestNextPage();

        }

        probePageState();

        if (loggedIn && !feedApiSeen && repository.bufferSize() == 0) {

            scrapeEmbeddedFeed();

        }



        if (attempt == 2) {

            notifyStatus("仍在等待视频，尝试触发加载…");

        } else if (attempt == kickstartDelays.length) {

            if (apiCallsSeen == 0) {

                notifyStatus("未检测到 API 请求，请更新系统 WebView 或等待自动重试");

                notifyError("WebView 未捕获到抖音 API 请求");

            } else {

                notifyStatus("API 已响应但无视频，等待自动重试…");

                notifyError("长时间未获取到视频");

            }

        }

    }



    /**
     * Diagnostic only: samples page state every 2s so a verification/block page
     * that only appears long after the probes stop can still be observed.
     * Enabled with {@code -e tvdy_periodic_probe true}.
     */
    public static boolean periodicProbe = false;

    private final Runnable periodicProbeRunnable = new Runnable() {
        @Override
        public void run() {
            if (!periodicProbe || webView == null) return;
            probePageState();
            handler.postDelayed(this, 2_000);
        }
    };

    private void probePageState() {

        if (webView != null) {

            webView.evaluateJavascript(FeedHookScripts.PROBE_PAGE_STATE, null);

        }

    }



    private void scrapeEmbeddedFeed() {

        if (webView == null || feedApiSeen || repository.bufferSize() > 0) return;

        webView.evaluateJavascript(FeedHookScripts.SCRAPE_EMBEDDED_FEED, null);

    }



    private void setupServiceWorkerInterception() {

        if (skipHookInjection) return;

        try {

            if (WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_BASIC_USAGE)) {

                ServiceWorkerControllerCompat swController = ServiceWorkerControllerCompat.getInstance();

                swController.setServiceWorkerClient(new ServiceWorkerClientCompat() {

                    @Override

                    public WebResourceResponse shouldInterceptRequest(WebResourceRequest request) {

                        return null;

                    }

                });

            }

        } catch (Exception e) {

            Log.w(TAG, "failed to install service worker interception", e);

        }

    }



    private void injectLoggedInFlag() {

        if (webView != null) {

            webView.evaluateJavascript("window.__tvdyPumpLoggedIn=" + loggedIn + ";", null);

        }

    }



    private void injectHooks() {

        if (skipHookInjection) return;

        if (webView == null) return;

        // The logged-in flag must ride along every time - it is plain state the
        // page reads, not an install-once hook.
        injectLoggedInFlag();

        // INSTALL_HOOKS is ~15 KB of JS and its own guard already no-ops on a
        // repeat, so re-sending it on the 2s tick / every kickstart attempt
        // only costs a main-thread string marshal across the JNI boundary.
        // One send per document is enough.
        if (hooksInjectedForDocument) return;

        hooksInjectedForDocument = true;

        webView.evaluateJavascript(FeedHookScripts.INSTALL_HOOKS, null);

    }



    private void notifyStatus(String message) {

        if (listener != null) listener.onPumpStatus(message);

    }



    private void notifyError(String message) {

        if (listener != null) listener.onPumpError(message);

    }



    private void onFeedCaptureComplete() {

        cancelPageFetchTimeout();

        cancelLiteJsonFallback();

        pageFetchInFlight = false;

        pageFetchRetryCount = 0;

        pageFetchTimeoutExtensions = 0;

        awaitingLiteJsonFeed = false;

        repository.releasePageRequest();

        creatorRepository.releasePageRequest();

    }



    private class JsBridge {

        @JavascriptInterface

        public void onFeedData(final String url, final String json) {

            handler.post(() -> handleFeedData(url, json));

        }



        @JavascriptInterface

        public void onUrlSeen(final String url, final String note) {

            handler.post(() -> {

                apiCallsSeen++;

                if (apiCallsSeen == 1) {
                    StartupTrace.mark("pump: first douyin api call seen");
                }

                if (isFeedApiUrl(url)) {
                    feedApiSeen = true;
                }

                Log.d(TAG, "saw api call: " + url + " (" + note + ")");

                if (pageFetchInFlight) {

                    schedulePageFetchTimeout();

                } else if (apiCallsSeen == 1 && repository.bufferSize() == 0

                        && pageInteractive && webView != null) {

                    repository.releasePageRequest();

                    requestNextPage();

                }

            });

        }



        @JavascriptInterface

        public void onPageProbe(final String json) {

            handler.post(() -> handlePageProbe(json));

        }



        @JavascriptInterface

        public void onLiteFeedBinary(final String url) {

            handler.post(() -> handleLiteFeedBinary(url));

        }



        @JavascriptInterface

        public void onHistoryData(final String url, final String json) {

            handler.post(() -> handleHistoryData(url, json));

        }



        @JavascriptInterface

        public void onHistoryFetchFailed(final String reason) {

            handler.post(() -> {

                historyFetchInFlight = false;

                // The long-press 历史观看 browse reuses this same script and
                // bridge method; a failure there must not consume the capped
                // background-sync retries or restart the sync cursor.
                if (listMode && scopedRepository.getKind() == ScopedVideoRepository.Kind.HISTORY) {

                    handleListFetchFailed(reason);

                    return;

                }

                historyFetchFailures++;

                Log.w(TAG, "history fetch failed: " + reason

                        + " (" + historyFetchFailures + "/" + MAX_HISTORY_FETCH_FAILURES + ")");

                if (!loggedIn || !historySyncRequested) return;

                if (historyFetchFailures >= MAX_HISTORY_FETCH_FAILURES) {

                    historySyncRequested = false;

                    Log.w(TAG, "history sync gave up after repeated failures");

                    return;

                }

                // Signer often appears a beat after page load — retry soon.
                handler.postDelayed(() -> {

                    if (!loggedIn || !historySyncRequested || historyFetchInFlight) return;

                    fetchNextHistoryPage();

                }, 1_500);

            });

        }



        @JavascriptInterface

        public void onCreatorPostFetchFailed(final String reason) {

            handler.post(() -> {

                pageFetchInFlight = false;

                creatorRepository.releasePageRequest();

                Log.w(TAG, "creator post fetch failed: " + reason);

                if (!creatorMode || activeCreatorSecUid == null) return;

                if (!creatorNavigatedToProfile) {

                    fallbackLoadCreatorProfilePage(activeCreatorSecUid);

                }

            });

        }

        /** Likes / history / collection-items body. */
        @JavascriptInterface

        public void onUserListData(final String url, final String json) {

            handler.post(() -> handleUserListData(url, json));

        }

        /** Collections first level: the folder list. */
        @JavascriptInterface

        public void onCollectFoldersData(final String url, final String json) {

            handler.post(() -> handleCollectFoldersData(url, json));

        }

        @JavascriptInterface

        public void onListFetchFailed(final String reason) {

            handler.post(() -> handleListFetchFailed(reason));

        }

    }



    private void handleHistoryData(String url, String json) {

        historyFetchInFlight = false;

        if (json == null || json.isEmpty() || !json.trim().startsWith("{")) return;

        try {

            handleHistoryData(url, new JSONObject(json.trim()));

        } catch (Exception e) {

            Log.w(TAG, "history data parse failed", e);

        }

    }

    /**
     * Handles a likes / history / collection-items body while browsing a list.
     * History is the one overlap with the feed's own machinery: its sync sets
     * the per-account watched store, so a browsable history list must not
     * re-ingest it — the store is already correct and re-adding would only
     * churn it.
     */
    private void handleUserListData(String url, String json) {

        pageFetchInFlight = false;

        if (!listMode) return;

        JSONObject root = parseJsonObject(json);

        if (root == null) return;

        ScopedVideoRepository.Kind kind = scopedRepository.getKind();

        // Guard against a body from another list's fetch (e.g. a sticky capture
        // from an earlier navigation) landing here.
        if (kind == ScopedVideoRepository.Kind.COLLECTION
                && !isCollectsVideoListUrl(url) && !isCollectVideosApiUrl(url)) {

            Log.d(TAG, "ignoring non-collection body for collection list: " + url);

            return;

        }

        if (kind == ScopedVideoRepository.Kind.LIKE && !isLikesApiUrl(url)) {

            Log.d(TAG, "ignoring non-likes body for likes list: " + url);

            return;

        }

        JSONArray list = root.optJSONArray("aweme_list");

        if (list == null) list = root.optJSONArray("awemeList");

        boolean gotVideos = list != null && list.length() > 0;

        if (kind == ScopedVideoRepository.Kind.COLLECTION) {

            handleCollectVideosBody(url, root, list, gotVideos);

            return;

        }

        updateListCursor(root, list);

        if (gotVideos) {

            Log.d(TAG, "list body count=" + list.length() + " kind=" + kind + " from " + url);

            scopedRepository.addAwemeList(list);

            listFetchFailures = 0;

        } else if (scopedRepository.hasMore()) {

            handler.postDelayed(this::requestListNextPage, 1_000);

        }

    }

    /**
     * 收藏 is assembled from two sources into one flat grid. This handles a
     * body from either: the 视频 tab's own pages, or one 素材 folder's videos.
     * <p>
     * The 视频 tab is paged normally. When it comes back with nothing — the
     * account keeps its collections in 素材 folders instead — the folder pass
     * starts: each folder's videos are appended, then the next folder is asked
     * for ({@link #continueCollectAfterPage}). The folders are drained one at a
     * time because there is no endpoint that returns them concatenated.
     */
    private void handleCollectVideosBody(String url, JSONObject root, JSONArray list,
                                         boolean gotVideos) {

        // Inside the folder pass: a folder can itself page, so keep going while
        // it has more, then move to the next folder.
        if (materialFolderId != null) {

            updateListCursor(root, list);

            if (gotVideos) {

                Log.d(TAG, "material folder body count=" + list.length()
                        + " folder=" + materialFolderId);

                scopedRepository.addAwemeList(list);

                listFetchFailures = 0;

            }

            if (scopedRepository.hasMore() && listPagesFetched < MAX_LIST_PAGES) {

                handler.postDelayed(this::requestListNextPage, 1_000);

            } else {

                handler.postDelayed(this::continueCollectAfterPage, 600);

            }

            return;

        }

        // Still on the 视频 tab. This endpoint pages by cursor, so advance it
        // the way the other flat lists do before deciding whether to continue.
        updateListCursor(root, list);

        if (gotVideos) {

            Log.d(TAG, "collect video tab count=" + list.length());

            scopedRepository.addAwemeList(list);

            listFetchFailures = 0;

        }

        // More of the 视频 tab to come: scroll drives it via kickstartPaging();
        // only an empty page is worth pulling eagerly, to step over a gap.
        if (scopedRepository.hasMore()) {

            if (gotVideos) return;

            handler.postDelayed(this::requestListNextPage, 1_000);

            return;

        }

        // The 视频 tab is done (or was empty). 素材 folders also hold collected
        // videos, so drain them into the same grid. Guarded so the folder list
        // is only ever asked for once, even when the account has no 素材 tab.
        if (!materialFoldersRequested) {

            Log.d(TAG, "collect video tab done; appending 素材 folders");

            materialFoldersRequested = true;

            listCursor = 0;

            listPagesFetched = 0;

            scopedRepository.setHasMore(true);

            handler.postDelayed(this::requestMaterialFolderList, 600);

            return;

        }

        scopedRepository.releasePageRequest();

    }

    /**
     * Moves the 收藏 browse on after one material folder's videos landed:
     * the next folder if there is one, otherwise stop.
     */
    private void continueCollectAfterPage() {

        if (!listMode) return;

        if (advanceToNextMaterialFolder()) {

            requestListNextPage();

        } else {

            scopedRepository.setHasMore(false);

            scopedRepository.releasePageRequest();

        }

    }

    /** Handles the 素材 folder-list body ({@code /collects/list/}). */
    private void handleCollectFoldersData(String url, String json) {

        pageFetchInFlight = false;

        if (!listMode || !isCollectsListUrl(url)) return;

        JSONObject root = parseJsonObject(json);

        if (root == null) return;

        JSONArray folders = root.optJSONArray("collects_list");

        boolean hasMore = root.optInt("has_more", 0) != 0;

        scopedRepository.setFoldersHaveMore(hasMore);

        if (folders != null && folders.length() > 0) {

            Log.d(TAG, "collect folders count=" + folders.length() + " from " + url);

            scopedRepository.addCollectFolderList(folders);

            listFetchFailures = 0;

        }

        // Start draining the folders into the flat grid; each folder's videos
        // are appended and {@link #continueCollectAfterPage} walks to the next.
        if (advanceToNextMaterialFolder()) {

            requestListNextPage();

        } else {

            scopedRepository.setHasMore(false);

            scopedRepository.releasePageRequest();

        }

    }

    private void handleListFetchFailed(String reason) {

        pageFetchInFlight = false;

        scopedRepository.releasePageRequest();

        Log.w(TAG, "list fetch failed: " + reason);

        if (!listMode) return;

        listFetchFailures++;

        if (listFetchFailures >= MAX_LIST_FETCH_FAILURES) {

            listFetchFailures = 0;

            notifyStatus("列表加载失败，请稍后重试");

            return;

        }

        handler.postDelayed(this::requestListNextPage, 1_500);

    }

    /** Parses a JSON object body, logging (not throwing) on failure. */
    private JSONObject parseJsonObject(String json) {

        if (json == null || json.isEmpty() || !json.trim().startsWith("{")) return null;

        try {

            return new JSONObject(json.trim());

        } catch (Exception e) {

            Log.w(TAG, "list body parse failed", e);

            return null;

        }

    }

    /** Advances the list pagination cursor/page count from a video-list body. */
    private void updateListCursor(JSONObject root, JSONArray list) {

        listPagesFetched++;

        boolean hasMore = root.optInt("has_more", 0) != 0;

        if (root.has("max_cursor")) {

            listCursor = root.optLong("max_cursor", listCursor);

        } else if (root.has("cursor")) {

            listCursor = root.optLong("cursor", listCursor);

        }

        // A short page with has_more=0 is how every one of these lists ends.
        scopedRepository.setHasMore(hasMore && (list == null || list.length() > 0));

    }



    private void handlePageProbe(String json) {

        if (json == null || json.isEmpty()) return;

        try {

            JSONObject obj = new JSONObject(json);

            int w = obj.optInt("w", 0);

            // title/loginHint/captchaHint are what tell apart "douyin served us
            // its real SPA and it just hasn't fetched yet" from "we were handed
            // a verification or blocking page that will never fetch".
            Log.d(TAG, "page probe: " + w + "x" + obj.optInt("h", 0)

                    + " videos=" + obj.optInt("videos", 0)

                    + " hooked=" + obj.optBoolean("hooked", false)

                    + " title=\"" + obj.optString("title", "") + "\""

                    + " loginHint=" + obj.optBoolean("loginHint", false)

                    + " captchaHint=" + obj.optBoolean("captchaHint", false)

                    + " bodyLen=" + obj.optInt("bodyLen", -1)

                    + " snip=\"" + obj.optString("snip", "") + "\""

                    + " err=" + obj.optString("error", ""));

        StartupTrace.mark("probe: href=\"" + obj.optString("href", "")
                + "\" ready=" + obj.optString("ready", "")
                + " title=\"" + obj.optString("title", "")
                + "\" videos=" + obj.optInt("videos", 0)
                + " bodyLen=" + obj.optInt("bodyLen", -1)
                + " captcha=" + obj.optBoolean("captchaHint", false));

            if (w > 0 && w < 320) {

                notifyStatus("视口过小(" + w + "px)，正在尝试修复…");

                repository.releasePageRequest();

                requestNextPage();

            }

        } catch (Exception e) {

            Log.w(TAG, "page probe parse failed: " + json, e);

        }

    }



    private static JSONArray extractAwemeList(JSONObject root) throws org.json.JSONException {

        JSONArray list = root.optJSONArray("aweme_list");

        if (list != null && list.length() > 0) {

            return list;

        }

        JSONArray collections = root.optJSONArray("collection_list");

        if (collections != null && collections.length() > 0) {

            JSONArray merged = new JSONArray();

            for (int i = 0; i < collections.length(); i++) {

                JSONObject item = collections.optJSONObject(i);

                if (item == null) continue;

                JSONArray inner = item.optJSONArray("aweme_list");

                if (inner == null) continue;

                for (int j = 0; j < inner.length(); j++) {

                    merged.put(inner.get(j));

                }

            }

            if (merged.length() > 0) {

                return merged;

            }

        }

        return list;

    }



    private void handleFeedData(String url, String json) {

        if (json == null || json.isEmpty()) return;

        if (isFeedApiUrl(url)) {
            feedApiSeen = true;
        }

        String trimmed = json.trim();

        if (!trimmed.startsWith("{")) {

            if (isFeedApiUrl(url) && repository.bufferSize() == 0) {

                handleLiteFeedBinary(url);

            }

            return;

        }

        try {

            JSONObject root = new JSONObject(trimmed);



            if (isHistoryApiUrl(url)) {

                handleHistoryData(url, root);

                return;

            }

            // In native mode the for-you queue is owned by the native transport.
            // The signer WebView built on demand by loadCreatorProfile /
            // loadUserList still boots the SPA, which fires its own feed XHRs —
            // and while browsing a list it stays on the feed page, so those keep
            // coming. Letting them in would rewrite the pagination cursor the
            // native transport pages with and double-fill the queue, so in this
            // mode every page feed body is dropped. Creator posts and the
            // account lists are different paths and are unaffected.
            if (nativeTransport && !handlingNativeBody && isFeedApiUrl(url)) {

                Log.d(TAG, "ignoring page feed capture (native transport owns the queue)");

                return;

            }



            // Account-scoped browsable lists (收藏/喜欢) are captured by our own
            // signed fetches, not by mirroring the page — route them before the
            // for-you gate, which deliberately rejects exactly these URLs.
            if (listMode && isCollectsListUrl(url)) {

                handleCollectFoldersData(url, trimmed);

                return;

            }

            if (listMode && (isCollectsVideoListUrl(url) || isLikesApiUrl(url)
                    || isCollectVideosApiUrl(url))) {

                handleUserListData(url, trimmed);

                return;

            }



            JSONArray list = extractAwemeList(root);

            // Creator profile posts are not for-you feed; handle before the feed gate.
            if (creatorMode && isCreatorPostUrl(url)) {

                handleCreatorPostData(url, root, list);

                return;

            }

            if (!acceptsAwemeListCapture(url)) {

                return;

            }

            if (creatorMode) {

                return;

            }

            // History/favorite bodies used to be sticky-attributed to module/feed.
            // While history sync is running, drop all-watched "feed" captures so they
            // cannot rewrite for-you pagination cursors.
            if (historyFetchInFlight && list != null && list.length() >= 5) {

                int watchedMarks = 0;

                for (int i = 0; i < list.length(); i++) {

                    JSONObject item = list.optJSONObject(i);

                    if (item == null) continue;

                    String id = item.optString("aweme_id", "");

                    if (FeedVideo.isMarkedWatchedByServer(item)

                            || WatchedAwemeStore.getInstance().isWatched(id)) {

                        watchedMarks++;

                    }

                }

                if (watchedMarks >= list.length()) {

                    Log.d(TAG, "ignoring all-watched feed capture during history fetch");

                    return;

                }

            }

            if (list == null || list.length() == 0) {

                if (isFeedApiUrl(url)) {

                    paginationState.updateFromCapture(url, root);

                    Log.d(TAG, "empty aweme_list from " + url

                            + " status_code=" + root.optInt("status_code", -1));

                    onFeedCaptureComplete();

                    if (paginationState.hasMore() && repository.bufferSize() < PUMP_LOW_WATER_MARK) {

                        handler.postDelayed(this::requestNextPage, 1_000);

                    }

                }

                return;

            }



            paginationState.updateFromCapture(url, root);



            onFeedCaptureComplete();

            cancelKickstart();

            stopHookTicker();

            notifyStatus("已获取视频，准备播放…");

            StartupTrace.mark("feed: first aweme_list captured n=" + list.length()
                    + " apiCallsSeen=" + apiCallsSeen
                    + " blockedSubresources=" + blockedResourceCount);

            // The snapshot for the next cold start is persisted by
            // FeedRepository from the accepted videos, so the disk form is
            // written from data already parsed rather than re-parsing the raw
            // body - see FeedRepository#persistSnapshotForColdStart.
            repository.addAwemeList(list);

        } catch (Exception e) {

            Log.e(TAG, "failed to parse feed json from " + url, e);

            onFeedCaptureComplete();

        }

    }



    private void handleHistoryData(String url, JSONObject root) {

        JSONArray list = root.optJSONArray("aweme_list");

        if (list == null) list = root.optJSONArray("awemeList");

        // Browsing the history list (long-press menu) reuses this same endpoint
        // and bridge method. Route it to the scoped buffer and leave the
        // background sync's own cursor/page state untouched, so a browse does
        // not disturb the watched-store sync that runs at startup.
        if (listMode && scopedRepository.getKind() == ScopedVideoRepository.Kind.HISTORY) {

            pageFetchInFlight = false;

            updateListCursor(root, list);

            if (list != null && list.length() > 0) {

                Log.d(TAG, "history list body count=" + list.length());

                scopedRepository.addAwemeList(list);

                listFetchFailures = 0;

            } else if (scopedRepository.hasMore()) {

                handler.postDelayed(this::requestListNextPage, 1_000);

            }

            return;

        }



        String batchKey = historyBatchKey(root, list);

        if (!batchKey.isEmpty() && batchKey.equals(lastHistoryBatchKey)) {

            Log.d(TAG, "history sync: duplicate page ignored");

            return;

        }

        if (!batchKey.isEmpty()) lastHistoryBatchKey = batchKey;



        historyFetchFailures = 0;

        int added = 0;

        if (list != null && list.length() > 0) {

            added = WatchedAwemeStore.getInstance().ingestHistoryList(list);

            Log.d(TAG, "history sync: +" + added + "/" + list.length()

                    + " ids, storeSize=" + WatchedAwemeStore.getInstance().size());

            if (added > 0) {

                int purged = repository.purgeWatchedFromQueue();

                if (listener != null) listener.onWatchHistoryUpdated();

                Log.d(TAG, "history purge: queueRemoved=" + purged);

            }

        }

        historyPagesFetched++;

        if (root.has("max_cursor")) {

            long next = root.optLong("max_cursor", 0);

            boolean hasMore = root.optInt("has_more", 0) != 0;

            if (hasMore && next > 0 && next != historyCursor

                    && historyPagesFetched < MAX_HISTORY_PAGES) {

                historyCursor = next;

                // Space the pages out: on a cold start these land in the same
                // window as the first video's initial buffering, and firing
                // them back to back saturated the pump WebView's one network
                // path right when playback needed it.
                handler.postDelayed(this::fetchNextHistoryPage, HISTORY_PAGE_GAP_MS);

                return;

            }

        }

        historySyncRequested = false;

        Log.d(TAG, "history sync complete, pages=" + historyPagesFetched

                + " storeSize=" + WatchedAwemeStore.getInstance().size());

    }



    private static String historyBatchKey(JSONObject root, JSONArray list) {

        long cursor = root.optLong("max_cursor", 0);

        int len = list != null ? list.length() : 0;

        String first = "";

        if (list != null && len > 0) {

            JSONObject item = list.optJSONObject(0);

            if (item != null) {

                first = item.optString("aweme_id", "");

                if (first.isEmpty()) {

                    JSONObject nested = item.optJSONObject("aweme");

                    if (nested == null) nested = item.optJSONObject("aweme_info");

                    if (nested != null) first = nested.optString("aweme_id", "");

                }

            }

        }

        return cursor + ":" + len + ":" + first;

    }



    /**
     * Captures creator works via signed {@code /aweme/post} on the current pump
     * page. Avoids loading the full user SPA (profile/other + hydration) first.
     * Falls back to navigating {@code /user/{sec_uid}} if signing is unavailable
     * (e.g. pump wandered to {@code /user/self}).
     */
    public void loadCreatorProfile(String secUid) {

        if (secUid == null || secUid.isEmpty()) return;

        // Native mode has no page yet: build the signer context on demand rather
        // than returning silently, which is what used to happen here.
        if (webView == null) {

            ensureSignerWebView(() -> loadCreatorProfile(secUid));

            return;

        }

        creatorMode = true;

        activeCreatorSecUid = secUid;

        creatorNavigatedToProfile = false;

        creatorPaginationState.reset();

        pageFetchInFlight = false;

        pageFetchRetryCount = 0;

        notifyStatus("正在加载博主作品…");

        // Require a real sign (a_bogus/X-Bogus), not just an acrawler object.
        webView.evaluateJavascript(
                "window.__tvdyCreatorMode=true;"
                        + FeedHookScripts.SIGN_HELPERS
                        + FeedHookScripts.URL_HELPERS
                        + "(function(){try{"
                        + "var p=location.pathname||'';"
                        + "var can=typeof tvdyCanSign==='function'&&tvdyCanSign();"
                        + "var ac=typeof tvdyFindAcrawler==='function'&&!!tvdyFindAcrawler();"
                        + "var onFeed=p==='/'||p.indexOf('jingxuan')>=0||p.indexOf('recommend')>=0;"
                        + "var onSelf=p.indexOf('/user/self')>=0;"
                        + "return JSON.stringify({can:!!can,has:!!ac,onFeed:onFeed,onSelf:onSelf,p:p});"
                        + "}catch(e){return '{}';}})();",
                value -> {
                    if (!creatorMode || activeCreatorSecUid == null) return;
                    boolean canSign = false;
                    boolean hasSigner = false;
                    boolean onFeed = false;
                    boolean onSelf = false;
                    try {
                        String raw = value;
                        if (raw != null && raw.length() >= 2 && raw.startsWith("\"") && raw.endsWith("\"")) {
                            raw = new JSONObject("{\"v\":" + value + "}").getString("v");
                        }
                        JSONObject o = new JSONObject(raw != null ? raw : "{}");
                        canSign = o.optBoolean("can", false);
                        hasSigner = o.optBoolean("has", false);
                        onFeed = o.optBoolean("onFeed", false);
                        onSelf = o.optBoolean("onSelf", false);
                        Log.d(TAG, "creator probe path=" + o.optString("p", "")
                                + " canSign=" + canSign + " hasSigner=" + hasSigner
                                + " onFeed=" + onFeed + " onSelf=" + onSelf);
                    } catch (Exception e) {
                        Log.d(TAG, "creator probe parse failed: " + value);
                    }
                    if (canSign) {
                        requestCreatorNextPage();
                    } else {
                        Log.d(TAG, "creator: sign unavailable, load profile SPA");
                        fallbackLoadCreatorProfilePage(activeCreatorSecUid);
                    }
                });

    }



    /**
     * Begins browsing one of the account-scoped lists from the long-press menu.
     * Flat for 喜欢/历史; for 收藏 this loads the folder grid first, and
     * {@link #loadCollectFolder} descends into one.
     * <p>
     * Nothing here feeds the for-you queue — see {@link ScopedVideoRepository}.
     */
    public void loadUserList(ScopedVideoRepository.Kind kind, String title) {

        if (kind == null) return;

        // 历史 is the one list that does not need a page to sign — the endpoint
        // answers an unsigned request in a real session. Fetch it natively so
        // opening 历史观看 in native mode does not pay for a whole SPA boot.
        if (nativeTransport && kind == ScopedVideoRepository.Kind.HISTORY) {

            loadUserListNatively(kind, title);

            return;

        }

        // Native mode has no page yet: build the signer context on demand.
        if (webView == null) {

            ensureSignerWebView(() -> loadUserList(kind, title));

            return;

        }

        listMode = true;

        materialFolderId = null;

        materialFolderIndex = -1;

        materialFoldersRequested = false;

        listCursor = 0;

        listPagesFetched = 0;

        listFetchFailures = 0;

        pageFetchInFlight = false;

        pageFetchRetryCount = 0;

        scopedRepository.startFlatSession(kind, title);

        if (kind == ScopedVideoRepository.Kind.COLLECTION) {
            notifyStatus("正在加载收藏视频…");
        } else {
            notifyStatus(kind == ScopedVideoRepository.Kind.LIKE
                    ? "正在加载喜欢列表…" : "正在加载观看历史…");
        }

        probeSignerThen(this::requestListNextPage);
    }

    /**
     * Opens 历史观看 without a WebView. The endpoint needs no signature in a real
     * session (measured {@code 200 items=20}), so this is the one account list
     * that can be browsed in pure native mode.
     * <p>
     * It still routes through {@link #handleHistoryData}, whose
     * {@code listMode} branch fills the scoped repository — the same body path
     * the script fetch used, so the grid, cursor and has-more bookkeeping are
     * unchanged. Only the transport differs.
     */
    private void loadUserListNatively(ScopedVideoRepository.Kind kind, String title) {

        listMode = true;

        materialFolderId = null;

        materialFolderIndex = -1;

        materialFoldersRequested = false;

        listCursor = 0;

        listPagesFetched = 0;

        listFetchFailures = 0;

        pageFetchInFlight = false;

        pageFetchRetryCount = 0;

        scopedRepository.startFlatSession(kind, title);

        notifyStatus("正在加载观看历史…");

        requestListNextPage();

    }

    /**
     * Verifies the page can actually sign (a real {@code a_bogus}/{@code X-Bogus},
     * not merely an {@code acrawler} object) before a list fetch, then runs
     * {@code onReady}. Mirrors {@link #loadCreatorProfile}'s probe: a captcha
     * interstitial leaves {@code byted_acrawler} missing, and firing four
     * doomed fetch attempts at it just burns seconds.
     */
    private void probeSignerThen(Runnable onReady) {

        if (webView == null) return;

        webView.evaluateJavascript(
                FeedHookScripts.SIGN_HELPERS
                        + FeedHookScripts.URL_HELPERS
                        + "(function(){try{"
                        + "var can=typeof tvdyCanSign==='function'&&tvdyCanSign();"
                        + "var ac=typeof tvdyFindAcrawler==='function'&&!!tvdyFindAcrawler();"
                        + "return JSON.stringify({can:!!can,has:!!ac,p:(location.pathname||'')});"
                        + "}catch(e){return '{}';}})();",
                value -> {
                    if (!listMode) return;
                    boolean canSign = false;
                    try {
                        String raw = value;
                        if (raw != null && raw.length() >= 2 && raw.startsWith("\"") && raw.endsWith("\"")) {
                            raw = new JSONObject("{\"v\":" + value + "}").getString("v");
                        }
                        JSONObject o = new JSONObject(raw != null ? raw : "{}");
                        canSign = o.optBoolean("can", false);
                        Log.d(TAG, "list probe path=" + o.optString("p", "")
                                + " canSign=" + canSign + " hasSigner=" + o.optBoolean("has", false));
                    } catch (Exception e) {
                        Log.d(TAG, "list probe parse failed: " + value);
                    }
                    if (canSign) {
                        onReady.run();
                    } else {
                        Log.w(TAG, "list: sign unavailable");
                        notifyStatus("列表加载失败：签名不可用，请稍后重试");
                        scopedRepository.releasePageRequest();
                    }
                });
    }

    /** Issues the next fetch for whichever list is live. */
    private void requestListNextPage() {

        if (!listMode) {
            scopedRepository.releasePageRequest();
            return;
        }

        // 历史 is fetched natively even in native mode — see loadUserListNatively.
        // Every other list needs the page's signer, so it still needs a WebView.
        if (nativeTransport && scopedRepository.getKind() == ScopedVideoRepository.Kind.HISTORY) {

            requestHistoryListNatively();

            return;

        }

        if (webView == null) {
            scopedRepository.releasePageRequest();
            return;
        }

        if (pageFetchInFlight) return;

        if (!scopedRepository.hasMore()) {
            scopedRepository.releasePageRequest();
            return;
        }

        if (listPagesFetched >= MAX_LIST_PAGES) {
            scopedRepository.releasePageRequest();
            return;
        }

        pageFetchInFlight = true;

        apiCallsSeenAtNudge = apiCallsSeen;

        pageFetchTimeoutExtensions = 0;

        schedulePageFetchTimeout();

        String script;
        ScopedVideoRepository.Kind kind = scopedRepository.getKind();
        if (kind == ScopedVideoRepository.Kind.HISTORY) {
            Log.d(TAG, "fetch watch history list cursor=" + listCursor);
            script = FeedHookScripts.buildFetchHistoryScript(listCursor);
        } else if (kind == ScopedVideoRepository.Kind.COLLECTION) {
            // 收藏 › 视频 tab is the flat list. 收集 in 素材 folders is the one
            // other place a user's collected videos live, so once the video tab
            // has nothing more to give, drain those folders into the same grid
            // instead of showing a near-empty list.
            if (materialFolderId != null) {
                Log.d(TAG, "fetch material folder videos folder=" + materialFolderId
                        + " cursor=" + listCursor);
                script = FeedHookScripts.buildFetchCollectItemsScript(materialFolderId, listCursor);
            } else {
                Log.d(TAG, "fetch collect videos cursor=" + listCursor);
                script = FeedHookScripts.buildFetchCollectVideosScript(listCursor);
            }
        } else {
            Log.d(TAG, "fetch likes cursor=" + listCursor);
            script = FeedHookScripts.buildFetchLikesScript(listCursor);
        }

        webView.evaluateJavascript(script, null);

    }

    /**
     * One page of the 历史观看 browse, fetched without a WebView.
     * <p>
     * Deliberately uses {@code pageFetchInFlight} but never arms
     * {@link #schedulePageFetchTimeout}: that timeout exists to bound an
     * {@code evaluateJavascript} round-trip through the page, and there is no
     * script here for it to time out. The body lands in
     * {@link #handleHistoryData}, whose {@code listMode} branch owns the rest.
     */
    private void requestHistoryListNatively() {

        if (pageFetchInFlight) return;

        if (!scopedRepository.hasMore()) {
            scopedRepository.releasePageRequest();
            return;
        }

        if (listPagesFetched >= MAX_LIST_PAGES) {
            scopedRepository.releasePageRequest();
            return;
        }

        pageFetchInFlight = true;

        Log.d(TAG, "fetch watch history list natively cursor=" + listCursor);

        String url = FeedApi.historyUrl(listCursor);

        if (!FeedApi.requestBody(url, false, new FeedApi.BodyCallback() {

            @Override
            public void onBody(String bodyUrl, String body) {

                handler.post(() -> {

                    pageFetchInFlight = false;

                    handleHistoryData(bodyUrl, body);

                });

            }

            @Override
            public void onFailed(String reason, boolean blocked) {

                handler.post(() -> {

                    pageFetchInFlight = false;

                    // A `busy` client never made the request, so it says nothing
                    // about the endpoint — back off without consuming a strike.
                    if (FeedApi.REASON_BUSY.equals(reason)) {

                        scopedRepository.releasePageRequest();

                        handler.postDelayed(
                                FeedPumpController.this::requestHistoryListNatively, 1_000);

                        return;

                    }

                    handleListFetchFailed(reason);

                });

            }

        })) {

            pageFetchInFlight = false;

            scopedRepository.releasePageRequest();

        }

    }

    /**
     * Steps the 素材 pass to the next folder, appending its videos to the same
     * flat grid as the 视频 tab. Returns {@code false} once every folder in the
     * list has been visited (or there are none).
     */
    private boolean advanceToNextMaterialFolder() {

        int next = materialFolderIndex + 1;

        if (next >= scopedRepository.folderCount()) return false;

        FeedFolder folder = scopedRepository.getFolderAt(next);
        if (folder == null || folder.id == null || folder.id.isEmpty()) return false;

        materialFolderIndex = next;
        materialFolderId = folder.id;
        // Each folder pages from its own start.
        listCursor = 0;
        listPagesFetched = 0;
        scopedRepository.setHasMore(true);

        return true;
    }

    /** Issues the 素材 folder-list fetch that seeds {@link #advanceToNextMaterialFolder}. */
    private void requestMaterialFolderList() {

        if (webView == null || !listMode) return;

        pageFetchInFlight = true;
        apiCallsSeenAtNudge = apiCallsSeen;
        pageFetchTimeoutExtensions = 0;
        schedulePageFetchTimeout();
        Log.d(TAG, "fetch collect folders cursor=" + listCursor);
        webView.evaluateJavascript(FeedHookScripts.buildFetchCollectFoldersScript(listCursor), null);

    }

    public boolean isListMode() {

        return listMode;

    }

    /** Fetches used by the long-press list feature: likes / collection folders / collection items. */
    private static boolean isLikesApiUrl(String url) {

        return url != null && url.contains("douyin.com") && url.contains("/aweme/favorite/");

    }

    private static boolean isCollectsListUrl(String url) {

        return url != null && url.contains("douyin.com") && url.contains("/collects/list/");

    }

    private static boolean isCollectsVideoListUrl(String url) {

        return url != null && url.contains("douyin.com") && url.contains("/collects/video/list/");

    }

    /** 收藏 › 视频 tab. Distinct from the 素材 folder list above. */
    private static boolean isCollectVideosApiUrl(String url) {

        return url != null && url.contains("douyin.com") && url.contains("/aweme/listcollection/");

    }

    /** Returns the pump to the global recommend feed after leaving creator browse. */
    public void restoreFeedPump() {

        if (webView == null) return;

        // If the user backed out before the on-demand signer WebView became
        // ready, drop the browse that was waiting on it — otherwise it would
        // fire late and strand the pump in creator/list mode with the feed UI
        // on screen, which stops the native transport from paginating.
        pendingSignerAction = null;

        boolean wasOnProfile = creatorNavigatedToProfile;

        creatorMode = false;

        activeCreatorSecUid = null;

        creatorNavigatedToProfile = false;

        creatorPaginationState.reset();

        clearListMode();

        pageFetchInFlight = false;

        pageFetchRetryCount = 0;

        webView.evaluateJavascript("window.__tvdyCreatorMode=false;", null);

        // Drop any watched items that snuck into the for-you buffer while the
        // WebView visited profile/favorite APIs during creator browse.
        int purged = repository.purgeWatchedFromQueue();

        if (purged > 0 && listener != null) {

            listener.onWatchHistoryUpdated();

        }

        // A signer-only page is not carrying the feed, so there is nothing to
        // reload and the 精选 ladder must not be armed — the native transport
        // still owns the queue.
        if (signerOnly) return;

        // Only reload feed if we left jingxuan/home for the profile SPA.
        if (wasOnProfile) {

            webView.loadUrl(DouyinConstants.pumpStartUrl(loggedIn));

            scheduleJingxuanFallback();

        }

    }



    public boolean isCreatorMode() {

        return creatorMode;

    }



    public String getActiveCreatorSecUid() {

        return activeCreatorSecUid;

    }

    /** Leaves any list session and drops its buffer, without touching creator state. */
    private void clearListMode() {

        if (!listMode && materialFolderId == null) return;

        listMode = false;

        materialFolderId = null;

        materialFolderIndex = -1;

        materialFoldersRequested = false;

        listCursor = 0;

        listPagesFetched = 0;

        listFetchFailures = 0;

        scopedRepository.reset();

    }

    /** Ends an account-list session and returns the pump to the for-you feed. */
    public void exitUserList() {

        clearListMode();

        pageFetchInFlight = false;

        pageFetchRetryCount = 0;

        cancelPageFetchTimeout();

    }



    private void requestCreatorNextPage() {

        if (webView == null || !creatorMode) {
            creatorRepository.releasePageRequest();
            return;
        }

        if (activeCreatorSecUid == null || activeCreatorSecUid.isEmpty()) {
            creatorRepository.releasePageRequest();
            return;
        }

        // Already fetching; repo in-flight flag will clear when the current page completes.
        if (pageFetchInFlight) return;

        pageFetchInFlight = true;

        apiCallsSeenAtNudge = apiCallsSeen;

        pageFetchTimeoutExtensions = 0;

        schedulePageFetchTimeout();

        long cursor = creatorPaginationState.getMaxCursor();

        if (creatorNavigatedToProfile) {

            Log.d(TAG, "nudge creator profile pagination cursor=" + cursor);

            webView.evaluateJavascript(FeedHookScripts.TRIGGER_PAGE_FEED, null);

            return;

        }

        Log.d(TAG, "fetch creator post api cursor=" + cursor);

        webView.evaluateJavascript(

                FeedHookScripts.buildFetchCreatorPostScript(activeCreatorSecUid, cursor),

                null);

    }



    private void fallbackLoadCreatorProfilePage(String secUid) {

        if (webView == null || secUid == null || secUid.isEmpty()) return;

        creatorNavigatedToProfile = true;

        pageFetchInFlight = false;

        pageFetchRetryCount = 0;

        notifyStatus("正在打开博主主页…");

        Log.d(TAG, "fallback load creator profile page");

        webView.loadUrl(DouyinConstants.creatorProfileUrl(secUid));

    }



    private void handleCreatorPostData(String url, JSONObject root, JSONArray list) {

        if (!isCreatorPostForActiveUser(url)) {

            Log.d(TAG, "ignoring creator post for inactive user from " + url);

            onFeedCaptureComplete();

            return;

        }

        // Reject mis-attributed bodies (e.g. favorites JSON.parse under last post URL).
        if (list != null && list.length() > 0 && !listMatchesActiveCreator(list)) {

            Log.d(TAG, "ignoring post body author mismatch from " + url);

            onFeedCaptureComplete();

            return;

        }

        creatorPaginationState.updateFromCapture(url, root);

        creatorRepository.setHasMore(creatorPaginationState.hasMore());

        onFeedCaptureComplete();

        if (list != null && list.length() > 0) {

            Log.d(TAG, "creator post list from " + url + " count=" + list.length());

            notifyStatus("已加载博主作品…");

            creatorRepository.addAwemeList(list);

        } else if (creatorPaginationState.hasMore()) {

            handler.postDelayed(this::requestCreatorNextPage, 1_000);

        }

    }

    private boolean listMatchesActiveCreator(JSONArray list) {
        if (activeCreatorSecUid == null || activeCreatorSecUid.isEmpty() || list == null) {
            return false;
        }
        for (int i = 0; i < list.length(); i++) {
            JSONObject item = list.optJSONObject(i);
            if (item == null) continue;
            JSONObject author = item.optJSONObject("author");
            if (author == null) continue;
            String sec = author.optString("sec_uid", author.optString("sec_user_id", ""));
            if (activeCreatorSecUid.equals(sec)) {
                return true;
            }
        }
        return false;
    }



    private static boolean isCreatorPostUrl(String url) {

        return url != null && url.contains("/aweme/post");

    }



    private boolean isCreatorPostForActiveUser(String url) {

        if (!creatorMode || activeCreatorSecUid == null || activeCreatorSecUid.isEmpty()) {

            return false;

        }

        if (url == null) return false;

        try {

            android.net.Uri uri = android.net.Uri.parse(url);

            String secUserId = uri.getQueryParameter("sec_user_id");

            if (secUserId != null && !secUserId.isEmpty()) {

                return activeCreatorSecUid.equals(secUserId);

            }

        } catch (Exception ignored) {

        }

        return true;

    }

}


