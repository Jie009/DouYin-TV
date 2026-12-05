# 原生传输层：进度交接（2026-10-30，2026-10-31 已解阻）

> 给下一个会话的提示文档。读这一篇就够，不用先读 `native-api-migration.md`
> （那一篇是迁移计划，本篇是"现在到哪了、下一步做什么"）。

## 一句话结论（2026-10-31 更新：**403 已解决**）

**WebView 已经可以从 feed 路径上拿掉了，首帧不再倒退。**
原生的 403 不是签名问题——**每条 `play_addr.url_list` 里本来就同时带着
一条 `www.douyin.com/aweme/v1/play/?…sign…` 网关链接**，直接 CDN 链接
（`v3-web-prime.douyinvod.com` 等）会 403，而同一 item 的网关链接稳定 206。
网关一直在候选列表里，只是被排序排到了最后（没有 `br=` → 按 50000 处理），
所以播放器要试到第 7 个才成功，白烧约 46 秒。**把网关提到候选首位即可。**

| | 泵（基线） | 原生（修复前） | 原生（修复后） |
|---|---|---|---|
| 首帧 | 21–38s | 52.7–55.9s | **8.5–13.2s** |
| 重试阶梯 | 0 | ~6 次/条 | **0** |
| HTTP 403 | 0 | 每条 URL 一个 | **0** |

**为什么 CDN 链接会 403：**抖音按身份下发 CDN 主机名，是一台一次性的抽奖。
2026-10-31 实测：8 个新注册的 `ttwid` 里 7 个拿到的主机对**所有**播放 URL
返回 403，只有 1 个拿到能用的（`v26-webf`）。同一身份内主机是稳定的。
所以这不是抖动，是**大部分身份都会踩**——泵虽然这次没踩，但它解析同一份
`FeedVideo`，也在同一概率下。网关（302 → 正确签名的 CDN URL）不受影响。

---

## 一、这次做完的事（已验证）

### 1. `FeedApi` 拆出传输接缝（架构核心）

`FeedPumpController.handleFeedData(url, json)` 本来就是**完全以 URL 为键、完全由
body 驱动**的——WebView 只是抖音自己签名请求的传输层。所以迁移不是重写 feed 管线，
而是换一个传输层。据此重构：

| 新增 | 作用 |
|---|---|
| `FeedApi.dispatch(url, post, ResponseHandler)` | 单飞/工作线程策略 |
| `FeedApi.fetch(url, post, ResponseHandler)` | 只做 HTTP + 状态码 |
| `FeedApi.onFeedBody(url, bytes, body, cb)` | 只做 JSON 解析 |
| `FeedApi.requestBody(url, post, BodyCallback)` | **原始 body 原语**，泵复用它 |
| `feedPageUrl` / `creatorPostUrl` / `historyUrl` / `likesUrl` / `collectFoldersUrl` / `collectVideosUrl` / `collectItemsUrl` | 每个端点的 URL 构造器，泵和探测共用 |

新增常量：`FIRST_FEED_REFRESH_INDEX = 2`、`REASON_BUSY = "busy"`、
`COLLECT_VIDEOS_IS_POST = true`。

### 2. `FeedPumpController` 原生传输模式

`FeedPumpController.nativeTransport`（静态，同 `skipHookInjection` 的模式）：

- `start()` 分支 → `startNativeTransport()`：**不建 WebView**，后台线程
  `ensureIdentity()` → `requestNativeFeedPage()`
- `requestNextPage()` 分支 → `requestNativeFeedPage()`（`refresh_index` 从
  `paginationState` 取，也就是**两种传输共用同一套游标记账**）
- `fetchNative(url, post)` → `FeedApi.requestBody` → 主线程
  `handleFeedData(url, body)`，**和页面捕获走的是同一个入口**
- 失败策略：`busy` 不算失败；连续 `NATIVE_MAX_CONSECUTIVE_FAILURES = 3` 次非
  busy 失败后 `nativeGivenUp` 闭锁，不再被仓库的 refill 重启

启动引导机制（kickstart 阶梯、hook ticker、精选 fallback、page-fetch timeout）
在这一模式下**全部不启动**，因为它们只为了催 SPA 发出第一个请求。

### 3. 跳过 WebView 预热

