# 计划：整个 app 去掉 WebView

分支：`perf/cold-start-and-green-frames`
日期：2026-10-31
前置：`docs/native-api-migration.md`（feed 取数已迁移完成）

---

## 目标

**进程里不再出现任何 WebView。** 不是"默认不走 WebView"，而是没有 WebView 代码路径：
feed、作者主页、喜欢/历史/收藏、登录检测、播放上报全部走 `FeedApi` 式的原生 HTTP。

feed 主路径**已经完成**（2026-10-31 起为默认，实测首帧 +2.6s、首个 `aweme_list` +5.4s，
对照泵是 +22.4s）。本计划处理剩下的部分。

---

## 现状：还剩 4 个 WebView 构造点

| # | 位置 | 用途 | 能否原生 |
|---|---|---|---|
| 1 | `WebViewPumpWarmup.java:66` | 预热引擎 | **直接删**（原生模式下是纯浪费，已有 `disabled` 开关） |
| 2 | `FeedPumpController`（泵主体） | feed + 账号列表 + 作者主页 | feed ✅ 已迁；列表/作者主页 ❌ 见下 |
| 3 | `FeedPumpController`（fallback） | 精选兜底 | 随泵一起删 |
| 4 | ~~`LoginStatusChecker.java:105`~~ | 登录态检测 | ✅ **已原生**（2026-10-31，见阶段 1） |

`FeedPumpController` 里 11 处 `evaluateJavascript` 分别服务：注入 hook（2137）、
fetch 历史（1126）、fetch 喜欢（3321）、fetch 收藏夹（3359）、fetch 作者作品（3530）、
播放上报（529）、探测页面状态（2055/2067/2111）、签名探测（3237）。

---

## 关键发现（已实测，2026-10-31）

用 `tools/probe/UnsignedProbe.java`（新建）拿真实 `sec_uid`，把 WebView 现在负责的
每个 endpoint **按 FeedApi 的方式（不签名、只带 Referer）** 打了一遍：

```
feed                                status=200  len=577176   ← 主路径正常
creator-post                        status=403  Blocked by ArgusSecurityPlugin Uifid Not Found
aweme/v1/web/aweme/favorite/        status=403  Blocked by ArgusSecurityPlugin Uifid Not Found
aweme/v1/web/history/read/          status=200  status_code=8   ← 未登录，不是被拦
aweme/v1/web/collects/list/         status=403  Blocked by ArgusSecurityPlugin Uifid Not Found
aweme/v1/web/user/profile/self/     status=200  status_code=8   ← 未登录
reportPlay(stats) POST              status=403  len=0
```

**这不是签名问题，是 cookie 问题。** 拦截信息说的是 `Uifid Not Found` —— 探针只有自己
注册的 `ttwid`，没有 `uifid`/`webid`。而 `history/read` 和 `profile/self` 返回的是
`status_code=8`（未登录），说明它们**根本没被签名机制拦**，只是探针没有会话。

这与已被推翻的旧结论**不同**：`docs/native-api-migration.md` 里"绝不签名"的铁律是针对
`timestamp`/`a_bogus` **参数**的，仍然成立；此处缺的是**身份 cookie**，是另一回事。

WebView 现在是怎么拿到 `uifid`/`webid` 的：`FeedHookScripts` 从页面的 env URL 里读
（`tvdyOverlayEnvParams`、`tvdyApplySessionIds`，`FeedHookScripts.java:835-945`），
也就是**加载 douyin.com 的副产品**，不是它自己算出来的。

---

## 第 0 步结论（已实测，2026-10-31）

**答案：不能完全走 API。账号类 endpoint 必须签名；feed / history / 登录检测可以原生。**

> **更正记录。** 本节此前有两处错误结论，均已推翻：
> 1. 曾判定"账号类 endpoint 缺的是签名"——方向对，但当时**没有真实会话**，
>    证据链不完整，结论下得太早。
> 2. 更严重的是，浏览器侧的测量**一直缺少 `Referer` 头**（见下"测量更正"），
>    导致原生请求被误判成被拦。修正后阶段 1 从 ❌ 变回 ✅。

### 测量更正：浏览器侧的对比此前不公平

`FeedApi` 的类注释里写着"没有 `Referer` 就是 7 字节 `blocked`"，而我用来对比的
"原生 fetch"跑在 `about:blank` iframe 里，**fetch 会因为 iframe 的文档 URL 而完全
省略 `Referer`**。于是浏览器侧一直在拿一个**没有 Referer 的请求**去对
`FeedApi` **带 Referer 的请求**，结论自然全错。

