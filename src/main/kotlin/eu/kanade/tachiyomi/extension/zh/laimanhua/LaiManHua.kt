package eu.kanade.tachiyomi.extension.zh.laimanhua

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.util.Base64
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.source.SourceFactory
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.Headers
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import rx.Observable
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.Charset
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class LaiManHuaFactory : SourceFactory {
    override fun createSources() = listOf(LaiManHua())
}

/** Cloudflare 挑战：与网络错误、站点改版分开，便于用户判断该换网络还是等修复。 */
class CloudflareChallengeException(url: String) :
    Exception("Cloudflare 拦截：请切换网络或稍后重试（$url）")

/** 站点 5xx：通常可稍后重试，不必改代码。 */
class SiteUnavailableException(code: Int, url: String) :
    Exception("站点暂时不可用（HTTP $code），请稍后重试（$url）")

/** 页面结构变化：选择器或字段缺失，需要适配。 */
class SiteChangedException(detail: String, url: String) :
    Exception("站点结构可能已改版：$detail（$url）")

/**
 * 基于 HttpSource：站点响应头无 charset（实际 GB18030），
 * ParsedHttpSource 会按 UTF-8 解析导致中文全乱码，故接管全部解析。
 */
class LaiManHua : HttpSource() {

    override val name = "来漫画"
    override val baseUrl = "https://www.laimanhua88.com"
    override val lang = "zh"
    override val supportsLatest = true

    /** 站点主机名，由 [baseUrl] 派生，供拦截器区分「站点请求」与「CDN 请求」。 */
    private val siteHost: String = baseUrl.substringAfter("://").substringBefore("/")

    /** 站点 Referer，由 [baseUrl] 派生，避免站点换域名后图片 CDN 全部 403。 */
    private val siteReferer: String = "$baseUrl/"

    /**
     * 新模板的部分图床（mhpic7ffr / mhpicwwx）只接受章节页 Referer；
     * 用站点根 Referer 会返回 415。pageListParse 时更新为当前章节 URL。
     */
    @Volatile
    private var chapterReferer: String = siteReferer