`WebViewPumpWarmup.disabled`，由 `PlayerActivity.onCreate` **最开头**设置（必须在
`Application.onCreate` 投递的 runnable 执行之前）。已在设备上验证：原生模式下不再
出现 `WebView warmup done` 行。

### 4. 其他

- **删除 `NativeFeedSource.java`**——在传输接缝方案下它是多余的第二个 feed 路由器
- `FeedBackfill.requestPage` 改走 `FeedPageFetcher`
- `PlayerActivity` 里三个从没被读过的死字段（`nativeFeedSource` /
  `nativeDecision` / `pumpStarted`）和 `NATIVE_DECISION_*` 常量已删除
- `FeedWalkProbe` + `FeedWalkProbeTest`（12 个测试）保留

构建与测试：`./gradlew :app:assembleDebug :app:testDebugUnitTest` **通过**。

---

## 二、实测数据（小米电视 MiTV-AFMU0，2026-10-30）

复现命令（`--ez` 必须用，`-e` 会当 String）：

```bash
adb shell am force-stop mulin.tvdy
adb shell am start -n mulin.tvdy/.player.PlayerActivity \
    --ez tvdy_no_snapshot true                              # 原生（自 2026-10-31 起为默认）
adb shell am start -n mulin.tvdy/.player.PlayerActivity \
    --ez tvdy_no_snapshot true --ez tvdy_webview_feed true  # 泵（基线）
adb logcat -d -s StartupTrace:I
```

| | 泵（基线） | 原生传输 |
|---|---|---|
| 首帧 | **21.2 / 23.6 / 21.5 s** | **53.4 / 55.9 / 52.7 s** |
| 首个 `aweme_list` | 18.6 / 19.5 / 19.7 s | **5.2 / 5.2 / 5.3 s** |
| 每页条数 | 7–20 | 6 |
| WebView 预热 | 有（52ms） | **无**（已跳过） |

**feed body 提早了约 14 秒到达，但首帧晚了约 32 秒。** 多出来的时间全在 CDN 候选
重试阶梯上——logcat 里的形态是：

```
retry muxed awemeId=… candidate=5/12 url=https://v3-web-prime.douyinvod.com/…
muxed play awemeId=… url=https://www.douyin.com/aweme/v1/play/dash/?…&sign=…   ← 第 7 个才成功
```

### 已经排除的差异

| 猜测 | 实测 | 结论 |
|---|---|---|
| UA 不一致 | 两边都是 `DouyinConstants.DESKTOP_USER_AGENT` | 排除 |
| 播放 cookie 不一致 | `cookieLen=2897` vs `2898` | 排除 |
| 候选列表结构不同 | 两边都是 `candidates=12`，首个都是 `v5-dy-ov-experiment.zjcdn.com/.../media-video-avc1/` | 排除 |
| 重试阶梯本身有问题 | 泵侧跑同样代码，首帧 1.4s | 排除 |

### 原假设的裁定（2026-10-31，全部实测）

| 猜测 | 实测 | 结论 |
|---|---|---|
| 1. URL 按身份签发，头不认 | 同一 item 的直接 CDN 403，网关 206 | **半对**：确实按身份，但差在 **CDN 主机名**，不在请求头 |
| 2. 缺 `msToken`/`webid` | 补了也没用；403 的是主机，不是签名 | **排除** |
| 3. `refresh_index` 起点不对 | 换任何起点，主机照旧抽奖 | **排除** |
| 4. CDN 抖动 | 8 个身份 7 个拿到死主机，同一身份内稳定 | **排除**（是身份相关的确定性抽奖） |

定性方法（可复现，**不需要电视**）：`FeedProbe.java`（见下方"离线复现"）
拉一页 feed，逐条打印 `play_addr.url_list[0]` 的主机并实际请求它。
`HostSweep.java` 每轮新注册一个 `ttwid`，看主机分布。

---

## 三、还没做的

### 阻塞项