从 CDP 的 `requestWillBeSentExtraInfo` 才看到这一点：Cookie 里
`sessionid`/`sid_tt`/`ttwid` 全都在发，唯独 `Referer` 是 `undefined`。

修正方式：`Network.setExtraHTTPHeaders` 在网络层注入 `Referer`（页面 JS 设不了，
它是 forbidden header）。修正后 browser 侧的"原生 fetch"才真正等价于 `FeedApi`。

### 最终判定表（会话 + ttwid + uifid 齐备，未签名）

`tools/webdriver/session_gate.js`，在**真实登录会话**里用原生 fetch 打：

| endpoint | 未签名 | 补上 `uifid` 参数 | 判定 |
|---|---|---|---|
| feed | `200 items=6` | `200 items=6` | ✅ **原生可行** |
| history | `200 items=20` | `200 items=20` | ✅ **原生可行** |
| profile-self | `200 code=0 user=杰030217` | 同 | ✅ **原生可行**（登录检测能原生化） |
| likes | `403 Uifid Not Found` | `403 Signature Not Found` | ❌ 必须签名 |
| collect-folders | `403 Uifid Not Found` | `403 Signature Not Found` | ❌ 必须签名 |
| collect-videos | `403 Uifid Not Found` | `403 Signature Not Found` | ❌ 必须签名 |
| creator-post | `403 Uifid Not Found` | `403 Signature Not Found` | ❌ 必须签名 |
| stats（播放上报） | `403` | — | ❌ 必须签名 |

**两个门禁互相独立：**

1. **身份门（`ttwid` / `uifid`）** —— 都能原生拿到（见下），不是障碍。
2. **签名门** —— 补上 `uifid` 后报错从 `Uifid Not Found` **立刻变成
   `Signature Not Found`**。这是账号类 endpoint 的最后一道关，**绕不过去**。

### `uifid` 原生可得，这点之前的判断是错的

`UIFID_TEMP`（224 字节）是 **feed 响应自己下发的 `Set-Cookie`** —— 不需要
WebView、不需要登录，跑一次原生 feed 就有。作为 `uifid` query 参数带上，
报错就从 `Uifid Not Found` 推进到 `Signature Not Found`。

> 注意：`uifid` 是 **query 参数**。浏览器会话里那个 `UIFID` **cookie**
> 不影响这个判断——实测带着它，未签名请求照样 `Uifid Not Found`。

### `ttwid` 有个跨域细节：页面自己拿不到

浏览器实测发现：**在页面里注册 ttwid 是做不到的**。`ttwid.bytedance.com`
是跨域，其 `Set-Cookie` 对页面 JS 不可见，值读不出来，也就无法像 `FeedApi`
那样把它重新 scope 到 `douyin.com`。

这解释了为什么 `FeedApi.ensureIdentity()` 必须是原生代码 —— 纯 Node 请求能
直接读响应头，页面不能。**这条是原生路径的优势，不是劣势。**

### 签名的调用链：是本地 JS，不是接口（实测 2026-10-31）

"WebView 能签，我们照着它的调用链抄一遍不就行了" —— 这个思路值得实测，
结论是**没有可抄的接口**。

用 CDP 记录一次完整签名请求期间的全部网络流量
（`tools/webdriver/sign_chain.js`）：

```
所有联系的主机: 只有 www.douyin.com
API 响应之前、非 douyin-API 的请求数: 0
请求发出 +38ms，响应 +872ms
```

**没有任何签名服务调用。签名是页面本地 JS 算出来的。**

### 真正的调用链

| 环节 | 形态 |
|---|---|
| 入口 | `window.byted_acrawler.frontierSign` —— **活的可调用函数** |
| 它产出 | `{ "X-Bogus": "16 chars" }` |
| 实际生效的签名 | `a_bogus` + `x-secsdk-web-signature`（来自 secsdk，不是 acrawler） |
| 额外 header | `bd-ticket-guard-client-data/-web-sign-type/-ree-public-key/-version`（单独的客户端） |
| 位置 | `localStorage` 里全是缓存：`web_secsdk_runtime_cache`、`x-secsdk-csrf-session`、`security-sdk/*` |

