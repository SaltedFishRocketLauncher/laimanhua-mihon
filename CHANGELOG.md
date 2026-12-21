# 变更记录

## 1.4.78

- 移除 1.4.76 引入但从未生效的列表页缓存：`fetchHtml()` 只有详情页（`fetchMangaDetails`）与章节页（`fetchChapterList`）两个调用点，搜索、榜单、最新都由各自的 `*Parse(response)` 直接读响应，所以 `LIST_CACHE_*`、`listCache`、`isListPage()`、`CATEGORY_PAGE_RE` 全是死代码。1.4.76 的缓存实际只覆盖详情页与章节页。
- 随之删除回归里的三条列表页判定用例，`locks are reclaimed` 的阈值改回 `HTML_CACHE_MAX * 2`，用例总数 45 → 42。

## 1.4.76

- 详情页与章节页按站点声明的 `Cache-Control: private, max-age=14400` 缓存 4 小时，重复打开同一作品不再重新下载整页（实测详情页未压缩 250KB、Brotli 压缩后 33KB，TTFB 0.5~1.2s）。**注意**：本版同时误加了列表页缓存，但列表页并不经过 `fetchHtml`，那段代码从未执行，已在 1.4.78 移除；榜单页、最新页、搜索页本版并未缓存。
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