- ~~**上面的 403 问题**~~ **已解决（2026-10-31）**——见第一节。
  改动：`FeedVideo.collectPlayUrls` / `collectSplitPlayUrls` 把
  `/aweme/v1/play/`（组合流）和 `/aweme/v1/play/dash/`（分离流视频轨）
  网关排到候选首位；`MediaCacheStore.canonicalKey` 为网关 URL 单独建键
  （否则没有 `/video/tos/` 标记会**把所有视频塌到一个键**）；
  `DouyinPlaybackRegistry.samePlayResource` 同样不能对网关做路径匹配
  （否则不同视频会串 Referer）。三条各配了单元测试。

### 功能缺口（原生模式下静默失效，不是崩溃）

> **2026-12-05 更新：下面这张表已过时，改动见「六、混合模式」。**
> 结论变了——不是「要么全原生、要么全 WebView」，而是 **feed 原生 + 按需 WebView**：
> 账号类功能不再静默失效，而是在第一次用到时懒建一个专职签名的 WebView。

| 功能 | 旧现状 | 2026-12-05 |
|---|---|---|
| 观看历史同步 | 完全不跑 | **原生**（端点不需签名） |
| 播放上报 `reportPlay` | 完全不跑 | **有意不做**（需签名，见第六节） |
| 登录探测 | 不跑 | 早已原生（`LoginStatusChecker`） |
| 喜欢 / 历史 / 收藏 / 素材 列表 | 静默失效 | **懒建 WebView 恢复**；历史走原生 |
| 作者主页视频网格 | 静默失效 | **懒建 WebView 恢复** |
| 精选 fallback / kickstart / hook ticker | 不启动 | 启动页仍不启动；签名页也**刻意不启动** |

### 尚未转正的部分

**原生传输自 2026-10-31 起是默认路径**（`PlayerActivity.nativeFeedResolved()`）。
要回到泵 + WebView，用 `--ez tvdy_webview_feed true`；迁移期的
`--ez tvdy_native_feed true` 仍然接受（与默认一致），
`--ez tvdy_native_feed false` 也仍会切回泵，免得旧测量命令改变含义。

---

## 四、约束与坑（照抄，别重新踩）

- 构建：`export ANDROID_HOME="C:/Users/jie/AppData/Local/Android/Sdk"`，
  **没有 `local.properties`**；`./gradlew :app:assembleDebug :app:testDebugUnitTest`
- 真机 `192.168.1.106:5555`，无模拟器，**一切以真机为准**；`adb` 不在 PATH
- **`am start` 传布尔 extra 必须 `--ez`**（`-e` 当 String，`getBooleanExtra` 只认 `"true"`）
- `PlayerActivity` 的 intent extra **必须在所有读取点之前解析**；
  `WebViewPumpWarmup.disabled` 更早，在 `onCreate` 第一行
- **不要用 `head -N` 截探针输出**（会误判成"没返回结果"），写文件再解析
- 两条铁律（已实测）：**绝不发 `timestamp`**（触发 Argus → 403）、**绝不主动签名**
  （`a_bogus`）。闸门是 `Referer: https://www.douyin.com/`
- 电视 Wi-Fi 每分钟重连一次，`UnknownHostException` 是网络不是限流——
  代码里 `blocked` 和 network 绝对不能混为一谈（`FeedWalkProbe.Walk.stopReason()`）
- **`FeedPumpController.java` 整个文件是双倍行距**，编辑时保持

---

## 五、Step 0 的结论（背景，已关闭）

`refresh_index` 2..31 连打 30 次：`fail=0 blocked=0 dup=0`，页大小 5.1 均值
（不是担心的 3-4 衰减），head5=5.6 → tail5=4.6。**接口能持续翻页，不限流。**

按 items/sec 算：原生 ~5/2.7s ≈ 1.85，泵 15-19/~7s ≈ 2.5，同一量级。
小页是已知成本，不是未知阻塞。**真正的问题是播放 URL，不是 feed 接口。**

---

## 六、混合模式：feed 原生 + 按需签名 WebView（2026-12-05）

### 为什么改

2026-10-31 把 feed 转成纯原生后，**账号类功能全断了**——主播主页、喜欢/收藏/历史
列表、播放上报，全都是 `webView == null` 直接 return 的静默失效。追 API 追过头了：
`docs/webview-removal-plan.md` 第 0 步已经实测清楚，**喜欢/收藏/作者主页/播放上报
必须签名，签名只能在页面上下文里当场生成**（不是接口，是本地 JS 算的，且要真实浏览器
指纹）。所以「全部 API 化」这条路在这些功能上根本走不通。

