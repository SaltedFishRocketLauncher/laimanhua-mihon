# 变更记录

## 1.4.85

- **移除全部代理/VPN 干预，回归最初设计**：插件不再设置 `.proxy(Proxy.NO_PROXY)`，`DirectNetworkInterceptor`、`DirectNetworkRouter`、`DirectNetworkDns`、`DirectRoute` 整套直连逻辑（约 280 行）一并删除，`android.content.Context` / `ConnectivityManager` / `NetworkCapabilities` / `Build` 相关 import 与反射取 Context 的代码同步移除。图源客户端的代理行为现在完全跟随 Mihon 与系统设置。
- **删除「VPN 下直连失败就报错」**：1.4.72 引入、同日被改成的「找不到非 VPN 底层网络就抛 `VPN 下无法建立直连：当前站点仅支持国内直连`、不回退代理链路」已移除。该设计基于一个**未被验证的假设**——「本站仅支持国内直连」。实测（2026-12-24）海外出口 188.253.5.109 访问站点首页返回 HTTP 200、耗时 0.67s，假设不成立。
- **代理反而更快**：同一站点首页直连/代理交替测 5 组，直连 3.35 / 3.32 / 1.43 / 3.27 / 3.38s，代理 0.73 / 0.70 / 0.69 / 0.66 / 0.76s；详情页代理 0.79 / 0.50 / 0.58 / 0.56s，直连 1.10 / 2.23 / 1.13 / 0.68s。原先强制绕开代理，等于把最快的那条路主动关掉。
- **保留的部分**：`ipv4FirstDns`（IPv4 优先，防移动网络 IPv6 路由不通长时间转圈）、`RefererInterceptor`、`RetryInterceptor`（含 1.4.84 的冷启动放宽与耗时明细）、`ImageHostFallbackInterceptor`、连接池/并发/心跳设置全部不变。
- 回归 63 → 62 项：删除「client bypasses http proxy by default」「direct route falls back when unavailable」「VPN without underlying direct network fails without proxy fallback」「direct client eviction uses last-used order」四条针对已删代码的用例，新增「client does not override proxy settings」「client keeps referer and retry interceptors」「source keeps no leftover direct-network plumbing」三条。两条新用例做过变异验证：把 `Proxy.NO_PROXY` 加回去后「不覆盖代理设置」与「无残留直连代码」同时失败；删掉 `RetryInterceptor` 后「拦截器保留」失败；还原后回到 62/62。

## 1.4.84

- **冷启动首次请求放宽超时**：装好插件后第一次打开（或进程被系统回收后重新进入）要额外付 DNS 解析、TLS 握手、VPN/直连探测的代价，热路径的 `connectTimeout(10s)` / `readTimeout(20s)` 在冷启动时会擦边失败，叠加 `RetryInterceptor` 的一次超时重试后，用户看到的是「等 40 秒然后报超时」。现由 `RetryInterceptor` 用 `chain.withConnectTimeout` / `withReadTimeout` 只对**进程内第一次页面 GET** 放宽到 30 秒，之后立刻回到正常口径，不拖慢日常使用。
- **直连探测冷却由 60 秒缩短到 15 秒**：`DirectNetworkRouter` 反射取不到 Context 时原先冷却整一分钟。首次探测一旦失败，接下来一分钟内所有请求都判定为「无直连可用」，退回默认链路——而本站只支持国内直连，VPN 环境下默认链路本身就慢/不通，表现为「第一次进去超时或极慢，第二次才正常」。15 秒足够避开每请求白扫，又不至于卡死。
- **超时异常带上真实耗时证据**：此前超时只报「已重试一次」，无法判断时间花在哪一段。现在 `RetryInterceptor` 记录最近 6 次页面请求的「路径 + 毫秒 + 冷启动/热 + 结果」，并在超时异常的 message 里拼出「耗时明细：…」。选择写进异常消息而不是 `android.util.Log`，是因为用户拿不到 logcat、报告「第一次很慢」时只能凭感觉，而异常消息会被 Mihon 直接显示在界面上，截图即可作为证据。记录上限 6 条，不会无界增长。
- 回归 60 → 63 项：新增「冷启动首次请求放宽 connect 超时」「放宽只作用于第一次请求」「超时异常携带耗时明细」。三条均做过变异验证——分别改成 `if (false)`、去掉放宽分支、把耗时明细替换成空串后对应用例失败，恢复后回到 63/63，确保用例真的覆盖新代码而非空转。
- **实测说明（避免把猜测当结论）**：本机对 `https://www.laimanhua88.com/kanmanhua/zaixian_hit.html` 反复测量，稳定态耗时 0.6–1.8s（DNS 0.015s、TCP 0.19–0.24s、TLS 0.38–0.49s、TTFB 0.58–1.52s），直连与走代理两条路径结果一致。会话开头出现过两次 52s / 60s（撞超时上限）的离群值，之后无法复现。因此本版改动属于**针对已确认的两处结构性问题的加固**（超时口径过紧、冷却期过长），不能宣称已定位并消除那两次离群延迟；若升级后仍偶发，需要带日志的 APK 抓一次真实冷启动时间线再定位。