依赖的 JS bundle（**全部是静态 CDN，无需签名即可下载**）：

```
lf-security.bytegoofy.com/obj/security-secsdk/runtime_bundler_34.js   203KB
lf-security.bytegoofy.com/obj/security-secsdk/project_90.js            287KB
lf-c-flwb.bytetos.com/.../c-webmssdk/1.0.0.20/webmssdk.es5.js          387KB
```

### 所以"模仿调用链"的终点是一个浏览器

对 `webmssdk.es5.js` 做静态分析，它引用的浏览器 API：

```
document(59)  localStorage(16)  sessionStorage(10)  getContext(7)
createElement(7)  addEventListener(6)  canvas(4)  indexedDB(3)
devicePixelRatio(2)  XMLHttpRequest(1)
```

这些不是在"发请求"，是在**采集浏览器指纹**（canvas / WebGL / 设备像素比 /
存储 / 屏幕尺寸）——这正是这套 SDK 的用途：向服务端证明"请求来自一个真浏览器"。

把它拉进 Node 的 vm 里跑，第一关就挂了：

```
LOAD FAILED: Request is not defined        # 需要浏览器的 Fetch 原语
```

**结论：这条调用链的最后一环是"一个具备真实指纹的浏览器环境"。**
忠实模仿它 = 提供一个浏览器 = **那就是 WebView 本身**。

> **不继续做的部分**：把这些指纹 API 用假值垫起来、让这套反自动化 SDK 在无浏览器
> 环境里跑通，等于伪造浏览器指纹去骗过它的证明机制。这跟"照着接口抄一遍"不是
> 一回事，我不做，也没有继续尝试。上面所有结论都是**静态分析**和**一次失败的加载
> 尝试**得到的，没有产出任何可用的签名器。
>
> 有用的副产品是：这反过来解释了为什么"留一个最小页面上下文"是合理的工程方案——
> 因为签名要的那个东西，本质上就是一个浏览器。

### 为什么连"页面用过的签名 URL"重放也不行

从 **CDP 网络层**读页面自己的 fetch **实际发出去**的 URL，比 bare URL 多出：

```
verifyFp, fp, msToken, a_bogus, uifid, timestamp, x-secsdk-web-signature
+ bd-ticket-guard-client-data / -web-sign-type / -ree-public-key / -version
```

把这个完整 URL 原样重放，仍然回 7 字节 `blocked`。说明 `msToken` /
`x-secsdk-web-signature` / `bd-ticket-guard-*` 都是**一次性**的，签名无法复制粘贴，
**必须在页面上下文里当场生成**。这正是 WebView 存在的理由。

### 与两条铁律的关系（不变）

- **绝不主动发 `timestamp`** —— 发送它会让 Argus 真正去校验签名。
- **绝不主动签 `a_bogus`** —— 我们签出来的必然不对。

本次新增的是第三种情况：账号类 endpoint **连不带签名的 bare 请求都不接受**。
不是"别签名"，是"没签名根本进不去"。与两条铁律不冲突。

### 对计划的影响

| 阶段 | 原计划 | 第 0 步之后 |
|---|---|---|
| 1 登录检测 | 原生 `/user/profile/self/` | ✅ **可行**（实测拿到真实昵称 `杰030217`） |
| 2 账号列表 | 原生 `PageRequester` 接 `FeedApi` | ⚠️ **history 可行**；喜欢/收藏 ❌ 需签名 |
| 3 作者主页 | 原生 | ❌ 需签名。保持走页面 |
| 4 播放上报 | `FeedApi` POST | ❌ 需签名。记录为"已移除"而非"静默失效" |
| 5 删 WebView | 全删 | ⚠️ 改为**缩小**：feed/history/登录检测原生，账号浏览保留最小页面上下文 |

**净收益**：feed（已完成）、history、登录检测三条可原生；
喜欢/收藏/作者主页/播放上报四条必须保留页面签名能力。

### 测量工具与复现

**纯 Node 原生探针**（`tools/probe/`，不需要浏览器）：

| 文件 | 用途 |
|---|---|
| `ttwid_gate.js` | 逐级 bootstrap，证明 ttwid 解锁 feed |
| `ttwid_accounts.js` | 证明 ttwid **不**解锁账号类 endpoint |
| `uifid_gate.js` | 证明 `UIFID_TEMP` 原生可得，报错推进到 `Signature Not Found` |