结论：**两条路结合**，而不是二选一。

### 设计

| 层 | 走什么 | 理由 |
|---|---|---|
| 冷启动 feed | **纯原生**，零 WebView | 8.5–13.2s 首帧，这是之前优化的成果，不动 |
| 观看历史同步 | **原生** | `/history/read/` 实测 200 items=20，不需签名 |
| 历史观看浏览 | **原生** | 同上，不为一屏历史付一次 SPA boot |
| 主播主页 / 喜欢 / 收藏 | **按需懒建 WebView** | 需签名，只能页面算 |
| 播放上报 | **不做** | 需签名且无原生兜底，见下 |

### 关键机制：`signerOnly` 模式

懒建的那个 WebView 是**专职签名**的，不能让它反过来喂 feed 队列。三个闸门：

1. **`handleFeedData` 里丢页面 feed 体**：`nativeTransport && isFeedApiUrl(url)` 直接
   return。签名页启动时 SPA 会自己发 feed XHR，浏览列表时页面还停在 feed 页、会持续
   发——放进来会改写原生翻页游标、把队列填重。
2. **不启动引导阶梯**：`onPageStarted`/`onPageFinished`/`onProgressChanged` 在
   `signerOnly` 时全部提前返回，hook ticker、kickstart、精选 fallback 一个都不启动。
   它们只为「催 SPA 发第一个 feed 请求」而存在，签名页不需要。
3. **`restoreFeedPump` / `hardRestart` / `reloadFeed` / `softReloadAfterLogin`** 在原生
   模式下不再 reload 页面，改为重发原生页请求。

**但 `injectHooks()` 仍然注入**：签名脚本依赖 `window.__tvdyEnvUrl`（页面自己请求里的
`webid`/`uifid`），那只有 hook 会填。抑制的是**引导阶梯**，不是 hook 本身。

### 就绪探测

`ensureSignerWebView(onReady)` 懒建视图，`pollSignerReady` 每 500ms 问一次
`tvdyCanSign()`，最多 20 次（~10s）。就绪后跑挂起的动作（`pendingSignerAction`）；
超时则报「账号功能暂不可用」并仍然跑一次（fetch 脚本自己有签名检查，会走正常失败路径）。
用户中途退出（`restoreFeedPump`）会清掉挂起动作，避免它迟到把 pump 卡在 creator 模式。

### 播放上报为什么不恢复

`/aweme/v1/web/aweme/stats/` 需签名，实测 403，且**没有像 feed/history 那样的免签名兜底**。
原生模式要恢复它，要么每次播放建一个 SPA（远比上报本身贵），要么静默失败。所以**记为
有意不做**，而不是静默 no-op：本地播放和本地 watched-store 不受影响，只有抖音侧的播放
计数少这些。若签名页恰好活着（用户正在浏览主播/列表），上报仍会走它。

### 改动清单

- `FeedPumpController`：`signerOnly` / `pendingSignerAction` / `signerPollInFlight` 字段；
  `ensureSignerWebView` / `injectSignerHelpers` / `pollSignerReady`；
  `loadCreatorProfile` / `loadUserList` 的 `webView == null` 提前返回改为懒建；
  `fetchNextHistoryPage` / `tryStartWatchHistorySync` 原生分支 + `onNativeHistoryFailed`；
  `loadUserListNatively` / `requestHistoryListNatively`；`handleFeedData` 的丢页面 feed 闸门
- 构建与测试：`./gradlew :app:assembleDebug :app:testDebugUnitTest` **通过**
- **待办**：真机验证（电视当时不在线）。验收点见下。

### 验收点（真机）

```bash
adb shell am force-stop mulin.tvdy
adb shell am start -n mulin.tvdy/.player.PlayerActivity
# 冷启动应无 WebView（logcat 无 "pump new WebView()" / "WebView warmup done"）
# 点开主播主页 → logcat 出现 "signer WebView: building on demand" → "ready at attempt N"
#   网格应正常出视频；返回后 feed 继续正常翻页
# 长按 → 喜欢/收藏 → 同样懒建
# 长按 → 历史观看 → 不应建 WebView（走 requestHistoryListNatively）
```