## 1.4.83

- **修复 Referer 查表永远落空（1.4.79 的修复实际没生效）**：`RefererInterceptor` 查表用的是 `req.url.encodedPath`（已 percent-encode），而 `rememberReferers` 登记的是 picTree 里的原始路径。真实图片路径含中文（如 `/mh160tuku/d/斗破苍穹_11105/番外05焚决_80058896/0001.jpg`），两者永远不相等，于是查表一律 miss、静默回退到 `lastChapterUrl`——批量下载时前一章的图片仍会被后一章的 Referer 覆盖，正是 1.4.79 要修的那个 415。现对每个路径同时登记原始键与编码键，`imageRefererFor` 两个方向都认。
- **Referer 映射表改为按章淘汰**：原先超 2400 条整体 `clear()`，清空瞬间在途下载的旧章节全部 miss，而 `lastChapterUrl` 已被新章节覆盖，等于把串章 bug 重新引回来。现按章分组记录，超限时淘汰最久未登记的那几章（同时限制 20 章），并只摘「已无任何存活章节持有」的键，避免同一路径被相邻章节重复登记时误删活映射。
- **图片不再叠加第二层 HTTP 重试**：`ImageHostFallbackInterceptor` 本身就会在 3 台 CDN 间换主机重试，`RetryInterceptor` 再对图片 5xx 退避一次，单张图片最坏 6 个请求，既慢又容易被 CDN 限流。图片失败改由上层 Coil 统一处理，图片一律不做 HTTP 重试。
- **图片主机缓存改为原子对**：原先 `cachedImageHost` / `cachedImageHostAt` 是两个独立 `@Volatile`，读者可能拿到「新主机+旧时间」而多探一次，或「旧主机+新时间」而在 10 分钟内一直沿用一台已失效的 CDN；`preferredHost()` 还只看主机不看时间，过期后仍优先死主机。现合并为 `AtomicReference<ImageHostChoice>`，TTL 校验放进 `preferredImageHost()`，探测过程加锁串行化，避免并发开章互相覆盖探测结果。
- **直连链路三处修正**：①`contextResolved` 原先无论反射成功与否都置 true，首次失败后直连能力永久失效、只能重启进程，现改为只有真正拿到 Context 才置位，失败则 60 秒冷却后重试；②直连是独立的 `Call` 对象，Mihon 取消下载取消不到它，现执行前检查取消状态，并给直连 client 设 `callTimeout(30s)` 兜底；③直连 client 由 `baseClient.newBuilder()` 继承来会带上 30 秒心跳，直连池最多 4 个 × 8 条连接全在心跳等于移动网络持续射频唤醒，现显式关闭。
- **直连 client 淘汰顺序修正**：原先先摘 `clientLastUsed` 再摘 `clients`，两条语句之间若有 `touch()` 会把已淘汰的键写回，留下「有记录、无 client」的僵尸键，下次淘汰选中它时 `clients.remove` 返回 null、容量没降。现先摘 `clients`，且把 `evictAll()` 移到锁外执行（关 socket 可能阻塞 I/O）。
- **错误页按 UTF-8 解码**：Cloudflare 挑战页、WAF 拒绝页、CDN 5xx 都是 UTF-8 且大多不带 charset 声明，按默认 GB18030 解会把中文全解成乱码、只剩 ASCII 标记能匹配，识别容易漏判。非 2xx 响应现优先尝试 UTF-8。
- 回归 56 → 60 项：新增原始路径查表、按章淘汰（25 章 × 100 页跨过两个上限，验证最近章节仍在、最旧章节已被淘汰）、图片 5xx 不重试、错误页 UTF-8 解码。新增用例均做过变异验证（把修复回退成旧写法，确认对应用例会失败），确保不是空转。

## 1.4.82