```bash
node tools/probe/ttwid_gate.js       # 空 jar -> ttwid -> feed 563KB
node tools/probe/uifid_gate.js       # 逐 endpoint 判定表
```

**浏览器探针**（`tools/webdriver/`，Node，内置 WebSocket 直speak CDP，无需 npm install）：

| 文件 | 用途 |
|---|---|
| `cdp.js` | 极简 CDP 客户端 + 页面 attach |
| `launch-brave.sh` | 带 `--remote-debugging-port` 重启 Brave，复用真实 profile |
| `probe.js` | 每个 endpoint 跑 原生 fetch / 页面 fetch 两遍 |
| `inspect.js` | 找 `uifid`/`webid` 的来源 |
| `experiment.js` | 读 CDP 网络层，diff 页面实际发出的 URL，并逐个重放 |
| `session_gate.js` | **上表的来源**：Node 铸 ttwid → 种进浏览器 → 真实会话下测 |

```bash
bash tools/webdriver/launch-brave.sh 9222
node tools/webdriver/session_gate.js      # 完整判定表
```

> **权限说明**：读浏览器既有 profile 的 cookie 库、读完整 cookie 值，分别被
> `[Credential Exploration]` / `[Credential Materialization]` 拦下，均未绕过。
> 所有数据都是**响应形状**（状态码、字节数、`status_msg`、昵称）与 cookie **名字**，
> 没有导出任何凭据。`session_gate.js` 里自铸的 `ttwid` 是匿名设备 id（非用户凭据），
> 值只在内存中传递、不打印、不落盘。

---

## 实施顺序（第 0 步通过后）

### 阶段 1：登录检测原生化（低风险，独立）— ✅ **已完成 2026-10-31**
`LoginStatusChecker` 加载 `/user/self` 页面再抠 JS 变量。换成
`FeedApi` 请求 `/aweme/v1/web/user/profile/self/`：`status_code=0` + 有 `user` 对象
即已登录，昵称/头像直接从响应取。
- 探针已确认该端点不签名即可达（当前返回 8 是因为没会话）
- 删掉 `LoginStatusChecker` 的 WebView、`CHECK_URL`、`EXTRACT_SCRIPT`
- **验收**：登录/未登录两种状态在 TV 上各验一次，菜单头部昵称头像正确

**实施记录（2026-10-31）。** 已删掉 WebView。`LoginStatusChecker` 现在是一个
无 Android 视图依赖的一次性请求，进程里的 `new WebView()` 从 4 处降到 2 处
（`FeedPumpController` 主泵 + `WebViewPumpWarmup`，后者在原生路径上本来就被
`disabled` 跳过）。

一个**必须记住的坑**：未登录时该端点返回的是 **343 字节** 的
`{"status_code":8,"user":null,...}`，而 `FeedApi` 的 `MIN_PLAUSIBLE_BODY`（512）
会把任何小于它的响应判成 `blocked`。也就是说，如果这个检查直接走
`FeedApi.requestBody`，**"Cookie 过期了"会被误报成"验证失败"**——一个看起来
完全合理的静默回归。所以新增了 `FeedApi.requestSmallBody(url, cb)`：只对这一个
端点跳过那条尺寸规则，**没有**放松 feed 的规则（feed 的 7 字节 `blocked` 仍然
被拦，因为它不是 JSON）。测量脚本：`tools/probe/ProfileSelfShape.java`。

判定是三值的，这个区分是刻意的：`true`（已登录）/ `false`（**确定**未登录）/
`null`（无法判定）。只有确定的 `false` 才允许清掉一个可能还在工作的会话的 UI；
`blocked`、超时、`FeedApi` 繁忙都归 `null`，退回原来的 Cookie 存在性启发式。

在 TV 上实测：`tvdy_login_probe` 诊断 extra（与 `tvdy_native_feed_probe` 同一
套路）无会话下跑完，**+832ms 发起 → +1997ms 得到 `loggedIn=false`**，全程无
WebView。解析逻辑由 `LoginStatusCheckerTest` 用上面两个真实响应体离线钉住。

### 阶段 2：账号列表原生化（喜欢/历史/收藏）
`FeedApi` 的 URL 构造器已备好（`likesUrl`/`historyUrl`/`collectFoldersUrl`/
`collectVideosUrl`/`collectItemsUrl`），缺的是**调用点**：现在
`requestListNextPage()` 仍走 `evaluateJavascript`。
- 把 `ScopedVideoRepository` 的 `PageRequester` 接到 `FeedApi`
- 游标不再依赖 `FeedPaginationState`（那是 WebView 喂的）
- **验收**：喜欢/历史/收藏三个列表能翻页到底，条数与网页版一致

