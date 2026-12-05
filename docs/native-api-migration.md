# TODO：把 feed 取数从 WebView 泵迁移到原生 API

分支：`perf/cold-start-and-green-frames`
最后更新：2026-10-30

---

## 目标

**让冷启动不再加载 douyin.com 的 SPA。**

现在的冷启动必经之路是：WebView 加载 SPA → boot 约 22s → 页面自己发出首个 feed
XHR → 拿到数据。即使有快照能跳过这段，SPA 仍然照常启动，白白吃掉 CPU 和网络。

最终形态：**原生 HTTP 直接取 feed，喂给 `FeedRepository`，完全不启动 WebView。**
预期冷启动从 ~22–36s 降到 ~5s 量级。

分阶段的目标见文末「推进顺序」。

---

## 背景：两条路是什么

| | pump（现状） | 原生（目标） |
|---|---|---|
| 实现 | `FeedPumpController` | `FeedApi` |
| 方式 | 隐藏 WebView 加载 SPA，注入 JS hook 住页面的 fetch/XHR，抄走页面自己发出的 feed JSON | 进程内 `HttpURLConnection` 直接请求 `/aweme/v1/web/...` |
| 谁发请求 | **抖音网页自己**（带它自己的签名和身份） | 我们 |
| 播放 | ExoPlayer 原生解码 | 同左（两条路的播放都是原生，WebView 从不显示画面） |

---

## 已完成 ✅

### 1. `FeedApi`：可用的原生客户端

`app/src/main/java/mulin/tvdy/data/FeedApi.java`（约 600 行，**零新依赖**）

已验证可用的无签名接口面：`tab/feed`、`history/read`、`aweme/favorite`、
`collects/list`、`aweme/listcollection`（POST）、`user/profile/self`、`aweme/post`。

**两条铁律（已实测，有单测锁住）：**

- **绝不发 `timestamp`。** 带上它会让 Argus 去校验签名 → `403 Blocked by
  ArgusSecurityPlugin Sign Invalid`。连"不签名但带 stale timestamp"都会挂。
- **绝不主动签名。** `a_bogus` 签到自己的请求上是反模式，只有风险没有收益。

`FeedApiUrlTest.neverSendsTimestampOrSignature()` 就是锁这两条的。

**门槛是 `Referer: https://www.douyin.com/`**，不是签名。

### 2. `ttwid` 可以自己申请 —— 这是关键突破

**原生不再依赖 WebView 先跑过一次。**

```http
GET  https://www.douyin.com/                     → Set-Cookie: __ac_nonce=...
POST https://ttwid.bytedance.com/ttwid/union/register/
     Cookie: __ac_nonce=<nonce>
     {"region":"cn","aid":6383,"needFid":false,"service":"www.douyin.com",
      "migrate_info":{"ticket":"","source":"node"},
      "cbUrlProtocol":"https","union":true}
                                                 → Set-Cookie: ttwid=1%7C... (127 字符)
```

两个普通 HTTP 请求，无签名、无 WebView。实现为 `FeedApi.ensureIdentity()`。

**验证：**
- TV 首装（`pm clear`，WebView 从未跑过）：`ttwid len=127 accepted=true` @ +1.5s，
  第一页 feed @ +6.0s
- 开发机（马来西亚出口，此前从来只收到 `blocked`）：`http=200 bytes=600953 items=6`

> 早先"原生依赖 SPA boot 才有 ttwid"的结论是**错的**，它来自一次失败的测量。
> "WebView 能拿到"本身就是存在性证明 —— 那条路一定存在。已作废。

### 3. `refresh_index` 的行为已测清

| `refresh_index` | 2 | 3 | 14 | 14 | 99 | 99 | 2 |
|---|---|---|---|---|---|---|---|
| items | 6 | 6 | 4 | 6 | 6 | 6 | 3 |

- **`refresh_index` 不是页大小旋钮**，它只选「哪一页」。2/3/14/99 都是 ~6。
- **服务端不去重**。同一个 `ri` 连打照样出大页（14→4 再 6；99→6 再 6）。
  早先「服务端对已下发的 ri 去重」的假设**已推翻**。