- **章节兜底正则加分类 slug 排除**：外壳选择器失效时走正则兜底，原先只靠「末段数字 >= 100」区分章节与分类分页（`/kanmanhua/rexue/1.html`）。分类页码一旦上到三位数就会把分类页收成章节。现按 `CATEGORY_SLUGS` 精确排除已知分类 slug，两道闸并存。
- **榜单条目解析抽成公共函数**：热门页（合并 15 个榜单）与风云榜（取指定榜单）此前各写一份 `li a.vtip` 解析，改一处漏一处的风险高。现统一走 `parseRankItems(block)`，并顺手跳过 `href` 为空的条目。
- **直连 client 淘汰改为按最后使用顺序**：`DirectNetworkRouter` 原本用 `clients.keys.firstOrNull { it != direct }` 淘汰，而 `ConcurrentHashMap` 的迭代顺序既不保证插入序也不保证访问序——等于随机丢掉一个连接池，正在下载的章节会被顺手清掉。现记录每个 client 的最后使用序号，淘汰最久未用的那个。
- 回归 51 → 55 项：新增分类 slug 排除（用例特意用 >= 100 的页码，否则会被 ID 阈值顺便兜住，测不出 slug 逻辑）、榜单公共解析（空 href 跳过）、跨榜去重、client 淘汰顺序。
- 版本号说明：versionCode 取自 `git rev-list --count HEAD`。第 80 个提交（3d73f58，即上述三处修复）的 CI 在回归步骤失败——新增的 LRU 结构用例依赖 `-Dlmh.src` 参数，而该参数只加在 `run.ps1`、CI 走的是 `run.sh`。第 81 个提交（d1c6c30）改为用例自行解析源码路径后 CI 通过，发布 1.4.81。本版 1.4.82 仅含本条 CHANGELOG 订正，插件代码与 1.4.81 完全相同。

## 1.4.79

- **修复下拉刷新看不到新章节**：详情页与章节列表共用同一个 URL，而 1.4.78 给详情页设了 4 小时缓存，导致手动刷新（走 `fetchMangaDetails` / `fetchChapterList`）在 4 小时内一律读到旧页面。现按页面是否可变分档：详情页 30 秒（只够合并 Mihon 并发拉详情+章节那一下），章节页 4 小时（图片清单发布后固定，重看同一章不必重新下载）。
- **修复批量下载时图片 Referer 串章**：原先用一个 `@Volatile chapterReferer` 记录当前章节，多章并发解析时后一章会覆盖前一章，导致前一章的图片全部 415。改为按图片路径登记所属章节（`imageReferers`），路径查不到时回退到最近打开的章节；映射表上限 2400 条（约 60 章 × 40 页），超限整体清空重建。
- **修复选中榜单与显示内容不符**：`parseRankBlock` 原先用 `coerceIn(0, blocks.size-1)` 兜底，站点删榜后用户选「日排行」会静默拿到别的榜。现在索引越界直接抛 `SiteChangedException` 并说明下拉第几项、页面只有几组。
- **搜索分页正则改用原始字符串**：`$` 在普通 Kotlin 字符串里是模板前缀，原先靠「`$` 后不是合法标识符」的编译器容错才碰巧正确，现改为 `PAGE_PARAM_RE` 原始字符串写法。
- **详情页字段取值先精确匹配**：站点把冒号写进 `<em>`（`<em>原著作者：</em>`），原先 `contains` 匹配会让「作者」抢走「原著作者」的值。改为先剥尾部冒号再精确匹配，无果才退回包含匹配；值本身也剥掉两端的冒号。
- 图床探测由 HEAD 改为 GET：部分 CDN 对 HEAD 返回 405/403，会把可用主机误判为不可用。已记住可用主机时直接返回，不发任何探测请求。
- 回归 42 → 51 项：新增详情/章节/分类三档 TTL、Referer 按路径归属与回退、映射表有界、榜单越界报错、info 标签精确匹配。

## 1.4.78

- 移除 1.4.76 引入但从未生效的列表页缓存：`fetchHtml()` 只有详情页（`fetchMangaDetails`）与章节页（`fetchChapterList`）两个调用点，搜索、榜单、最新都由各自的 `*Parse(response)` 直接读响应，所以 `LIST_CACHE_*`、`listCache`、`isListPage()`、`CATEGORY_PAGE_RE` 全是死代码。1.4.76 的缓存实际只覆盖详情页与章节页。
- 随之删除回归里的三条列表页判定用例，`locks are reclaimed` 的阈值改回 `HTML_CACHE_MAX * 2`，用例总数 45 → 42。
- **⚠️ 本版存在刷新缺陷（已在 1.4.79 修复）**：把详情页与章节页的 TTL 一律设为 4 小时，而 Mihon 的下拉刷新走的正是这两个方法，导致 4 小时内刷新拿不到新章节。请升级到 1.4.79。

## 1.4.76

- 详情页与章节页引入单飞缓存，**TTL 为 30 秒**（只覆盖「并发拉详情+章节」这一轮，实测详情页未压缩 250KB、Brotli 压缩后 33KB）。**注意**：本版同时误加了列表页缓存，但列表页并不经过 `fetchHtml`，那段代码从未执行，已在 1.4.78 移除；榜单页、最新页、搜索页本版并未缓存。
- 缓存按写入时间淘汰，同时限制条目数与总字节，避免详情页大页面吃光内存。
- 修复单飞锁对象随访问 URL 无限增长的内存泄漏（每打开一个新页面就留一个锁对象，从不回收）。
- 修复 `tools/regression/run.ps1` 编译器 classpath 缺 `annotations-13.0.jar` 导致 Kotlin 后端在 IR lowering 阶段崩溃（`NoClassDefFoundError: org/jetbrains/annotations/NotNull`）。
- 回归扩到 45 项：新增按条目与按字节淘汰、锁回收等用例。