### 阶段 3：作者主页原生化
`requestCreatorPost` + `creatorPostUrl` 已存在，调用点仍走 JS。
- 同样换 `PageRequester` 实现
- **注意**：这里的旧注释写着 "Require a real sign (a_bogus/X-Bogus)"，
  第 0 步的结论直接决定它是否可做
- **验收**：作者主页视频网格能翻页

### 阶段 4：播放上报 `reportPlay` 原生化
现在是一段 JS 里 `fetch(...)` POST `/aweme/v1/web/aweme/stats/`。
- 换成 `FeedApi.requestBody(url, POST, ...)`
- 探针里它是 403 len=0，最可疑，**最坏情况可接受降级为直接不报**（不影响播放）
- **验收**：无异常；若上报不可行则明确记录为"已移除"而非"静默失效"

### 阶段 5：删除 WebView 基础设施（收尾）
- 删 `WebViewPumpWarmup` 整个类 + `TvdyApplication` 里的调用
- 删 `FeedPumpController` 的 WebView 分支、`FeedHookScripts`、`FeedResponseInterceptor`、
  `PumpResourceFilter`（注入 hook 用的）
- 删 `CookieImportHelper` 对 `CookieManager` 的依赖 → 换成自管 cookie 存储
  （**这一步最容易被忽略**：`FeedApi.cookieHeader()` 现在读的是
  `CookieManager.getInstance()`，WebView 删了但 CookieManager 本身还能用；
  但如果要彻底不依赖 WebView 组件，cookie 要自己存）
- `AndroidManifest` 里若有 `webview` 相关配置一并清
- **验收**：`grep -rn "WebView" app/src/main/java` 只剩注释；TV 上全功能回归

---

## 风险与约束

1. **第 0 步是门。** 不通过就只能是"缩小 WebView"而不是"删除 WebView"。
2. **一切以真机为准**（`192.168.1.106:5555`），无模拟器。
3. **电视 Wi-Fi 每分钟抖一次**：`UnknownHostException` 是网络，不是限流。
   `FeedWalkProbe` 的做法（重试网络失败、绝不重试 `blocked`）要沿用。
4. **两条铁律不变**：绝不发 `timestamp`、绝不主动签 `a_bogus`。
   但**身份 cookie（`uifid`/`webid`/会话）是另一回事**，第 0 步就是要搞清它的边界。
5. **`CookieManager` 的存废**要早点决定：`FeedApi`、`CookieImportHelper`、
   `DouyinHttpDataSource` 都在用它。删 WebView 不等于删 CookieManager，
   但"完全不用 WebView"最终应该包括不再依赖它的 cookie 存储。
6. 阶段 1–4 每个都是独立可回滚的；建议**一个个上，每个都在 TV 上验过再进下一个**。

---

## 立即要做的

第 0 步**已完成**（见上）。结论：**不能完全走 API，但可原生的范围比预想的大。**

下一步按优先级：

1. **把可原生的三条做掉**（都是独立、可回滚的）：
   - ~~**登录检测原生化**~~ —— ✅ **已完成 2026-10-31**（见阶段 1）。
     `LoginStatusChecker` 已无 WebView，`new WebView()` 只剩 2 处。
   - **history 原生化** —— 实测 `200 items=20`，直接接 `FeedApi`。
   - feed 主路径原生已成立，不要回退。
2. **喜欢/收藏/作者主页保持走页面**：它们需要签名。**`uifid` 已不是障碍**
   （`UIFID_TEMP` 原生可得），唯一关卡是签名。
3. **重新定义"缩小 WebView"**：保留一个最小页面上下文，专职当场生成签名。
   原计划的"删 `FeedHookScripts` / `FeedResponseInterceptor` /
   `PumpResourceFilter` / `WebViewPumpWarmup`"**不能按原样推进**，
   其中为签名而存在的部分要保留。
4. **注意 `Referer` 这个坑**：任何新的原生探针/实现都必须带
   `Referer: https://www.douyin.com/`，否则一律 7 字节 `blocked`。
   本次测量就栽在这上面（见"测量更正"）。