    /**
     * 国内部分移动网络到 Cloudflare 的 IPv6 路由不通。OkHttp 默认按 DNS 顺序尝试，
     * 可能先逐个连 IPv6，等连接超时才回落 IPv4，表现为长时间转圈后 SocketTimeout。
     * 把 IPv4 排到前面；若网络只有 IPv6，列表顺序不变，仍会尝试 IPv6。
     */
    private val ipv4FirstDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> =
            Dns.SYSTEM.lookup(hostname).sortedBy { if (it is Inet4Address) 0 else 1 }
    }

    /**
     * 基础客户端：扩展的全部页面、章节和图片/下载请求都经由它发出。
     * `.proxy(Proxy.NO_PROXY)` 让插件默认绕过系统/应用层 HTTP(S) 代理。
     * VPN/TUN 代理不受 Proxy.NO_PROXY 影响，由 [DirectNetworkInterceptor] 尝试走底层直连网络。
     */
    private val baseClient: OkHttpClient = super.client.newBuilder()
        .dns(ipv4FirstDns)
        .proxy(Proxy.NO_PROXY)
        .addInterceptor(
            RefererInterceptor(
                siteHost,
                siteReferer,
                IMAGE_HOSTS.map { it.toHttpUrl().host }.toSet(),
            ) { chapterReferer },
        )
        .addInterceptor(RetryInterceptor(siteHost))
        // 图片主机失败切换：某台 CDN 缺图/限流时自动换下一台，成功后记住可用主机。
        .addInterceptor(
            ImageHostFallbackInterceptor(
                IMAGE_HOSTS,
                { cachedImageHost },
            ) { host ->
                cachedImageHost = host
                cachedImageHostAt = System.currentTimeMillis()
            },
        )
        // 显式超时：源站 TTFB 实测可达 10s，默认 readTimeout 10s 会擦边失败；
        // 代理环境下握手更慢，留出余量但不要无限等待。
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        // 单页传输极快（实测 200KB 仅 0.08s，吞吐 1500-2500 KB/s），
        // 耗时几乎全在建连。故放宽单主机并发，让建连等待重叠：
        // 实测 8 页并发从 1.31s 降到 0.57s。
        // 三个图片主机分散在 Cloudflare 两个 IP，连续 5 轮 40 次请求零失败，未触发限流。
        .dispatcher(Dispatcher().apply { maxRequestsPerHost = 8 })
        // 建连是最大单项开销（TCP 1.21s + TLS 0.21s），让连接活得更久更少重建。
        // 默认仅 5 个空闲连接 / 5 分钟，不足以覆盖一本漫画的连续翻页。
        .connectionPool(ConnectionPool(8, 5, TimeUnit.MINUTES))
        // 代理常静默掐断空闲连接，导致「以为在复用，其实要重连」。
        // 30s 心跳保持连接活性，避免为已死连接付二次握手代价。
        .pingInterval(30, TimeUnit.SECONDS)
        .build()

    /**
     * 对外的图源客户端：在基础客户端最后加一层直连网络路由。
     * 放在最后是因为它只负责传输层，Referer/重试/图片主机切换仍由外层拦截器处理；
     * 不是 VPN 场景或无法绑定底层网络时，直接走原链路，不改变既有行为。
     */
    override val client: OkHttpClient = baseClient.newBuilder()
        .addInterceptor(DirectNetworkInterceptor(baseClient))
        .build()

    private val gb18030: Charset = Charset.forName("GB18030")

    private val ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
        "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Safari/537.36"

    /**
     * 沿用 Mihon 官方扩展点覆写默认请求头，而非另建一套并行 headers。
     *
     * 官方 `headers` 是 `by lazy { headersBuilder().build() }`，覆写后所有请求
     * 默认带上站点 Referer 与 UA，调用处不必逐个显式传参——少一处漏传就少一次
     * 静默 403。
     *
     * 注意必须用 set 而非 add：super 里已有一个默认 User-Agent，用 add 会变成
     * 两个 User-Agent 头，部分 WAF/CDN 会视为异常请求直接返回 400。
     */
    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("Referer", siteReferer)
        .set("User-Agent", ua)
        // 个别章节页/图片端点对缺失 Accept 返回 415；补一个浏览器常见值。
        .set(
            "Accept",
            "text/html,application/xhtml+xml,application/xml;q=0.9," +
                "image/avif,image/webp,*/*;q=0.8",
        )

    // ------------------------------------------------------------ 解码

    private fun parseBody(response: Response): Document =
        Jsoup.parse(readHtml(response), response.request.url.toString())

    private fun readHtml(response: Response): String {
        val url = response.request.url.toString()
        val bytes = response.body?.bytes() ?: ByteArray(0)
        val body = decodeBody(bytes, response)
        if (!response.isSuccessful) {
            when {
                response.code == 403 && isCloudflareChallenge(body, response) ->
                    throw CloudflareChallengeException(url)
                response.code == 403 ->
                    throw Exception("站点拒绝访问（HTTP 403，非 Cloudflare 挑战）：$url")
                response.code == 404 ->
                    throw Exception("页面不存在（HTTP 404）：$url")
                response.code == 429 ->
                    throw Exception("请求过于频繁（HTTP 429），请稍后重试：$url")
                response.code >= 500 ->
                    throw SiteUnavailableException(response.code, url)
                else ->
                    throw Exception("HTTP ${response.code}：$url")
            }
        }
        if (body.isBlank()) throw SiteChangedException("响应为空", url)
        // 200 也可能是 CF 挑战页。只认最明确的标记，避免把正常页里的
        // challenge-platform 脚本（Cloudflare Bot Management 会注入）误判。
        if (body.contains("<title>Just a moment") ||
            response.header("cf-mitigated")?.equals("challenge", true) == true
        ) {
            throw CloudflareChallengeException(url)
        }
        return body
    }

    /**
     * 站点同时存在两套模板：旧页 GB18030 且无 charset 响应头，新页 UTF-8 且
     * 响应头/meta 明确声明。按响应头 -> meta -> GB18030 的顺序识别；
     * 若头声明 UTF-8 但正文是 GB18030（会出现替换符），回退 GB18030。
     */
    private fun decodeBody(bytes: ByteArray, response: Response): String {
        val charset = detectCharset(bytes, response)
        val text = bytes.toString(charset)
        if (charset != gb18030 && text.indexOf('\uFFFD') >= 0) {
            return bytes.toString(gb18030)
        }
        return text
    }

    private fun detectCharset(bytes: ByteArray, response: Response): Charset {
        charsetFrom(response.header("Content-Type").orEmpty())?.let { return it }
        val sniff = bytes.copyOfRange(0, minOf(bytes.size, 2048)).toString(Charsets.ISO_8859_1)
        charsetFrom(sniff)?.let { return it }
        return gb18030
    }

    private fun charsetFrom(text: String): Charset? {
        val name = Regex("charset\\s*=\\s*[\"']?([A-Za-z0-9_\\-]+)", RegexOption.IGNORE_CASE)
            .find(text)?.groupValues?.get(1) ?: return null
        return runCatching { Charset.forName(name) }.getOrNull()?.let {
            // GB2312/GBK 都是 GB18030 的子集；统一用超集解码。
            if (it.name().startsWith("GB", ignoreCase = true)) gb18030 else it
        }
    }

    private fun isCloudflareChallenge(body: String, response: Response): Boolean =
        body.contains("Just a moment") ||
            body.contains("cf-challenge") ||
            body.contains("challenge-platform") ||
            response.header("cf-mitigated")?.equals("challenge", true) == true

    // ------------------------------------------------------- 详情

    override fun mangaDetailsRequest(manga: SManga): Request =
        GET(baseUrl + manga.url, headers)

    override fun fetchMangaDetails(manga: SManga): Observable<SManga> = Observable.fromCallable {
        val url = baseUrl + manga.url
        parseDetails(Jsoup.parse(fetchHtml(url), url), url).apply { initialized = true }
    }

    override fun mangaDetailsParse(response: Response): SManga =
        parseDetails(parseBody(response), response.request.url.toString())

    private fun parseDetails(document: Document, url: String): SManga {
        fun meta(p: String): String =
            document.selectFirst("meta[property=\"$p\"]")?.attr("content")?.trim().orEmpty()
        fun info(label: String): String = extractInfoValue(document, label)

        // 旧模板有 og:title/og:novel:*；新模板只有 h1 + div.info，必须回退。
        val domTitle = document.selectFirst("h1")?.text()?.trim()
            ?: document.title().substringBefore("漫画,").trim()
        val parsedTitle = meta("og:title").ifBlank { domTitle }
        if (parsedTitle.isBlank()) {
            throw SiteChangedException("详情页缺少标题", url)
        }
        val rawStatus = meta("og:novel:status").ifBlank { info("连载状态") }
        val authorValue = meta("og:novel:author")
            .ifBlank { info("原著作者") }
            .ifBlank { info("作者") }
        val genreValue = meta("og:novel:category")
            .ifBlank { info("剧情类别") }
            .ifBlank { info("类别") }
        val updateTimeRaw = meta("og:novel:update_time").ifBlank { info("更新时间") }
        // 保留 @!180x240：与列表页封面 URL 完全一致，Coil 可直接命中磁盘缓存；
        // 去掉后缀会变成另一张原图 URL（约 90-150KB），等于重复下载。
        val thumb = meta("og:image").ifBlank {
            // 新模板封面在 div.info_cover > p.cover > img.pic，不在 div.info 内。
            document.selectFirst("div.info_cover img.pic")?.attr("src")
                ?: document.selectFirst("div.info_cover img")?.attr("src")
                ?: document.selectFirst("p.cover img.pic")?.attr("src")
                ?: ""
        }
        val desc = meta("og:description").ifBlank {
            document.selectFirst("meta[name=description]")?.attr("content").orEmpty()
        }.trim()

        return SManga.create().apply {
            title = parsedTitle
            author = normalizeList(authorValue)
            thumbnail_url = normalizeThumb(thumb)
            genre = normalizeList(genreValue)
            status = when {
                rawStatus.contains("完结") || rawStatus.contains("完本") -> SManga.COMPLETED
                rawStatus.contains("连载") || rawStatus.contains("未完") -> SManga.ONGOING
                else -> SManga.UNKNOWN
            }
            description = buildString {
                append(desc)
                val joinTime = normalizeTime(info("加入时间"))
                val updateTime = normalizeTime(updateTimeRaw)
                if (joinTime.isNotEmpty() || updateTime.isNotEmpty()) {
                    if (desc.isNotEmpty()) append("\n")
                    if (updateTime.isNotEmpty()) append("\n更新时间：$updateTime")
                    if (joinTime.isNotEmpty()) append("\n加入时间：$joinTime")
                }
            }
            initialized = true
        }
    }

    /** 从 .info 块按 <em> 标签文本提取对应值（如「加入时间」） */
    private fun extractInfoValue(document: Document, label: String): String {
        val info = document.selectFirst("div.info") ?: return ""
        for (p in info.select("p")) {
            val em = p.selectFirst("em") ?: continue
            if (em.text().contains(label)) {
                // 去掉 em 标签本身，剩下的文本即为值
                val clone = p.clone()
                clone.select("em").remove()
                return clone.text().trim()
            }
        }
        return ""
    }

    // ------------------------------------------------------- 章节

    override fun chapterListRequest(manga: SManga): Request =
        GET(baseUrl + manga.url, headers)

    /**
     * Mihon 的 getMangaUpdate 会并发拉取详情与章节列表，而两者是同一个 URL。
     * fetchHtml 按 URL 做单飞 + 30s 短缓存，两个并发调用只下载一次，避免 2 倍流量互抢。
     */
    override fun fetchChapterList(manga: SManga): Observable<List<SChapter>> = Observable.fromCallable {
        val url = baseUrl + manga.url
        parseChapters(Jsoup.parse(fetchHtml(url), url), url)
    }

    override fun chapterListParse(response: Response): List<SChapter> =
        parseChapters(parseBody(response), response.request.url.toString())

    private fun parseChapters(document: Document, url: String): List<SChapter> {
        val anchors = document.select("div.plist li > a[href]").ifEmpty {
            document.select("#chapterList li a")
        }

        if (anchors.isNotEmpty()) {
            val seenUrls = LinkedHashSet<String>()
            val seenTitles = LinkedHashSet<String>()
            val parsed = ArrayList<SChapter>(anchors.size)
            for (a in anchors) {
                val chapter = SChapter.create()
                chapter.name = a.text().trim().ifEmpty { a.attr("title").trim() }
                // 必须存相对路径：HttpSource.getChapterUrl() 会做 baseUrl + url
                chapter.url = stripDomain(a.attr("href"))
                if (chapter.url.isBlank()) continue
                // 站点偶发重复上架同一章（实测同一标题+同一 URL 出现两次），只保留第一条。
                if (!seenUrls.add(chapter.url)) continue
                val number = parseChapterNumber(chapter.name)
                // 只对能解析出章节号的同名条目去重；「番外」这类同名不同章要保留。
                if (number >= 0 && chapter.name.isNotBlank() && !seenTitles.add(chapter.name)) {
                    continue
                }
                chapter.chapter_number = number
                parsed.add(chapter)
            }
            if (parsed.isNotEmpty()) return parsed
        }

        // 选择器兜底：若站点改了模板外壳（列表容器类名/ID 变化），改用正则从 HTML 直接
        // 提取章节链接。要求路径形如 /kanmanhua/{slug}/{数字}.html，其中末段必须是纯数字，
        // 以此排除分类分页（如 /kanmanhua/rexue/1.html，末段也是数字但分类名是已知的
        // zaixian_* / 分类拼音，不会同时满足「未知 slug + 数字章号」），
        // 避免误收导航链接。
        val html = document.outerHtml()
        val regex = Regex("href=\"(/kanmanhua/[\\w\\-]+/(\\d+)\\.html)\"")
        val seen = LinkedHashSet<String>()
        val chapters = ArrayList<SChapter>()
        for (m in regex.findAll(html)) {
            val path = m.groupValues[1]
            val id = m.groupValues[2].toLongOrNull() ?: continue
            // 章节号是站点内部大 ID（实测亿级）；分类分页末段是个位/十位小数字。
            // 用 >=100 阈值排除分页链接，避免兜底时误收导航页。
            if (id < CHAPTER_ID_MIN) continue
            if (!seen.add(path)) continue
            val chapter = SChapter.create()
            chapter.name = m.groupValues[2] // 章节号作为兜底标题，避免空白标题
            chapter.url = path
            chapters.add(chapter)
        }
        if (chapters.isNotEmpty()) return chapters

        throw SiteChangedException("未找到章节列表", url)
    }

    // ------------------------------------------------------- 图片列表（bug 修复点）

    override fun pageListRequest(chapter: SChapter): Request =
        GET(baseUrl + chapter.url, headers)

    override fun pageListParse(response: Response): List<Page> {
        val chapterUrl = response.request.url.toString()
        // 图片加载由 Coil 另发请求；用当前章节 URL 作为图床 Referer。
        chapterReferer = chapterUrl
        val document = parseBody(response)
        val payload = extractPicTree(document, chapterUrl)

        // 三层降级：明文含路径 -> Base64 解码 -> 正则从混淆串里提取路径
        // 实测：页面首屏无 img、无 data-src，图路径全靠 picTree（明文或 Base64）解码而来。
        val raw: String = when {
            payload.contains("mh160tuku") -> payload
            else -> {
                try {
                    String(Base64.decode(payload, Base64.DEFAULT), Charsets.UTF_8)
                } catch (_: Exception) {
                    // Base64 失败：当明文用正则提取所有章节图路径（形如 /mh160tuku/....jpg）
                    Regex("/[A-Za-z0-9_/]+\\.(?:jpg|jpeg|png|webp)").findAll(payload)
                        .joinToString("\$qingtiandy\$") { it.value }
                }
            }
        }

        val paths = raw.split("\$qingtiandy\$").filter { it.isNotBlank() }
        if (paths.isEmpty()) throw SiteChangedException("picTree 切分后为空", chapterUrl)

        val host = resolveImageHost(chapterUrl, paths.first())

        return paths.mapIndexed { index, path ->
            Page(index, chapterUrl, host + path)
        }
    }

    override fun imageUrlParse(response: Response): String = ""

    private fun resolveImageHost(chapterUrl: String, firstPath: String): String {
        // 探测一次即可：同一会话内主机不会频繁切换，避免每开一章都做 1-3 次 HEAD
        val cached = cachedImageHost
        if (cached != null && System.currentTimeMillis() - cachedImageHostAt < IMAGE_HOST_TTL_MS) {
            return cached
        }

        for (host in IMAGE_HOSTS) {
            try {
                val req = Request.Builder()
                    .url(host + firstPath)
                    .head()
                    .header("Referer", chapterUrl)
                    .header("User-Agent", ua)
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        cachedImageHost = host
                        cachedImageHostAt = System.currentTimeMillis()
                        return host
                    }
                }
            } catch (_: IOException) {
                // next host
            }
        }
        return IMAGE_HOSTS.first()
    }

    private fun extractPicTree(document: Document, chapterUrl: String): String {
        val block = document.select("script:containsData(picTree)").firstOrNull()?.data()
        if (block != null) {
            val marker = "picTree"
            var from = block.indexOf(marker)
            while (from >= 0) {
                // 旧模板可能用单引号或双引号。
                val v = Regex("picTree\\s*=\\s*['\"]([^'\"]*)['\"]")
                    .find(block, from)?.groupValues?.get(1)
                    ?.replace(Regex("\\s"), "")
                if (!v.isNullOrBlank() && v.length > 32) return v
                from = block.indexOf(marker, from + marker.length)
            }
        }

        // 新模板：图片列表是 Base64，放在 qTcms_S_m_murl_e / e1 / e2 / e3。
        // 返回值交给 pageListParse 统一 Base64 解码并按 $qingtiandy$ 切分。
        val html = document.outerHtml()
        val v = Regex("qTcms_S_m_murl_e[0-9]?\\s*=\\s*[\"']([^\"']+)[\"']")
            .find(html)?.groupValues?.get(1)
        if (!v.isNullOrBlank() && v.length > 32) return v

        // 兜底：某些章节把路径放在别的变量里，直接抓章节图路径。
        val direct = Regex("/mh160tuku/[^\"'\\s]+\\.(?:jpg|jpeg|png|webp)")
            .findAll(html).map { it.value }.distinct().toList()
        if (direct.isNotEmpty()) return direct.joinToString("\$qingtiandy\$")

        // 再兜底：整段 Base64，解码后含 /mh160tuku/ 图片路径。
        Regex("[A-Za-z0-9+/]{100,}={0,2}").findAll(html).forEach { m ->
            val decoded = runCatching {
                String(Base64.decode(m.value, Base64.DEFAULT), Charsets.UTF_8)
            }.getOrNull()
            if (decoded != null &&
                decoded.contains("/mh160tuku/") &&
                decoded.contains("\$qingtiandy\$")
            ) {
                return decoded
            }
        }
        throw SiteChangedException("未找到 picTree/qTcms 图片数据", chapterUrl)
    }

    // ------------------------------------------------------- 热门（全部榜单合并）

    // 实测：zaixian_hit.html 是单页静态文件，无分页控件、无「下一页」，
    // 一页内已含 15 个榜单 × 15 条 = 225 条。因此不做翻页，
    // 但要把多个榜单合并返回，避免之前只取第一个榜导致「只有十几本」。
    override fun popularMangaRequest(page: Int): Request =
        GET("$baseUrl/kanmanhua/zaixian_hit.html", headers)

    override fun popularMangaParse(response: Response): MangasPage {
        val document = parseBody(response)
        val blocks = document.select("div.allTop")
        if (blocks.isEmpty()) {
            throw SiteChangedException("未找到榜单容器 div.allTop", response.request.url.toString())
        }

        // 合并所有榜单并去重（同一作品会出现在多个分类榜中）
        val seen = LinkedHashSet<String>()
        val mangas = ArrayList<SManga>()
        for (block in blocks) {
            for (a in block.select("li a.vtip")) {
                val path = stripDomain(a.attr("href"))
                if (path.isBlank() || !seen.add(path)) continue
                val manga = SManga.create()
                manga.url = path
                manga.title = a.attr("title").trim().ifEmpty { a.text().trim() }
                // 实测：榜单页封面在 <a class="vtip" i="..."> 的 i 属性上
                manga.thumbnail_url = normalizeThumb(a.attr("i"))
                mangas.add(manga)
            }
        }

        // 无下一页：该页已是全量榜单
        return MangasPage(mangas, false)
    }

    // ------------------------------------------------------- 最新更新（站点单页）

    // 实测：zaixian_recent.html 是站点真正的最新更新页，按更新时间倒序列出 100 本；
    // 每本的 a.video 指向作品，旁边的 a.red 指向最新章节。它是单页，无分页控件。
    // 不能轮询分类页冒充最新更新：分类页更新滞后，且任一分类到底会提前终止整个列表。
    override fun latestUpdatesRequest(page: Int): Request =
        GET("$baseUrl/kanmanhua/zaixian_recent.html", headers)

    override fun latestUpdatesParse(response: Response): MangasPage {
        val document = parseBody(response)
        val pageUrl = response.request.url.toString()
        val lis = document.select("div.updateList li")
        if (lis.isEmpty()) throw SiteChangedException("未找到最新更新列表 div.updateList", pageUrl)
        val seen = LinkedHashSet<String>()
        val mangas = lis.mapNotNull { li ->
            // 只取作品链接；同 li 内的最新章节链接不能被当成作品。
            val a = li.selectFirst("a.video[href]") ?: return@mapNotNull null
            val path = stripDomain(a.attr("href"))
            val title = a.attr("title").trim().ifEmpty { a.text().trim() }
            if (path.isBlank() || title.isBlank() || !seen.add(path)) return@mapNotNull null
            SManga.create().apply {
                url = path
                this.title = title
                // 与榜单页相同，最新页的封面保存在 a.video 的 i 属性上。
                thumbnail_url = normalizeThumb(a.attr("i"))
            }
        }
        if (mangas.isEmpty()) throw SiteChangedException("最新更新列表解析为空", pageUrl)
        return MangasPage(mangas, false)
    }

    // --------------------------------------- 分类筛选 + 风云榜（统一走 search）

    /**
     * Mihon 插件标准契约：filter 只在 search 流程传入。两个维度并列直出：
     * 「浏览视图」决定数据源（排行 / 分类），对应下拉在各自视图内过滤。
     * 有搜索词时优先走搜索。
     *
     * 搜索上下文必须无共享状态：Mihon 会并发请求，响应也可能乱序或重试。
     * 首字母、关键词保存在 URL fragment 中随请求走，不发送给服务器。
     *
     * 重要：Mihon 的 SourcePagingSource 在列表为空时会直接抛 NoResultsException，
     * 不会因为 hasNextPage=true 自动请求下一页（全局搜索更是只取第 1 页）。
     * 因此跨字母兜底必须在本插件内部、本次响应里完成，不能依赖空页翻页。
     */
    override fun searchMangaRequest(page: Int, query: String, filters: FilterList): Request {
        val mode = filters.filterIsInstance<BrowseModeFilter>().firstOrNull()?.state ?: MODE_RANK
        val rank = filters.filterIsInstance<RankFilter>().firstOrNull()?.state ?: 0
        val category = filters.filterIsInstance<CategoryFilter>().firstOrNull()?.state ?: 0
        val safePage = page.coerceAtLeast(1)

        if (query.isBlank()) {
            if (mode == MODE_CATEGORY) {
                val path = CATEGORY_PATHS.getOrElse(category) { CATEGORY_PATHS[0] }
                return GET("$baseUrl/kanmanhua/$path/$safePage.html", headers)
            }
            // fragment 仅作本地上下文；OkHttp 不会把它发给站点。
            return GET("$baseUrl/kanmanhua/zaixian_hit.html#rank=$rank", headers)
        }

        // 官方 /cse1/search/、/cse/search/ 不可用，改查 /kanmanhua/{a-z}.html 的
        // 全量标题索引。总是从关键词首字母页开始；未命中时 parse 会在同一次响应内
        // 继续查其余字母，返回合并结果且 hasNextPage=false。
        val keyword = query.trim()
        val firstLetter = pinyinInitial(keyword.firstOrNull()) ?: "a"
        val encodedQuery = URLEncoder.encode(keyword, "UTF-8")
        val url = ("$baseUrl/kanmanhua/$firstLetter.html").toHttpUrl().newBuilder()
            .encodedFragment("q=$encodedQuery")
            .build()
        return GET(url.toString(), headers)
    }

    override fun searchMangaParse(response: Response): MangasPage {
        val requestUrl = response.request.url
        val fragment = requestUrl.fragment.orEmpty()

        if (requestUrl.encodedPath.endsWith("/kanmanhua/zaixian_hit.html")) {
            val idx = fragment.removePrefix("rank=").toIntOrNull() ?: 0
            return MangasPage(
                parseRankBlock(parseBody(response), idx, requestUrl.toString()),
                false,
            )
        }

        val document = parseBody(response)
        val keyword = fragment.takeIf { it.startsWith("q=") }?.let {
            // 构造时用 encodedFragment，因此这里得到未二次编码的 q=%xx；
            // URLDecoder 同时处理 UTF-8 百分号编码与空格对应的 +。
            URLDecoder.decode(it.removePrefix("q="), "UTF-8")
        }

        // 分类页 / 字母索引页共用同一套 DOM（div.dmList li）。
        // 关键词来自该响应自己的 URL，不能读取另一并发搜索留下的全局字段。
        val lis = document.select("div.dmList li")
        if (keyword != null) {
            val currentLetter = letterFromPath(requestUrl.encodedPath)
            val entries = parseLetterEntries(document, requestUrl.toString())
            if (currentLetter != null) {
                cacheSearchIndex(currentLetter, entries)
            }
            val primary = entries.filter { it.title.contains(keyword, ignoreCase = true) }
            val matches = if (primary.isNotEmpty()) {
                primary
            } else {
                searchAcrossLetters(keyword, currentLetter)
            }
            // 所有命中都在本次响应返回，Mihon 不需要也不应该再翻页。
            return MangasPage(matches.map { toSearchManga(it) }, false)
        }

        if (lis.isEmpty()) {
            throw SiteChangedException("未找到分类列表 div.dmList", requestUrl.toString())
        }
        val mangas = parseMangaList(lis).map { toSearchManga(it) }
        val currentPage = Regex("/(\\d+)\\.html$").find(requestUrl.encodedPath)
            ?.groupValues?.get(1)?.toIntOrNull() ?: 1
        return MangasPage(mangas, currentPage < parseTotalPages(document))
    }

    private data class MangaListEntry(val title: String, val path: String, val thumbnail: String)

    /** 分类/字母索引条目的统一解析：标题、作品路径和封面必须来自同一个 li。 */
    private fun parseMangaList(lis: org.jsoup.select.Elements): List<MangaListEntry> =
        lis.mapNotNull { li ->
            val a = li.selectFirst("dl dt a[href]") ?: return@mapNotNull null
            val title = a.attr("title").trim().ifEmpty { a.text().trim() }
            val path = stripDomain(a.attr("href"))
            if (title.isBlank() || path.isBlank()) return@mapNotNull null
            MangaListEntry(
                title,
                path,
                normalizeThumb(li.selectFirst("p.cover img")?.attr("src").orEmpty()),
            )
        }

    /** 把缓存条目转成 SManga */
    private fun toSearchManga(item: MangaListEntry): SManga {
        val manga = SManga.create()
        manga.title = item.title
        manga.url = item.path
        manga.thumbnail_url = item.thumbnail
        return manga
    }

    /** 解析字母索引页；保留“div.dmList 存在但为空”视为该字母暂无作品。 */
    private fun parseLetterEntries(document: Document, url: String): List<MangaListEntry> {
        val dmList = document.selectFirst("div.dmList")
            ?: throw SiteChangedException("未找到字母索引列表 div.dmList", url)
        return parseMangaList(dmList.select("li"))
    }

    private fun letterFromPath(encodedPath: String): String? {
        val letter = encodedPath.substringAfterLast('/').substringBeforeLast('.').lowercase()
        return letter.takeIf { it.length == 1 && it[0] in 'a'..'z' }
    }

    private fun cacheSearchIndex(letter: String, entries: List<MangaListEntry>) {
        searchIndexCache[letter] = System.currentTimeMillis() to entries
    }

    /**
     * 读取某个字母的完整索引（带 30 分钟内存缓存和按字母单飞）。
     * 只有首字母页无命中时才会走到这里；第一次可能会补抓其余字母，后续搜索命中缓存。
     */
    private fun loadSearchLetter(letter: String): List<MangaListEntry> {
        val cached = searchIndexCache[letter]
        if (cached != null && System.currentTimeMillis() - cached.first < SEARCH_INDEX_TTL_MS) {
            return cached.second
        }
        val existing = searchIndexLocks[letter]
        val lock = existing ?: run {
            val newLock = Any()
            searchIndexLocks.putIfAbsent(letter, newLock) ?: newLock
        }
        synchronized(lock) {
            val fresh = searchIndexCache[letter]
            if (fresh != null && System.currentTimeMillis() - fresh.first < SEARCH_INDEX_TTL_MS) {
                return fresh.second
            }
            val url = "$baseUrl/kanmanhua/$letter.html"
            val html = try {
                client.newCall(GET(url, headers)).execute().use { readHtml(it) }
            } catch (e: SocketTimeoutException) {
                throw Exception("搜索请求超时：请切换 Wi-Fi/移动数据后重试（$url）", e)
            }
            val entries = parseLetterEntries(Jsoup.parse(html, url), url)
            searchIndexCache[letter] = System.currentTimeMillis() to entries
            return entries
        }
    }

    /** 首字母页没命中时，并行补查其余 25 个字母；结果按字母顺序去重返回。 */
    private fun searchAcrossLetters(keyword: String, skipLetter: String?): List<MangaListEntry> {
        val letters = SEARCH_LETTERS.map { it.toString() }.filter { it != skipLetter }
        if (letters.isEmpty()) return emptyList()
        val pages = arrayOfNulls<List<MangaListEntry>>(letters.size)
        val errors = arrayOfNulls<Throwable>(letters.size)
        val pool = Executors.newFixedThreadPool(minOf(SEARCH_INDEX_THREADS, letters.size))
        try {
            val futures = letters.mapIndexed { index, letter ->
                pool.submit(Callable {
                    try {
                        pages[index] = loadSearchLetter(letter)
                    } catch (e: Exception) {
                        errors[index] = e
                    }
                })
            }
            futures.forEach { it.get() }
        } finally {
            pool.shutdownNow()
        }

        val seen = HashSet<String>()
        val matches = ArrayList<MangaListEntry>()
        var firstError: Throwable? = null
        for (i in letters.indices) {
            val page = pages[i]
            if (page == null) {
                if (errors[i] != null && firstError == null) firstError = errors[i]
                continue
            }
            for (entry in page) {
                if (entry.title.contains(keyword, ignoreCase = true) && seen.add(entry.path)) {
                    matches.add(entry)
                }
            }
        }
        if (matches.isEmpty() && firstError != null) throw firstError
        return matches
    }

    /**
     * 解析原站 #pagerH 分页条的总页数。
     * 实测结构：<div id="pagerH"><a href="2.html">…<a href="270.html" class="last" title="尾页">
     * 取所有分类页链接（形如 {N}.html）中的最大页码，即总页数。
     * 若无 pager（如部分特殊页），返回 1（视为单页）。
     */
    private fun parseTotalPages(document: Document): Int {
        val pager = document.selectFirst("div#pagerH")
            ?: document.selectFirst("div.pages")
            ?: return 1
        var max = 1
        for (a in pager.select("a[href]")) {
            val n = Regex("(\\d+)\\.html$").find(a.attr("href"))?.groupValues?.get(1)?.toIntOrNull() ?: continue
            if (n > max) max = n
        }
        return max
    }

    /** 解析指定序号的风云榜容器（div.allTop，实测 15 个） */
    private fun parseRankBlock(document: Document, index: Int, url: String): List<SManga> {
        val blocks = document.select("div.allTop")
        if (blocks.isEmpty()) {
            throw SiteChangedException("未找到榜单容器 div.allTop", url)
        }
        val block = blocks[index.coerceIn(0, blocks.size - 1)]
        return block.select("li a.vtip").map { a ->
            val manga = SManga.create()
            manga.url = stripDomain(a.attr("href"))
            manga.title = a.attr("title").trim().ifEmpty { a.text().trim() }
            // 实测：榜单页封面同样在 <a class="vtip" i="..."> 的 i 属性上
            manga.thumbnail_url = normalizeThumb(a.attr("i"))
            manga
        }
    }

    override fun getFilterList(): FilterList = FilterList(
        // Mihon 约定：表头仅作分组标题，不参与筛选。
        // 「浏览视图」决定数据源（排行 / 分类），再由对应下拉在该视图内过滤。
        Filter.Header("漫画排行 · 漫画分类"),
        BrowseModeFilter(),
        RankFilter(),
        CategoryFilter(),
    )

    /** 浏览视图：排行（默认）/ 分类，决定 search 流程的数据源 */
    private class BrowseModeFilter : Filter.Select<String>("浏览视图", MODE_NAMES)

    /** 漫画排行：索引与原站 div.allTop 顺序严格一致 */
    private class RankFilter : Filter.Select<String>("选择排行", RANK_NAMES)

    /** 漫画分类：仅在「分类」视图下生效，每页 30 条可翻页 */
    private class CategoryFilter : Filter.Select<String>("选择分类", CATEGORY_NAMES)

    // ---------------------------------------------------------------- 工具

    /**
     * 去掉域名只留路径，HttpSource 会自行拼 baseUrl。
     *
     * 必须稳健：若 href 是绝对 URL 但域名与 baseUrl 不一致（缺 www、http 协议、
     * 站点换域名等），直接 removePrefix 会静默失败并返回完整 URL，拼上 baseUrl 后
     * 变成 `https://www.xxx.comhttps://yyy.com/...` 这种畸形地址，站点直接 400。
     * 用 OkHttp 按与最终请求一致的规则解析绝对 URL，避免 URI 接受畸形 IPv6。
     */
    private fun stripDomain(href: String): String {
        val raw = href.trim()
        if (raw.isEmpty()) return ""
        if (!raw.startsWith("http://", true) && !raw.startsWith("https://", true)) return raw
        return try {
            val uri = raw.toHttpUrl()
            // 仅域名的链接没有作品路径，必须丢弃；解析失败同样返回空，不生成坏 URL。
            if (uri.encodedPath == "/") "" else buildString {
                append(uri.encodedPath)
                uri.encodedQuery?.let { append('?').append(it) }
                uri.encodedFragment?.let { append('#').append(it) }
            }
        } catch (_: IllegalArgumentException) {
            ""
        }
    }

    /**
     * 统一处理封面地址。
     *
     * 实测站点有两处坑：
     *  1. 地址带 `@!180x240` 缩略参数（服务端按此裁剪），保留它可显著减小流量；
     *     该参数不影响可访问性（实测带与不带均 200）。
     *  2. 协议可能是 http，统一升到 https，避免 Android 9+ 明文流量被拦。
     * 空值直接返回空串，交由 Mihon 回落到详情页封面。
     */
    private fun normalizeThumb(raw: String): String {
        var v = raw.trim()
        if (v.isEmpty()) return ""
        if (v.startsWith("//")) v = "https:$v"
        if (v.startsWith("http://")) v = "https://" + v.removePrefix("http://")
        return v
    }

    /**
     * 站点作者/分类可能用「、，/|」等分隔多个值，统一成 Mihon 习惯的 ", "，
     * 并去掉重复项，避免详情页显示「少年热血/冒险/少年热血」。
     */
    private fun normalizeList(raw: String): String =
        raw.split(Regex("[,，、/|;；&]"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .joinToString(", ")

    /** 更新时间只做空白归一，保留站点原始日期格式，避免猜错格式反而丢信息。 */
    private fun normalizeTime(raw: String): String =
        raw.trim().replace(Regex("\\s+"), " ")

    /**
     * 从标题解析章节号，供 Mihon 排序/进度使用。
     * 支持「第12话」「第12.5话」「第1-3话」「12话」；解析不出返回 -1。
     */
    private fun parseChapterNumber(name: String): Float {
        CHAPTER_RANGE_RE.find(name)?.let { return it.groupValues[1].toFloatOrNull() ?: -1f }
        CHAPTER_NUMBER_RE.find(name)?.let { return it.groupValues[1].toFloatOrNull() ?: -1f }
        CHAPTER_NUMBER_BARE_RE.find(name)?.let { return it.groupValues[1].toFloatOrNull() ?: -1f }
        return -1f
    }

    /**
     * 取汉字/字母的拼音首字母，用于定位字母索引页。
     *
     * GB2312 一级汉字区（0xB0A1-0xD7F9）按拼音排序，故可用一张分段边界表
     * 把汉字编码映射到首字母，无需引入拼音库。
     * 边界表由 pypinyin 对一级字库逐字生成并校验：
     *   一->y 大->d 死->s 进->j 火->h 妖->y 海->h 斗->d
     */
    private fun pinyinInitial(ch: Char?): String? {
        if (ch == null) return null
        if (ch.isLetter() && ch.code < 128) return ch.lowercaseChar().toString()
        val bytes = try {
            ch.toString().toByteArray(charset("GB2312"))
        } catch (_: Exception) {
            return null
        }
        if (bytes.size != 2) return null
        val code = ((bytes[0].toInt() and 0xFF) shl 8) or (bytes[1].toInt() and 0xFF)
        if (code < 0xB0A1 || code > 0xD7F9) return null

        var letter = 'a'
        for (pair in PINYIN_BOUNDS) {
            if (code >= pair.first) letter = pair.second else break
        }
        return letter.toString()
    }

    companion object {
        private val IMAGE_HOSTS = listOf(
            "https://mhpic5eer.tgmhfc.uk",
            "https://mhpic7ffr.tgmhfc.uk",
            "https://mhpicwwx.tgmhfc.uk",
        )

        private const val MODE_RANK = 0
        private const val MODE_CATEGORY = 1
        private const val SEARCH_LETTERS = "abcdefghijklmnopqrstuvwxyz"

        // 章节号解析：预编译，避免 600+ 章每章重复编译三个正则。
        private val CHAPTER_RANGE_RE = Regex("第\\s*(\\d+)\\s*[-~至]\\s*\\d+\\s*[话話集卷回]")
        private val CHAPTER_NUMBER_RE = Regex("第\\s*(\\d+(?:\\.\\d+)?)\\s*[话話集卷回]")
        private val CHAPTER_NUMBER_BARE_RE = Regex("(\\d+(?:\\.\\d+)?)\\s*[话話集卷回]")

        /** 精确主机或其下级子域；evilwww.laimanhua88.com 不能借后缀冒充本站。 */
        private fun isSiteHost(host: String, siteHost: String): Boolean =
            host == siteHost || host.endsWith(".$siteHost")

        // 章节号兜底正则的最小阈值：真实章节号是站点内部大 ID（实测亿级），
        // 分类分页末段是个位/十位小数字。>=100 可干净区分两者。
        private const val CHAPTER_ID_MIN = 100L

        // 详情/章节同一 URL 的单飞缓存：只覆盖打开漫画这一轮
        private const val HTML_CACHE_TTL_MS = 30_000L
        private const val HTML_CACHE_MAX = 4

        // 搜索字母索引缓存：30 分钟内复用，避免一次跨字母检索后每次重抓。
        private const val SEARCH_INDEX_TTL_MS = 30 * 60 * 1000L
        private const val SEARCH_INDEX_THREADS = 6

        // 图片主机探测结果缓存：10 分钟内不重复 HEAD
        private const val IMAGE_HOST_TTL_MS = 10 * 60 * 1000L

        private val MODE_NAMES = arrayOf("漫画排行", "漫画分类")

        // 与原站 div.allTop 块内 h3 标题严格一致（实测 15 个，顺序一致）
        private val RANK_NAMES = arrayOf(
            "所有漫画排行", "少年热血排行", "武侠格斗排行",
            "科幻魔幻排行", "竞技体育排行", "爆笑喜剧排行",
            "侦探推理排行", "恐怖灵异排行", "耽美人生排行",
            "少女爱情排行", "大陆漫画排行", "日韩漫画排行",
            "港台漫画排行", "欧美漫画排行", "日排行",
        )

        // 注：zaixian_lianzai / zaixian_wanjie 是单页入口，不支持 /{page}.html 分页，
        // 故不作为分类项，避免选中后 404
        private val CATEGORY_NAMES = arrayOf(
            "日韩漫画", "国产漫画", "欧美漫画", "港台漫画",
            "少年热血", "武侠格斗", "科幻魔幻", "竞技体育", "爆笑喜剧",
            "侦探推理", "恐怖灵异", "耽美人生", "少女爱情", "恋爱生活",
            "生活漫画", "其他漫画", "战争漫画",
        )

        // 与 CATEGORY_NAMES 一一对应，实测均可访问且每页 30 条
        private val CATEGORY_PATHS = arrayOf(
            "zaixian_rhmh", "zaixian_dlmh", "zaixian_ommh", "zaixian_gtmh",
            "rexue", "gedou", "kehuan", "jingji", "gaoxiao",
            "tuili", "kongbu", "danmei", "shaonv", "lianai",
            "shenghuo", "qita", "zhanzheng",
        )

        /**
         * GB2312 一级汉字 -> 拼音首字母的分段边界（起始码, 字母）。
         * 由 pypinyin 对 0xB0A1-0xD7F9 逐字生成，共 61 段。
         * 用法：取第一个 code >= 起始码 的字母。
         */
        private val PINYIN_BOUNDS = arrayOf(
            0xB0A1 to 'a', 0xB0C5 to 'b', 0xB1D9 to 'p', 0xB1DA to 'b', 0xB2B4 to 'p',
            0xB2B5 to 'b', 0xB2C1 to 'c', 0xB3A4 to 'z', 0xB3A5 to 'c', 0xB3D7 to 's',
            0xB3D8 to 'c', 0xB4EE to 'd', 0xB6EA to 'e', 0xB7A2 to 'f', 0xB8AC to 'p',
            0xB8AD to 'f', 0xB8C1 to 'g', 0xB8F2 to 'h', 0xB8F3 to 'g', 0xB9FE to 'h',
            0xBBF7 to 'j', 0xBCF7 to 'k', 0xBCF8 to 'j', 0xBFA6 to 'k', 0xBFA9 to 'g',
            0xBFAA to 'k', 0xBFFE to 'g', 0xC0A1 to 'k', 0xC0AC to 'l', 0xC2E8 to 'm',
            0xC4C3 to 'n', 0xC5B6 to 'o', 0xC5BE to 'p', 0xC6DA to 'q', 0xC7D1 to 'j',
            0xC7D2 to 'q', 0xC8B2 to 'g', 0xC8B3 to 'q', 0xC8BB to 'r', 0xC8F6 to 's',
            0xCBC5 to 'c', 0xCBC6 to 's', 0xCBFA to 't', 0xCDDA to 'w', 0xCEF4 to 'x',
            0xCFC3 to 's', 0xCFC4 to 'x', 0xD0F3 to 'c', 0xD0F4 to 'x', 0xD1B9 to 'y',
            0xD3F5 to 'x', 0xD3F6 to 'y', 0xD4D1 to 'z', 0xD4F8 to 'c', 0xD4F9 to 'z',
            0xD4FE to 'y', 0xD5A1 to 'z', 0xD5B7 to 'n', 0xD5B8 to 'z', 0xD7B5 to 'c',
            0xD7B6 to 'z',
        )
    }

    /** 已探测可用的图片主机及探测时间 */
    @Volatile
    private var cachedImageHost: String? = null

    @Volatile
    private var cachedImageHostAt: Long = 0L

    /**
     * 单飞：详情与章节列表在 Mihon 里是并发请求同一个 URL，合并成一次下载。
     * 30s 短缓存只覆盖「打开漫画」这一轮，避免长期持有过期章节。
     */
    private val htmlLocks = ConcurrentHashMap<String, Any>()
    private val htmlCache = ConcurrentHashMap<String, Pair<Long, String>>()

    /** 字母索引页解析缓存：字母 -> (抓取时间, 条目)。仅内存，30 分钟过期。 */
    private val searchIndexLocks = ConcurrentHashMap<String, Any>()
    private val searchIndexCache =
        ConcurrentHashMap<String, Pair<Long, List<MangaListEntry>>>()

    private fun fetchHtml(url: String): String {
        val key = url.trimEnd('/')
        val existing = htmlLocks[key]
        val lock = existing ?: run {
            val newLock = Any()
            htmlLocks.putIfAbsent(key, newLock) ?: newLock
        }
        synchronized(lock) {
            val cached = htmlCache[key]
            if (cached != null && System.currentTimeMillis() - cached.first < HTML_CACHE_TTL_MS) {
                return cached.second
            }
            val html = try {
                client.newCall(GET(url, headers)).execute().use { readHtml(it) }
            } catch (e: SocketTimeoutException) {
                throw Exception("请求超时：请切换 Wi-Fi/移动数据后重试（$url）", e)
            }
            htmlCache[key] = System.currentTimeMillis() to html
            if (htmlCache.size > HTML_CACHE_MAX) {
                htmlCache.keys.firstOrNull { it != key }?.let { htmlCache.remove(it) }
            }
            return html
        }
    }

    /**
     * 插件侧“直连优先”的传输层兜底。
     *
     * - 普通 HTTP/SOCKS 代理：已由 [baseClient] 的 `Proxy.NO_PROXY` 绕过；
     * - VPN/TUN：检测到当前网络是 VPN 时，尝试找出一个可用的非 VPN 底层网络，
     *   用该网络的 SocketFactory + DNS 单独执行请求；
     * - 底层网络不可用（VPN 未允许 bypass、系统限制、Android < 6.0）时，
     *   自动回退到原链路，不改变原有可用性。
     *
     * 只有 VPN 应用调用过 `VpnService.Builder.allowBypass()`，系统才允许普通 App
     * 绑定到其他网络；插件无法替 VPN 应用打开这个开关。
     */
    private class DirectNetworkInterceptor(
        private val baseClient: OkHttpClient,
    ) : Interceptor {
        @Volatile
        private var disabledUntil = 0L

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            if (System.currentTimeMillis() < disabledUntil) {
                return chain.proceed(request)
            }
            val direct = runCatching { DirectNetworkRouter.clientFor(baseClient) }
                .getOrNull() ?: return chain.proceed(request)
            return try {
                direct.newCall(request).execute()
            } catch (_: Exception) {
                // 直连尝试失败（VPN 不允许 bypass、底层网络切换等）：短时间冷却后回退原链路。
                disabledUntil = System.currentTimeMillis() + DIRECT_RETRY_COOLDOWN_MS
                chain.proceed(request)
            }
        }

        companion object {
            private const val DIRECT_RETRY_COOLDOWN_MS = 30_000L
        }
    }

    /**
     * 寻找并缓存“非 VPN 底层网络”的直连 client。
     * 不依赖 Mihon 私有 API：Context 优先从全局客户端的拦截器字段中取，
     * 取不到时再尝试 Android 的 ActivityThread 入口，全部失败则返回 null。
     */
    private object DirectNetworkRouter {
        private const val MAX_CLIENTS = 4

        @Volatile
        private var appContext: Context? = null

        @Volatile
        private var contextResolved = false

        private val clients = ConcurrentHashMap<Network, OkHttpClient>()

        @Suppress("DEPRECATION")
        fun clientFor(baseClient: OkHttpClient): OkHttpClient? {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return null
            val context = resolveContext(baseClient) ?: return null
            val cm = connectivityManager(context) ?: return null
            val active = cm.activeNetwork ?: return null
            val activeCaps = cm.getNetworkCapabilities(active) ?: return null

            // 只有当前流量确实被 VPN 接管时才尝试底层网络；否则默认链路本身就是直连。
            val activeIsVpn = activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
                !activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            if (!activeIsVpn) return null

            val direct = runCatching {
                cm.allNetworks
                    .asSequence()
                    .filter { it != active }
                    .mapNotNull { network ->
                        val caps = cm.getNetworkCapabilities(network) ?: return@mapNotNull null
                        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                            return@mapNotNull null
                        }
                        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) {
                            return@mapNotNull null
                        }
                        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                            return@mapNotNull null
                        }
                        network to caps
                    }
                    .sortedWith(
                        compareByDescending<Pair<Network, NetworkCapabilities>> {
                            it.second.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                        }.thenBy { transportRank(it.second) },
                    )
                    .firstOrNull()
                    ?.first
            }.getOrNull() ?: return null

            clients[direct]?.let { return it }
            synchronized(this) {
                clients[direct]?.let { return it }
                val directClient = runCatching {
                    val builder = baseClient.newBuilder()
                    // 直连 client 只负责传输层；外层拦截器已经处理 Referer/重试/图片主机切换。
                    builder.interceptors().clear()
                    builder.socketFactory(direct.socketFactory)
                        .dns(DirectNetworkDns(direct))
                        .proxy(Proxy.NO_PROXY)
                        .connectionPool(ConnectionPool(8, 5, TimeUnit.MINUTES))
                        .build()
                }.getOrNull() ?: return null

                if (clients.size >= MAX_CLIENTS) {
                    val oldest = clients.keys.firstOrNull { it != direct }
                    if (oldest != null) {
                        clients.remove(oldest)?.connectionPool?.evictAll()
                    }
                }
                clients[direct] = directClient
                return directClient
            }
        }

        private fun transportRank(caps: NetworkCapabilities): Int = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 0
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 1
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 2
            else -> 3
        }

        private fun resolveContext(baseClient: OkHttpClient): Context? {
            appContext?.let { return it }
            if (contextResolved) return null
            synchronized(this) {
                appContext?.let { return it }
                if (contextResolved) return null

                for (interceptor in baseClient.interceptors) {
                    val found = findContext(interceptor)
                    if (found != null) {
                        appContext = applicationContext(found)
                        break
                    }
                }
                if (appContext == null) {
                    appContext = runCatching {
                        val app = Class.forName("android.app.ActivityThread")
                            .getMethod("currentApplication")
                            .invoke(null) as? Context
                        app?.let { applicationContext(it) }
                    }.getOrNull()
                }
                contextResolved = true
            }
            return appContext
        }

        /**
         * extensions-lib 自带一个精简的 android.content.Context 占位类，Gradle 编译时
         * 会遮住 Android SDK 里的真实 Context，因此不能用 kotlin 直接调用它的方法；
         * 运行时对象是真实 Application/Context，用反射调用即可。
         */
        private fun connectivityManager(context: Context): ConnectivityManager? = runCatching {
            val service = context.javaClass
                .getMethod("getSystemService", String::class.java)
                .invoke(context, "connectivity")
            service as? ConnectivityManager
        }.getOrNull()

        private fun applicationContext(context: Context): Context = runCatching {
            context.javaClass
                .getMethod("getApplicationContext")
                .invoke(context) as? Context
        }.getOrNull() ?: context

        private fun findContext(target: Any): Context? {
            var cls: Class<*>? = target.javaClass
            while (cls != null && cls != Any::class.java) {
                for (field in cls.declaredFields) {
                    if (!Context::class.java.isAssignableFrom(field.type)) continue
                    try {
                        field.isAccessible = true
                        val value = field.get(target) as? Context
                        if (value != null) return value
                    } catch (_: Throwable) {
                        // try next field / superclass
                    }
                }
                cls = cls.superclass
            }
            return null
        }
    }

    /** 使用指定底层网络自己的 DNS，避免 VPN 的 fake-IP / 劫持 DNS 干扰。 */
    private class DirectNetworkDns(private val network: Network) : Dns {
        override fun lookup(hostname: String): List<InetAddress> =
            network.getAllByName(hostname).toList()
                .sortedBy { if (it is Inet4Address) 0 else 1 }
    }

    /**
     * 为图片/封面 CDN 请求补 Referer。
     *
     * 站点图片和封面都校验 Referer，缺失会 403/404。Referer 与站点域名绑定，
     * 故由 [baseUrl] 派生而非硬编码：站点换域名时只需改 baseUrl 一处。
     */
    private class RefererInterceptor(
        private val siteHost: String,
        private val siteReferer: String,
        private val imageHosts: Set<String>,
        private val chapterReferer: () -> String,
    ) : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val req = chain.request()
            if (isSiteHost(req.url.host, siteHost)) {
                return chain.proceed(req)
            }
            val referer = if (req.url.host in imageHosts) {
                chapterReferer().ifBlank { siteReferer }
            } else {
                siteReferer
            }
            return chain.proceed(
                req.newBuilder()
                    .header("Referer", referer)
                    .build(),
            )
        }
    }

    /**
     * 图片主机失败切换：某台 CDN 缺图、限流或短暂 5xx 时，按 [hosts] 顺序换下一台，
     * 成功后通过 [onSuccess] 记住可用主机，后续章节优先用它。
     *
     * 只处理 GET 且只对三个图片主机生效；封面域名、页面请求不受影响。
     * 403/404 也切换：图片在 A 主机缺失但在 B 主机存在是站点常见情况。
     */
    private class ImageHostFallbackInterceptor(
        hosts: List<String>,
        private val preferredHost: () -> String?,
        private val onSuccess: (String) -> Unit,
    ) : Interceptor {
        private val bases = hosts.map { it to it.toHttpUrl() }
        private val hostSet = bases.map { it.second.host }.toSet()

        override fun intercept(chain: Interceptor.Chain): Response {
            val req = chain.request()
            if (req.method != "GET" || req.url.host !in hostSet) {
                return chain.proceed(req)
            }

            // 上次成功的主机最优先；其次是本次 URL 的主机；最后才是其余主机。
            // 这样某台 CDN 失效后，后续图片不会每张都先撞一次 404。
            val preferred = preferredHost()
            val ordered = bases.sortedWith(
                compareBy(
                    { if (it.first == preferred) 0 else 1 },
                    { if (it.second.host == req.url.host) 0 else 1 },
                ),
            )
            var lastResponse: Response? = null
            var lastError: IOException? = null
            for ((base, baseUrl) in ordered) {
                // OkHttp 不允许上一个响应未关闭时再次 proceed。上一轮保留的
                // retry 响应必须先关掉，否则会出现 "previous response is still open"。
                lastResponse?.close()
                lastResponse = null
                val target = if (req.url.host == baseUrl.host && req.url.scheme == baseUrl.scheme) {
                    req
                } else {
                    req.newBuilder()
                        .url(
                            req.url.newBuilder()
                                .scheme(baseUrl.scheme)
                                .host(baseUrl.host)
                                .port(baseUrl.port)
                                .build(),
                        )
                        .build()
                }
                try {
                    val response = chain.proceed(target)
                    if (response.isSuccessful) {
                        onSuccess(base)
                        return response
                    }
                    if (response.code !in RETRY_CODES) {
                        return response
                    }
                    lastResponse = response
                } catch (e: IOException) {
                    lastError = e
                }
            }
            lastResponse?.let { return it }
            throw lastError ?: IOException("图片主机均不可用：${req.url}")
        }

        companion object {
            private val RETRY_CODES = setOf(403, 404, 408, 415, 429, 500, 502, 503, 504)
        }
    }

    /**
     * 指数退避重试：仅对 GET 在服务端错误时重试。
     *
     * 说明：OkHttp 默认的 retryOnConnectionFailure 只重试连接层失败，不重试 HTTP 5xx；
     * 这里补上 5xx（如 CDN 瞬时 503）。退避 1s、2s，最多重试 2 次，避免反复打脆弱 CDN。
     * 故意排除 HEAD：resolveImageHost 用 HEAD 探测主机可用性，应快速失败切下一个主机，
     * 若对 HEAD 也重试会每次探测多等 3s。非幂等请求（POST 等）同样不重试。
     */
    private class RetryInterceptor(private val siteHost: String) : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val req = chain.request()
            if (req.method != "GET") return chain.proceed(req)

            // 页面请求值得多等一会儿；图片请求要走就快走，别把 dispatcher 槽位睡死。
            // 原来的 1s/2s 退避对所有 GET 生效，图片一多会把同主机并发全部占住。
            val isPage = isSiteHost(req.url.host, siteHost)
            val maxRetries = if (isPage) PAGE_MAX_RETRIES else IMAGE_MAX_RETRIES
            val baseDelay = if (isPage) PAGE_BACKOFF_MS else IMAGE_BACKOFF_MS

            var response = chain.proceed(req)
            var attempt = 0
            while (!response.isSuccessful && response.code >= 500 && attempt < maxRetries) {
                // 先关闭旧响应，再退避重试
                response.close()
                Thread.sleep(baseDelay shl attempt)
                attempt++
                // 重试期间若连接失败，直接抛出（保持与常规网络失败一致的失败语义）
                response = chain.proceed(req)
            }
            return response
        }

        companion object {
            private const val PAGE_MAX_RETRIES = 2
            private const val PAGE_BACKOFF_MS = 800L
            private const val IMAGE_MAX_RETRIES = 1
            private const val IMAGE_BACKOFF_MS = 250L
        }
    }
}