- **`ri=1` 是异类**：它是 feed 首页、只返回 2。此前所有「2 条」的观测都源自
  这一个值（旧探针全用 `ri=1`）。floor 是 ~6，不是 2。
- **零重叠**：37/37、40/40 全入库，是真分页器。

### 4. `FeedBackfill`：原生兜底填充器（已实现，但价值待定）

`app/src/main/java/mulin/tvdy/data/FeedBackfill.java`

快照缺失/过期时在后台用 `FeedApi` 攒够一屏写回快照。触发点
`PlayerActivity`、诊断 extra `tvdy_native_backfill`、单测 4 个全过。

**但它目前是冗余的** —— 见下方「卡点」。

### 5. `FeedWalkProbe`：原生持续翻页压测（第 0 步已完成 ✅）

`app/src/main/java/mulin/tvdy/data/FeedWalkProbe.java`

```
adb shell am start -n mulin.tvdy/.player.PlayerActivity --ei tvdy_native_walk 30
adb shell cat /sdcard/Android/data/mulin.tvdy/files/native-walk.txt
```

背靠背连打 `refresh_index=2..31`，**同时不启动 pump**（两者共用 `FeedApi` 的
single-flight 客户端和同一条链路，一起跑等于两个都没测）。结果写文件而不是只打
logcat —— walk 跑一分半，环形缓冲会绕圈。

**2026-10-29 实测（30 页，干净一轮）：**

| 指标 | 结果 |
|---|---|
| 请求 | 30 次连续，**fail=0 / blocked=0** |
| 页大小 | 6,6,4,6,6,6,6,4,5,5,6,6,6,3,5,4,6,6,6,4,3,3,6,6,6,3,4,4,6,6 |
| 均值 | **5.1**（不是 6，也不是 3–4） |
| 衰减 | head5=5.6 → tail5=4.6，**轻微**，没有崩塌 |
| 重叠 | rawItems=153 / unique=153 / **dup=0** |
| 延迟 | 稳态 **~2.7s**；i=0 是 12–20s（启动期争抢） |

**结论：完全 API 可行。** 30 次背靠背请求零失败零 `blocked`，页大小稳定在 5 上下，
零重复 —— 服务端没有对连续翻页限流，也没有衰减到不可用。卡点 1 解除。

**顺带纠正一个框架错误：** 卡点 1 当初说「原生要把缓冲填到 `LOW_WATER_MARK=5`
需要约 3 倍请求量」。但决定能否跟得上的是 **items/秒**，不是 items/请求：

| | 每请求条数 | 每请求耗时 | items/s |
|---|---|---|---|
| 原生 | ~5 | ~2.7s | **~1.85** |
| pump | 15–19 | ~7s（页面响应 nudge 的实测值） | ~2.5 |

两者**同一量级**，不是 3 倍关系。原生慢一点，但远不到「跟不上」的程度。pump 的
`~7s` 取自 `FeedPumpController.LITE_JSON_FALLBACK_MS` 附近的注释，**没有在本轮重测**
——要拿它下结论之前应该自己测一次。

### 6. 关于「TV 的 Wi-Fi 会掉线」

压测头两轮分别在**第 12 页和第 23 页**被截断，reason 都是
`UnknownHostException: Unable to resolve host "www.douyin.com"`。查 logcat 是：

```
23:56:40.559 ConnectivityService: Marking [144 WIFI] destroyed, awaiting replacement within 5000ms
23:56:40.561 WifiClientModeImpl: Leaving Connected state
23:56:40.629 FeedApi: request failed ... UnknownHostException
```

**是`FREE WIFI 5G`这个 AP 在掉线重连，不是服务端限流，也不是原生路径的问题。**
pump 的 WebView 依赖同一条链路，同样会中招。

`FeedWalkProbe` 因此**重试网络类失败、绝不重试 `blocked`**：`blocked` 是服务端对
这个 endpoint 给出的答案，重试既是滥用也不会改变答案；网络失败跟 endpoint 无关，
不该让它结束测量。重试会打进日志，所以「靠重试才跑完的」不会被误当成干净的一轮。