## 1.4.77

- 升级 `.github/workflows/publish.yml` 里已弃用的 Actions：`checkout` v4→v7、`setup-java` v4→v6、`setup-python` v5→v7、`cache` v4→v6、`upload-artifact` v4→v7。升级后 CI 日志里的 `Cache service responded with 400`、`Our services aren't available right now` 与弃用告警全部消失。
- `gradle/actions/setup-gradle` 停在 v5：v6 把缓存功能拆成专有商业组件 `gradle-actions-caching`（不再 MIT，升级即接受 Gradle Terms of Use），与本仓库许可不匹配。

## 1.4.75

- 修复新版站点搜索 HTTP 404：旧字母页 `/kanmanhua/{字母}.html` 已失效，改用实测可用的 `/statics/search.aspx?key=…&page=…`。
- 解析新版 UTF-8 搜索结果及 `NewPages` 分页，支持标题中间词，不再依赖首字拼音或批量抓字母页。
- CI 搜索页哨兵改为检查实际搜索入口；以“一人”两页、“斗罗大陆”和无结果页为样本，38 项 JVM 回归通过。
- 补 MIT 许可证、贡献指南、Issue 模板与站点改版排查手册。
- 新增 Windows 回归入口 `tools/regression/run.ps1`，与 `run.sh` 共用缓存目录，无需 bash/cygpath。

## 1.4.74

- 热门、最新、搜索等站点页面 GET 遇到瞬时 `SocketTimeoutException` 时限重试一次；持续超时改为明确提示直连不可用及请求地址。
- 图片请求、图床 HEAD 探测不增加超时重试，避免放大故障时的负载；新增页面瞬时成功、持续失败、图片不重试及 VPN 不回退的回归测试，共 37 项。

## 1.4.73

- 修复搜索超时：撤掉 1.4.72 的跨字母 25 页并发回退，只查关键词首字对应的单个字母索引页并在本地匹配标题；无命中直接返回空。
- VPN 下无法建立非 VPN 底层直连时不再回退默认链路，改为抛出明确错误提示（关闭 VPN 或允许 Mihon 绕过 VPN）。
- 回归更新为 33 项：覆盖“一人”定位 y 字母页、首字母页命中与无匹配快速返回。

## 1.4.72

- CI 站点结构哨兵在源站超时/无响应时按设计跳过校验，不再因 `/tmp/site.html` 不存在而中断构建。
- 图源默认直连：插件客户端绕过系统/应用层 HTTP(S) 代理。
- VPN 环境下优先尝试绑定非 VPN 底层网络，并使用该网络的 Socket/DNS 发送请求；底层网络不可用时自动回退，不影响原有加载。
- 修复与 extensions-lib 内置 Context 占位类的编译冲突：Context 方法改为运行时反射调用。
- 修复搜索在首字母页未命中时直接显示无结果：Mihon 不会沿空页自动翻页，现改为插件内单次响应完成跨字母聚合。
- 字母索引页按字母缓存 30 分钟；首字母页未命中时并行补查其余字母，命中后全部随第一页返回。
- 新增默认直连、回退路径及跨字母搜索的 JVM 回归，共 33 项。

## 1.4.69

- 修复图片主机切换未关闭旧响应导致的 `IllegalStateException`。
- 图片请求的 Referer 改为当前章节 URL，修复 7ffr/wwx 图床全站 HTTP 415。
- 图片主机切换支持 HTTP 415；页面请求补 `Accept`。
- 章节图片解析兼容 `qTcms_S_m_murl_e1`，并增加 `/mh160tuku/` 路径/Base64 兜底。

## 1.4.68

- 兼容站点新阅读页：从 `qTcms_S_m_murl_e` 解码图片列表，旧 `picTree` 保留。

## 1.4.67

- 兼容站点新的 UTF-8 详情模板（无 OG 标签），自动识别编码并从 DOM 回退解析。
- 新模板封面从 `div.info_cover` 读取。
- 请求优先使用 IPv4，缓解国内移动网络 IPv6 超时。
- 超时错误提示更明确。

## 1.4.66

- 错误分类：Cloudflare 挑战、站点 5xx、结构改版分开提示。
- 图片主机失败自动切换，减少缺图。
- 详情作者/分类规范化；章节去重与章节号解析。
- CI 增加详情、最新、字母索引、榜单四类站点哨兵。
- 30 项 JVM 回归入库，失败时阻断构建。

## 1.4.65

- 更换插件图标为极简青色设计。