（`Walk.stopReason()` 就是为这个区分写的：连续 5 个 `blocked` → `stop=blocked`，
连续 5 个普通失败 → `stop=network`。早期版本只有一个 `rateLimited=true`，把这两件
事混成了一件，差点把一次 DNS 故障读成「被限流了」。）

### 7. 其它

- `FeedSnapshotStore.isUsable()`：统一的「快照是否可用」判断
- 诊断 extra：`tvdy_no_snapshot`、`tvdy_native_feed_probe`、`tvdy_native_backfill`
- 构建/测试全绿：`./gradlew :app:assembleDebug :app:testDebugUnitTest`

---

## 卡点 ⚠️

### 卡点 1（已解除 ✅）：原生每页 ~5 条，pump 是 15–19 条

**2026-10-29 已测清，见上方「已完成 · 5」。** 30 次背靠背请求零失败、零 `blocked`、
零重叠，页大小稳定在 5.1，衰减轻微（5.6→4.6）。不会被限流。

而且原来的「3 倍请求量」是错的框架：真正决定跟不跟得上的是 items/秒，
原生 ~1.85 vs pump ~2.5，**同一量级**。

**页小这件事本身仍然是真的**，只是它不再是拦路的未知数，而是一个已知的、
同量级的代价。

### 卡点 2（已解除 ✅）：原生还没接播放路径

> **已解决。** 原生现在通过 `FeedPumpController.nativeTransport` 直接喂
> `handleFeedData` → `FeedRepository`，**自 2026-10-31 起这是默认路径**（原先需要
> `--ez tvdy_native_feed true`），完全不建 WebView。用 `--ez tvdy_webview_feed true`
> 才回到泵 + SPA。下面的描述保留作历史记录，代码位置已过时。

代码事实（用 grep 验过）：

- `FeedApi` 只有两个调用点，**都不在播放路径上**
  - `FeedBackfill.java:259` —— 只写快照文件，**明确不碰 repository**
  - `PlayerActivity.java:912` —— 诊断探针
- `PlayerActivity.java:580` 的 `pump.start(...)` **无条件执行**

所以今天的实际形态是：**pump 取数 → 原生只做备份写盘 → SPA boot 仍是每次
冷启动的必经之路。原生省下的时间 = 0。**

要变成完全 API 需要：
1. 给 `FeedApi` 接一个 `PageRequester` 实现（接口已存在，pump 是唯一实现）
2. 条件化 `pump.start()`（原生可用时不启动 WebView）
3. 解决卡点 1

### 卡点 5（新的，阻塞转正）⚠️：原生的 `play_addr` URL 全部 403

第 1/2 步做完之后实测（2026-10-30，各 3 次，交替跑，`--ez tvdy_no_snapshot true`）：

| | pump | 原生 |
|---|---|---|
| 拿到 feed body | ~19.6s | **~5.2s** |
| 首帧 | **~22s** | **~54s** |

**feed body 提早 14 秒到，首帧却晚 32 秒。** 多出来的时间全在 CDN 候选重试阶梯：
原生 body 里的 `play_addr` 每一个都 403，播放器要试到第 7/12 个
（`douyin.com/aweme/v1/play/dash/?…&sign=…`）才成功，白烧约 46 秒。

**已排除**（都实测过，别重测）：UA 不一致、播放 cookie 不一致、候选列表结构不同、
重试阶梯本身有问题（同一份代码，pump 侧首帧只要 1.4s）。

**未验证的猜测，按值得先试的顺序**：见
`docs/native-transport-handoff.md`「尚未验证的猜测」。

**结论：接口没问题，播放 URL 的签发才是卡点。不解决它，B 方案在无快照冷启动上
是净亏，不能转正。**

### 卡点 3：`FeedBackfill` 目前是冗余的

实测到的竞争（删快照、留 jar）：

```
+20.5s  pump 自己抓到 n=20
+24.0s  backfill 写 17 条
+29.1s  pump 写 19 条覆盖掉它
+30.4s  首帧
```

pump 在首装场景**本来就会自己写快照**。backfill 唯一的价值是 pump 的 SPA 路径
失败（离线/被拦/页面改版）但原生 API 仍可用 —— 真实但很窄。

**去留待定**，取决于是否转向完全 API。

### 卡点 4：依赖第三方端点

`ttwid.bytedance.com/ttwid/union/register/` 是抖音自家端点，跟 feed API 同源的
脆弱度 —— 服务端随时可能改。所以适合做「优先路径 + pump 兜底」，
**不适合做唯一路径**。

---

## 推进顺序

### 第 0 步（已完成 ✅）：测原生持续翻页

用新写的 `FeedWalkProbe` 跑了 30 页背靠背，`fail=0 blocked=0 dup=0`，
页大小 5.1，衰减轻微。

**判据命中「完全 API 可行」这一支。** 下面的步骤解锁。

**但下一步的分叉要先定** —— 见文末「下一步的分叉」。

### 下一步的分叉（已定：选 B，全部原生）

> **决策已下：目标是全部用 API，不用 WebView。**
> 实现方式与 A/第 1 步的写法不同 —— 不是另写一个 `PageRequester`，而是**在
> `FeedPumpController` 里换传输层**。理由：`handleFeedData(url, json)` 本来就以
> URL 为键、由 body 驱动，WebView 只是抖音自己签名请求的传输。另写
> `PageRequester` 会变成第二个 feed 路由器，和这个漂移。
>
> **第 1、2 步已按此完成**（`FeedPumpController.nativeTransport`），
> 但**没有转正** —— 实测暴露了卡点 5。当前完整状态、复现命令、下一步查什么：
> **`docs/native-transport-handoff.md`**。

| | 原生 | pump |
|---|---|---|
| 冷启动（无快照） | 首帧 **~54s**（实测 3 次） | **~22s**（实测 3 次） |
| 拿到 feed body | **~5.2s** | ~19.6s |
| items/秒 | ~1.85 | ~2.5 |
| 每请求条数 | ~5 | 15–19 |
| 依赖 | 自签 `ttwid` + 无签名接口 | WebView + douyin 页面不改版 |
| 有快照时 | **省下 0** | 不在关键路径上 |

### 第 3 步：收敛

- 重新评估 `FeedBackfill` 去留
- 更新 README 的架构描述（现在写的是「隐藏 WebView 数据泵」）
- 清理 `capture/` 下的临时探针

---

## 关键约束（动手前必读）

- **构建**：SDK 走 `ANDROID_HOME`（`C:/Users/jie/AppData/Local/Android/Sdk`），
  无 `local.properties`。`./gradlew :app:assembleDebug :app:testDebugUnitTest`
- **真机**：`192.168.1.106:5555`（MiTV-AFMU0 / Amlogic s7d / Android 14），
  **没有模拟器，一切以真机为准**。`adb` 不在 PATH，在
  `C:/Users/jie/AppData/Local/Android/Sdk/platform-tools`
- **`am start` 传布尔 extra 必须用 `--ez`**。用 `-e` 会当 String，
  `getBooleanExtra` 只认 `"true"`，`-e tvdy_skip_hooks 1` 会静默读成 false
- **`PlayerActivity` 里的 intent extra 必须在所有读取它们的调用点之前解析**
  （之前挪到后面导致 `tvdy_no_snapshot` 静默失效）
- **不要用 `head -N` 截探针输出** —— 会误判成「没返回结果」。写文件再解析
- **CDP 调试**：`adb forward tcp:9222 localabstract:webview_devtools_remote_<pid>`，
  App 进程重启后 socket 名会变，必须重新 forward

---

## 参考

- **当前进度交接（先读这个）：`docs/native-transport-handoff.md`**
- 实测数据与详细推理：memory `feed-api-is-unsigned-and-referer-gated`
- 冷启动现状：memory `cold-start-is-network-bound`
- 快照与预取机制：`FeedSnapshotStore`、`MediaPrefetcher` 的类注释
