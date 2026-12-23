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
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import rx.Observable
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Proxy
import java.net.SocketTimeoutException
import java.nio.charset.Charset
import java.util.concurrent.ConcurrentHashMap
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
     * 用站点根 Referer 会返回 415。
     *
     * 批量下载时多章的 pageListParse 会并发执行，用单个可变字段会被后一章覆盖，
     * 导致前一章的图片全部 415。故按图片路径精确记录它属于哪一章：
     * 同一章的图片路径天然唯一（含章节子目录），查表即可拿到正确 Referer。
     */
    private val imageReferers = ConcurrentHashMap<String, String>()

    /** 保护下面两个按章索引的结构，只在登记新章节时短暂加锁。 */
    private val refererLock = Any()

    /** 章节登记顺序，最久未登记的章节在最前，用于按章淘汰。 */
    private val refererOrder = ArrayDeque<String>()

    /** 章节 -> 本章登记的全部键（原始路径 + 编码路径）。 */
    private val refererPaths = HashMap<String, List<String>>()

    /** 查不到路径归属时的回退：单章阅读时它就等于当前章节。 */
    @Volatile
    private var lastChapterUrl: String = siteReferer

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
            ) { path -> imageRefererFor(path) },
        )
        .addInterceptor(RetryInterceptor(siteHost))
        // 图片主机失败切换：某台 CDN 缺图/限流时自动换下一台，成功后记住可用主机。
        .addInterceptor(
            ImageHostFallbackInterceptor(
                IMAGE_HOSTS,
                { preferredImageHost() },
            ) { host ->
                rememberImageHost(host)
            },
        )
        // 显式超时：源站 TTFB 实测可达 10s，默认 readTimeout 10s 会擦边失败；
        // 代理环境下握手更慢，留出余量但不要无限等待。
        // 冷启动（装好后第一次、或进程被回收后）还要额外付 DNS + TLS + VPN 探测的代价，
        // 由 RetryInterceptor 用 chain.withConnectTimeout 单独放宽，这里保持热路径口径不变。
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
     * 非 VPN 场景走原链路；VPN 下无法绑定底层网络则明确报错，不回退代理链路。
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
        // 错误页（Cloudflare 挑战页、WAF 拒绝页、CDN 5xx）都是 UTF-8，且大多不带
        // charset 声明；按默认 GB18030 解会把里面的中文全解成乱码，
        // 只剩 ASCII 标记能匹配上，识别容易漏判。这类响应优先用 UTF-8 解一次。
        if (!response.isSuccessful && charset == gb18030) {
            val utf8 = bytes.toString(Charsets.UTF_8)
            if (utf8.indexOf('\uFFFD') < 0) return utf8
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
        // 站点把冒号写进 <em>：<em>原著作者：</em>，故先剥掉尾部的冒号再比。
        // 两轮：先精确匹配，避免「作者」抢先命中「原著作者」；
        // 精确无果再退回包含匹配，兼容站点给标签加其它前后缀。
        for (exact in listOf(true, false)) {
            for (p in info.select("p")) {
                val em = p.selectFirst("em") ?: continue
                val text = em.text().trim().trimEnd('：', ':', ' ', '\u3000')
                val hit = if (exact) text == label else text.contains(label)
                if (!hit) continue
                // 去掉 em 标签本身，剩下的文本即为值
                val clone = p.clone()
                clone.select("em").remove()
                // 冒号位置不固定：站点既写 <em>原著作者：</em>，也写 <em>作者</em>：，
                // 两种都要剥干净，否则值会带上开头的「：」。
                val value = clone.text()
                    .trim()
                    .trimStart('：', ':', ' ', '\u3000')
                    .trimEnd('：', ':', ' ', '\u3000')
                if (value.isNotEmpty()) return value
            }
        }
        return ""
    }

    // ------------------------------------------------------- 章节

    override fun chapterListRequest(manga: SManga): Request =
        GET(baseUrl + manga.url, headers)

    /**
     * Mihon 的 getMangaUpdate 会并发拉取详情与章节列表，而两者是同一个 URL。
     * fetchHtml 按 URL 做单飞 + 30s 缓存，两个并发调用只下载一次，避免 2 倍流量互抢。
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
        // 提取章节链接。两道排除，缺一不可：
        //  1. 按分类 slug 精确排除——分类分页是 /kanmanhua/{分类}/1.html，
        //     只用数字阈值判断，站点一旦改用小号章节 ID 就会把分类页收成章节；
        //  2. 末段 ID 必须 >= CHAPTER_ID_MIN——章节 ID 实测亿级，分类页码是个位/十位。
        val html = document.outerHtml()
        val regex = Regex("href=\"(/kanmanhua/([\\w\\-]+)/(\\d+)\\.html)\"")
        val seen = LinkedHashSet<String>()
        val chapters = ArrayList<SChapter>()
        for (m in regex.findAll(html)) {
            val path = m.groupValues[1]
            val slug = m.groupValues[2]
            if (slug in CATEGORY_SLUGS) continue
            val id = m.groupValues[3].toLongOrNull() ?: continue
            if (id < CHAPTER_ID_MIN) continue
            if (!seen.add(path)) continue
            val chapter = SChapter.create()
            chapter.name = m.groupValues[3] // 章节号作为兜底标题，避免空白标题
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

        // 图片加载由 Coil 另发请求。按图片路径登记本章 Referer，批量下载并发时不串章。
        rememberReferers(paths, chapterUrl)

        val host = resolveImageHost(chapterUrl, paths.first())

        return paths.mapIndexed { index, path ->
            Page(index, chapterUrl, host + path)
        }
    }

    override fun imageUrlParse(response: Response): String = ""

    /**
     * 登记「图片路径 → 所属章节页」。
     *
     * 整段路径都是键：章节图路径形如 /mh160tuku/{作品}/{章节}/{页码}.jpg，
     * 含章节子目录，不会跨章重名。条目上限按 60 章 × 40 页估，够一批批量下载用；
     * 超了直接清空重来——它只是 Referer 的加速表，清空只会让下一次回退到 lastChapterUrl。
     */
    private fun rememberReferers(paths: List<String>, chapterUrl: String) {
        lastChapterUrl = chapterUrl
        // 每个路径登记两份键：原始路径 + OkHttp 编码后的路径。
        // 拦截器查表用的是 req.url.encodedPath，而 picTree 里是未编码的原始路径
        // （实测含中文，如 /mh160tuku/d/<作品>_11105/...），两者不相等。
        // 只存原始路径会让查表永远落空、批量下载时静默回退到 lastChapterUrl，等于没修。
        val entries = paths.flatMap { path ->
            val encoded = runCatching {
                ("https://x.invalid" + path).toHttpUrl().encodedPath
            }.getOrNull()
            if (encoded != null && encoded != path) listOf(path, encoded) else listOf(path)
        }
        // 按章淘汰，不再整体 clear()：
        // clear() 会连带抹掉在途下载中旧章节的映射，查表 miss 后回退到已被新章节覆盖的
        // lastChapterUrl -> Referer 串章、旧章图片 415，恰是本表要防的 bug。
        // 超限时只淘汰最久未登记的那几章，在途的最近章节始终保留。
        val dropped = synchronized(refererLock) {
            val old = refererPaths.remove(chapterUrl).orEmpty()
            refererOrder.remove(chapterUrl)
            refererPaths[chapterUrl] = entries
            refererOrder.addLast(chapterUrl)
            val removed = mutableListOf<String>()
            removed.addAll(old)
            var count = refererOrder.sumOf { refererPaths[it]?.size ?: 0 }
            while (count > MAX_REFERER_ENTRIES || refererOrder.size > MAX_REFERER_CHAPTERS) {
                if (refererOrder.size == 1) {
                    // 只剩本章：只裁剪本章最旧的条目，不整章丢弃
                    val only = refererOrder.first()
                    val list = refererPaths[only] ?: break
                    val keep = list.takeLast(MAX_REFERER_ENTRIES)
                    removed.addAll(list.dropLast(keep.size))
                    count -= list.size - keep.size
                    refererPaths[only] = keep
                    break
                }
                val oldest = refererOrder.removeFirst()
                refererPaths.remove(oldest)?.let {
                    removed.addAll(it)
                    count -= it.size
                }
            }
            // 只摘「已经没有任何存活章节还持有」的键：
            // 同一路径可能被相邻章节重复登记，直接按 dropped 删除会把活映射一起抹掉。
            val live = refererPaths.values.flatten().toHashSet()
            removed.filter { it !in live }
        }
        for (key in dropped) imageReferers.remove(key)
        for (key in entries) imageReferers[key] = chapterUrl
    }

    /**
     * 图片路径对应的 Referer：优先按路径精确命中，
     * 查不到才退回图片站点换到子目录时再换回用户打开的章节。
     */
    private fun imageRefererFor(path: String): String {
        imageReferers[path]?.let { return it }
        // 调用方可能传未编码的原始路径，补一次编码查表
        val encoded = runCatching {
            ("https://x.invalid" + path).toHttpUrl().encodedPath
        }.getOrNull()
        if (encoded != null && encoded != path) imageReferers[encoded]?.let { return it }
        return lastChapterUrl.ifBlank { siteReferer }
    }

    /**
     * 探测哪台图床有图。
     *
     * 用 GET 而不是 HEAD：部分 CDN 对 HEAD 返回 405/403，会把可用主机判成不可用。
     * 响应体不读，拿到状态码即关闭，开销与 HEAD 相同。
     */
    private fun resolveImageHost(chapterUrl: String, firstPath: String): String {
        // 刚探测成功的直接复用，不做任何探测请求——否则每次开新章节都白打一次头请求。
        preferredImageHost()?.let { return it }
        synchronized(imageHostLock) {
            preferredImageHost()?.let { return it }
            val last = imageHostChoice.get()?.host
            // 上次成功的那台排前面：否则某台 CDN 失效后每章都要先撞一次失败。
            val ordered = IMAGE_HOSTS.sortedBy { if (it == last) 0 else 1 }
            for (host in ordered) {
                try {
                    val req = Request.Builder()
                        .url(host + firstPath)
                        .get()
                        .header("Referer", chapterUrl)
                        .header("User-Agent", ua)
                        .build()
                    client.newCall(req).execute().use { resp ->
                        if (resp.isSuccessful) {
                            rememberImageHost(host)
                            return host
                        }
                    }
                } catch (_: IOException) {
                    // next host
                }
            }
            // 全部探测失败也照常返回首选主机：ImageHostFallbackInterceptor 会在
            // 真正取图时在后台切换，没必要在这里让整个章节打不开。
            return ordered.first()
        }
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
            for (manga in parseRankItems(block)) {
                if (seen.add(manga.url)) mangas.add(manga)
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
     * 站点当前的 /statics/search.aspx 支持关键词与 page 分页；使用站点实际搜索结果，
     * 不再访问已返回 404 的旧字母索引。关键词放在请求 URL 中而不是共享状态，
     * 确保并发搜索/乱序响应各自解析正确。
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

        // 新模板的站内搜索页支持关键词与分页，旧的 /kanmanhua/{a-z}.html 已返回 404。
        val url = ("$baseUrl/statics/search.aspx").toHttpUrl().newBuilder()
            .addQueryParameter("key", query.trim())
            .apply { if (safePage > 1) addQueryParameter("page", safePage.toString()) }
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
        if (requestUrl.encodedPath == "/statics/search.aspx") {
            val list = document.selectFirst("div.dmList")
                ?: throw SiteChangedException("未找到搜索列表 div.dmList", requestUrl.toString())
            val mangas = parseMangaList(list.select("li")).map { toSearchManga(it) }
            val currentPage = requestUrl.queryParameter("page")?.toIntOrNull() ?: 1
            // 新搜索页的分页在 div.NewPages；只认确实指向下一页的链接。
            val hasNext = mangas.isNotEmpty() && document.select("div.NewPages a[href]").any { a ->
                a.text().trim() == "下一页" &&
                    // 用原始字符串：`$` 在普通 Kotlin 字符串里是模板前缀，
                    // 靠编译器对「$ 后不是标识符」的容错才碰巧正确，太脆。
                    PAGE_PARAM_RE.find(a.attr("href"))
                        ?.groupValues?.get(1)?.toIntOrNull() == currentPage + 1
            }
            return MangasPage(mangas, hasNext)
        }

        val lis = document.select("div.dmList li")
        if (lis.isEmpty()) {
            throw SiteChangedException("未找到分类列表 div.dmList", requestUrl.toString())
        }
        val mangas = parseMangaList(lis).map { toSearchManga(it) }
        val currentPage = Regex("/(\\d+)\\.html$").find(requestUrl.encodedPath)
            ?.groupValues?.get(1)?.toIntOrNull() ?: 1
        return MangasPage(mangas, currentPage < parseTotalPages(document))
    }

    private data class MangaListEntry(val title: String, val path: String, val thumbnail: String)

    /** 分类/搜索条目的统一解析：标题、作品路径和封面必须来自同一个 li。 */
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

    /** 把列表条目转成 SManga */
    private fun toSearchManga(item: MangaListEntry): SManga {
        val manga = SManga.create()
        manga.title = item.title
        manga.url = item.path
        manga.thumbnail_url = item.thumbnail
        return manga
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
        // 不能静默兜底到最后一组：用户选了「日排行」却拿到「欧美漫画排行」，
        // 界面上毫无提示，比直接报错更难排查。榜单数少于下拉项即视为站点改版。
        if (index >= blocks.size) {
            throw SiteChangedException(
                "榜单数量不足：下拉第 ${index + 1} 项，页面只有 ${blocks.size} 组",
                url,
            )
        }
        val block = blocks[index]
        return parseRankItems(block)
    }

    /**
     * 解析单个榜单容器内的作品条目。
     *
     * 热门页（合并全部榜单）与风云榜（取指定榜单）用的是同一份 DOM 结构，
     * 解析规则抽到这里，避免两处各改一半导致行为分叉。
     * 实测：条目是 `li a.vtip`，标题在 title 属性，封面在 i 属性上。
     */
    private fun parseRankItems(block: Element): List<SManga> =
        block.select("li a.vtip").mapNotNull { a ->
            val path = stripDomain(a.attr("href"))
            if (path.isBlank()) return@mapNotNull null
            SManga.create().apply {
                url = path
                title = a.attr("title").trim().ifEmpty { a.text().trim() }
                thumbnail_url = normalizeThumb(a.attr("i"))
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

    companion object {
        private val IMAGE_HOSTS = listOf(
            "https://mhpic5eer.tgmhfc.uk",
            "https://mhpic7ffr.tgmhfc.uk",
            "https://mhpicwwx.tgmhfc.uk",
        )

        private const val MODE_RANK = 0
        private const val MODE_CATEGORY = 1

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

        /** 章节页路径：末段是站点内部章节 ID，与分类分页的小页码区分开。 */
        private val CHAPTER_PAGE_RE = Regex("/kanmanhua/[\\w\\-]+/(\\d+)\\.html")

        /** 搜索页分页链接里的页码：`?key=x&page=2` 或 `&page=2&` 都要认。 */
        private val PAGE_PARAM_RE = Regex("""(?:[?&])page=(\d+)(?:&|$)""")

        // 详情页 30 秒：只够合并 Mihon「并发拉详情+章节」那一下，保证下拉刷新永远拿新数据。
        private const val DETAIL_CACHE_TTL_MS = 30_000L

        // 章节页 4 小时：图片清单在发布后固定，与站点 Cache-Control: max-age=14400 一致。
        // 详情页未压缩约 250KB、章节页 3KB；条目数之外再加一道字节上限兜底内存。
        private const val CHAPTER_CACHE_TTL_MS = 4 * 60 * 60 * 1000L
        private const val HTML_CACHE_MAX = 20
        private const val HTML_CACHE_MAX_BYTES = 16L * 1024 * 1024

        // 图片主机探测结果缓存：10 分钟内不重复探测
        private const val IMAGE_HOST_TTL_MS = 10 * 60 * 1000L

        // 「图片路径 → 章节页」映射上限，约合 60 章 × 40 页，够一批批量下载用。
        private const val MAX_REFERER_ENTRIES = 2400

        // 同时最多保留多少章。每章约 60 页 x 2 键 = 120 键，20 章正好压在 2400 上限内；
        // 按章整体淘汰而不是整体 clear()，保证在途下载的最近章节始终有映射。
        private const val MAX_REFERER_CHAPTERS = 20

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
         * 已知的分类 slug 全集：章节兜底正则据此排除分类分页链接。
         * 与 [CATEGORY_PATHS] 同源，再补上站点在用的单页入口与分类页里出现过的其它 slug。
         */
        private val CATEGORY_SLUGS: Set<String> = buildSet {
            addAll(CATEGORY_PATHS)
            addAll(listOf("zaixian_lianzai", "zaixian_wanjie", "zaixian_hit", "zaixian_recent"))
        }

    }

    /** 已探测可用的图片主机及探测时间 */
    /**
     * 探测得出的图片主机 + 探测时刻。
     *
     * 两件事必须原子绑定：分成两个 @Volatile 字段时读者可能拿到
     * 「新主机 + 旧时间」而多探一次，或「旧主机 + 新时间」而在 10 分钟内
     * 一直沿用一台已经失效的 CDN。
     */
    private data class ImageHostChoice(val host: String, val at: Long)

    private val imageHostChoice = java.util.concurrent.atomic.AtomicReference<ImageHostChoice?>(null)

    /** 探测串行化，避免并发开章时互相覆盖探测结果。 */
    private val imageHostLock = Any()

    /** 命中 TTL 内才会返回；过期返回 null，让调用方重新探测。 */
    private fun preferredImageHost(): String? {
        val choice = imageHostChoice.get() ?: return null
        return if (System.currentTimeMillis() - choice.at < IMAGE_HOST_TTL_MS) choice.host else null
    }

    private fun rememberImageHost(host: String) {
        imageHostChoice.set(ImageHostChoice(host, System.currentTimeMillis()))
    }

    /**
     * 单飞 + 分档缓存。只有详情页与章节页走这里（搜索/榜单/最新由各自的 *Parse
     * 直接读 response），所以缓存只需覆盖这两类 URL。
     *
     * 两档 TTL 的依据是「页面内容会不会变」，不是站点声明的 max-age：
     *
     * - **详情页**（`/kanmanhua/{id}/`）：它的章节列表会随站点更新而变，而 Mihon 的
     *   下拉刷新走的正是 `fetchMangaDetails` / `fetchChapterList`，两者命中同一 URL。
     *   给长缓存会让「刷新」变成读旧数据——新更的章节不出现，用户会以为没更新。
     *   故只缓存 30 秒：刚好盖住 Mihon 并发拉详情+章节那一下，刷新永远拿得到新内容。
     * - **章节页**（`/kanmanhua/{id}/{章节ID}.html`）：图片清单在章节发布后就固定了，
     *   重看同一章不必再下载，按站点声明的 max-age=14400 缓存 4 小时。
     */
    private val htmlLocks = ConcurrentHashMap<String, Any>()
    private val htmlCache = ConcurrentHashMap<String, Pair<Long, String>>()

    private fun htmlTtl(url: String): Long {
        val path = runCatching { url.toHttpUrl().encodedPath }.getOrNull()
            ?: return DETAIL_CACHE_TTL_MS
        val m = CHAPTER_PAGE_RE.find(path) ?: return DETAIL_CACHE_TTL_MS
        val id = m.groupValues[1].toLongOrNull() ?: return DETAIL_CACHE_TTL_MS
        return if (id >= CHAPTER_ID_MIN) CHAPTER_CACHE_TTL_MS else DETAIL_CACHE_TTL_MS
    }

    private fun fetchHtml(url: String): String {
        val key = url.trimEnd('/')
        val ttl = htmlTtl(key)
        val existing = htmlLocks[key]
        val lock = existing ?: run {
            val newLock = Any()
            htmlLocks.putIfAbsent(key, newLock) ?: newLock
        }
        synchronized(lock) {
            val cached = htmlCache[key]
            if (cached != null && System.currentTimeMillis() - cached.first < ttl) {
                return cached.second
            }
            val html = try {
                client.newCall(GET(url, headers)).execute().use { readHtml(it) }
            } catch (e: SocketTimeoutException) {
                throw Exception("请求超时：请切换 Wi-Fi/移动数据后重试（$url）", e)
            }
            htmlCache[key] = System.currentTimeMillis() to html
            prune(htmlCache, HTML_CACHE_MAX, HTML_CACHE_MAX_BYTES)
            pruneLocks(key)
            return html
        }
    }

    /**
     * 锁对象只用于合并同一 URL 的并发请求，缓存命中后就不再需要。
     * 每访问一个新 URL 都会新建锁，不回收就会随浏览历史无限增长（旧版即有此泄漏）。
     * 只清理「已经不在缓存里」的锁：正在下载的 URL 若被误删，最多让两个请求各自下载一次，
     * 不会破坏正确性。
     */
    private fun pruneLocks(currentKey: String) {
        if (htmlLocks.size <= HTML_CACHE_MAX * 2) return
        htmlLocks.keys
            .filter { it != currentKey && !htmlCache.containsKey(it) }
            .forEach { htmlLocks.remove(it) }
    }

    /**
     * 超量时按写入时间从旧到新淘汰，让常用详情页留在缓存里。
     * 同时兜住内存：详情页未压缩可达 250KB，条目数没超时也可能吃光内存。
     * 字节数按 Java String 每字符 2 字节估算。
     */
    private fun prune(
        cache: ConcurrentHashMap<String, Pair<Long, String>>,
        max: Int,
        maxBytes: Long,
    ) {
        val bytes = cache.values.sumOf { it.second.length.toLong() * 2 }
        if (cache.size <= max && bytes <= maxBytes) return
        val ordered = cache.entries.sortedBy { it.value.first }
        var size = cache.size
        var total = bytes
        for (entry in ordered) {
            if (size <= max && total <= maxBytes) break
            cache.remove(entry.key)
            size--
            total -= entry.value.second.length.toLong() * 2
        }
    }

    /**
     * 插件侧“直连优先”的传输层兜底。
     *
     * - 普通 HTTP/SOCKS 代理：已由 [baseClient] 的 `Proxy.NO_PROXY` 绕过；
     * - VPN/TUN：检测到当前网络是 VPN 时，尝试找出一个可用的非 VPN 底层网络，
     *   用该网络的 SocketFactory + DNS 单独执行请求；
     * - VPN 下无法建立底层直连（VPN 未允许 bypass、系统限制）时，直接抛出明确错误，
     *   不再回退到可能经过代理的默认链路；非 VPN 环境不受影响。
     *
     * 只有 VPN 应用调用过 `VpnService.Builder.allowBypass()`，系统才允许普通 App
     * 绑定到其他网络；插件无法替 VPN 应用打开这个开关。
     */
    private data class DirectRoute(val vpnActive: Boolean, val client: OkHttpClient?)

    private class DirectNetworkInterceptor(
        private val baseClient: OkHttpClient,
    ) : Interceptor {
        @Volatile
        private var disabledUntil = 0L

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val route = runCatching { DirectNetworkRouter.resolve(baseClient) }.getOrNull()
                ?: return chain.proceed(request)
            if (!route.vpnActive) return chain.proceed(request)
            if (System.currentTimeMillis() < disabledUntil) {
                throw vpnDirectError(null)
            }
            val direct = route.client ?: throw vpnDirectError(null)
            // 直连是另一个 Call 对象，Mihon 取消下载时取消不到它，线程会一直占着
            // 直到连接/读取超时。执行前先查一次取消状态，并给直连 client 设总时长上限
            // （callTimeout），保证取消后最多再占用 30 秒而不是无限期。
            if (runCatching { chain.call().isCanceled() }.getOrDefault(false)) {
                throw IOException("Canceled", null)
            }
            return try {
                direct.newCall(request).execute()
            } catch (e: Exception) {
                // 直连尝试失败（VPN 不允许 bypass、底层网络切换等）：冷却 30 秒并明确报错，不回退代理链路。
                disabledUntil = System.currentTimeMillis() + DIRECT_RETRY_COOLDOWN_MS
                throw vpnDirectError(e)
            }
        }

        private fun vpnDirectError(cause: Throwable?): IOException = IOException(
            "VPN 下无法建立直连：当前站点仅支持国内直连，请在 VPN/代理中允许 Mihon 绕过 VPN，或关闭 VPN 后重试",
            cause,
        )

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

        /**
         * 反射拿不到 Context 时的重试冷却：VPN 接管/恢复会改变结果，不能一次失败就永久放弃。
         * 原值 60s 太长——冷启动第一次探测失败后，用户要干等一分钟才会重试，
         * 表现为「第一次进去很慢/超时，第二次才好」。15s 足够避开每请求白扫，又不至于卡死。
         */
        private const val CONTEXT_RETRY_COOLDOWN_MS = 15_000L

        @Volatile
        private var appContext: Context? = null

        @Volatile
        private var contextResolved = false

        /** 反射找不到 Context 时的重试冷却，避免每个请求都白扫一遍拦截器。 */
        @Volatile
        private var nextContextAttemptAt = 0L

        private val clients = ConcurrentHashMap<Network, OkHttpClient>()

        /** 每个直连 client 的最后使用序号（自增计数器，等价于「最后使用时刻」且不受系统时钟回拨影响） */
        private val clientLastUsed = ConcurrentHashMap<Network, Long>()

        private val useCounter = java.util.concurrent.atomic.AtomicLong()

        private fun touch(network: Network) {
            clientLastUsed[network] = useCounter.incrementAndGet()
        }

        /**
         * 淘汰最久未使用的直连 client。
         *
         * 不能拿 `clients.keys.firstOrNull`：ConcurrentHashMap 的迭代顺序既不保证插入序
         * 也不保证访问序，等于随机丢一个连接池，正在下载的章节会被顺手清掉。
         * 按最后使用序号淘汰，命中率最高。
         *
         * @return 是否真的移除了一个 client（没有可淘汰对象时返回 false）
         */
        private fun evictLeastRecentlyUsed(exclude: Network): OkHttpClient? {
            val victim = clientLastUsed.entries
                .asSequence()
                .filter { it.key != exclude }
                .minByOrNull { it.value }
                ?.key
                ?: clients.keys.firstOrNull { it != exclude }
                ?: return null
            // 先摘 clients 再摘 clientLastUsed：反过来时，两条语句之间若有人 touch(victim)
            // 会把已淘汰的键写回 clientLastUsed，留下「有记录、无 client」的僵尸键，
            // 下次淘汰选中它时 clients.remove 返回 null、容量没降。
            val removed = clients.remove(victim)
            clientLastUsed.remove(victim)
            return removed
        }

        @Suppress("DEPRECATION")
        fun resolve(baseClient: OkHttpClient): DirectRoute {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return DirectRoute(false, null)
            val context = resolveContext(baseClient) ?: return DirectRoute(false, null)
            val cm = connectivityManager(context) ?: return DirectRoute(false, null)
            val active = cm.activeNetwork ?: return DirectRoute(false, null)
            val activeCaps = cm.getNetworkCapabilities(active) ?: return DirectRoute(false, null)

            // 只有当前流量确实被 VPN 接管时才尝试底层网络；否则默认链路本身就是直连。
            val activeIsVpn = activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
                !activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            if (!activeIsVpn) return DirectRoute(false, null)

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
            }.getOrNull() ?: return DirectRoute(true, null)

            clients[direct]?.let {
                touch(direct)
                return DirectRoute(true, it)
            }
            synchronized(this) {
                clients[direct]?.let {
                    touch(direct)
                    return DirectRoute(true, it)
                }
                val directClient = runCatching {
                    val builder = baseClient.newBuilder()
                    // 直连 client 只负责传输层；外层拦截器已经处理 Referer/重试/图片主机切换。
                    builder.interceptors().clear()
                    builder.socketFactory(direct.socketFactory)
                        .dns(DirectNetworkDns(direct))
                        .proxy(Proxy.NO_PROXY)
                        .connectionPool(ConnectionPool(8, 5, TimeUnit.MINUTES))
                        // 直连 client 由 baseClient.newBuilder() 继承来，默认会带上
                        // 30 秒心跳。直连池最多 4 个、每个 8 条连接，全在心跳等于
                        // 移动网络持续射频唤醒；这里显式关掉。
                        .pingInterval(0, TimeUnit.SECONDS)
                        // 兜底上限：外层取消传不进来，靠它保证线程最终释放。
                        .callTimeout(30, TimeUnit.SECONDS)
                        .build()
                }.getOrNull() ?: return DirectRoute(true, null)

                // 每次只新增一个 client，淘汰一个就够；没有可淘汰对象时 evict 返回 false。
                val evicted = if (clients.size >= MAX_CLIENTS) {
                    evictLeastRecentlyUsed(direct)
                } else {
                    null
                }
                clients[direct] = directClient
                touch(direct)
                // evictAll() 会关 socket 可能阻塞 I/O，放到锁外执行。
                evicted?.connectionPool?.evictAll()
                return DirectRoute(true, directClient)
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
            if (System.currentTimeMillis() < nextContextAttemptAt) return null
            synchronized(this) {
                appContext?.let { return it }
                if (contextResolved) return null
                if (System.currentTimeMillis() < nextContextAttemptAt) return null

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
                // 只有真正拿到 Context 才置位。以前无论成败都置 true，
                // 首次反射失败后直连能力永久失效，只能重启进程。
                if (appContext != null) {
                    contextResolved = true
                } else {
                    nextContextAttemptAt = System.currentTimeMillis() + CONTEXT_RETRY_COOLDOWN_MS
                }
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
        /** 按图片路径取所属章节页：批量下载并发时不串章。 */
        private val refererFor: (String) -> String,
    ) : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val req = chain.request()
            if (isSiteHost(req.url.host, siteHost)) {
                return chain.proceed(req)
            }
            val referer = if (req.url.host in imageHosts) {
                refererFor(req.url.encodedPath).ifBlank { siteReferer }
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
     * 页面 GET 的瞬时超时最多再试一次；既有 HTTP 5xx 重试逻辑不变。
     * 图片交给图床切换处理，HEAD 探测与非幂等请求均不在这里重试。
     */
    private class RetryInterceptor(private val siteHost: String) : Interceptor {
        /**
         * 进程启动后的第一次页面请求要额外付 DNS 解析、TLS 握手、VPN/直连探测的代价，
         * 热路径的 10s connectTimeout 在冷启动时会擦边失败，表现为「装好第一次超时」。
         * 这里只给第一次请求放宽，之后立刻回到正常口径，不拖慢日常使用。
         */
        private val coldStartPending = java.util.concurrent.atomic.AtomicBoolean(true)

        /**
         * 最近若干次请求的耗时摘要，用于失败时把证据直接写进异常消息。
         *
         * 为什么不用 android.util.Log：用户拿不到 logcat，报告「第一次很慢」时只能凭感觉；
         * 而异常消息会被 Mihon 直接显示在界面上，用户截个图就能把真实耗时带回来。
         * 只保留最近几次，避免内存无界增长。
         */
        private val recentTimings = ArrayDeque<String>()

        override fun intercept(chain: Interceptor.Chain): Response {
            val req = chain.request()
            if (req.method != "GET") return chain.proceed(req)

            // 图片不做 HTTP 重试：ImageHostFallbackInterceptor 本来就会换主机重试，
            // 两层叠加时单张图片最坏 3 主机 x 2 次 = 6 个请求，既慢又容易被 CDN 限流。
            // 图片失败交给上层（Coil）统一处理。
            val isPage = isSiteHost(req.url.host, siteHost)
            if (!isPage) return chain.proceed(req)
            val maxRetries = PAGE_MAX_RETRIES
            val baseDelay = PAGE_BACKOFF_MS
            var timeoutRetries = 0
            fun proceedWithTimeoutRetry(): Response {
                while (true) {
                    val cold = coldStartPending.get()
                    val started = System.nanoTime()
                    try {
                        val timed = if (coldStartPending.compareAndSet(true, false)) {
                            chain.withConnectTimeout(COLD_START_CONNECT_TIMEOUT_S, TimeUnit.SECONDS)
                                .withReadTimeout(COLD_START_READ_TIMEOUT_S, TimeUnit.SECONDS)
                        } else {
                            chain
                        }
                        val result = timed.proceed(req)
                        recordTiming(req, started, cold, "ok ${result.code}")
                        return result
                    } catch (e: SocketTimeoutException) {
                        recordTiming(req, started, cold, "timeout")
                        if (!isPage) throw e
                        if (timeoutRetries >= PAGE_TIMEOUT_RETRIES) {
                            throw SocketTimeoutException(
                                "站点页面直连超时（${req.url}）：已重试一次，请确认当前网络能直连原站。" +
                                    "耗时明细：${timingReport()}",
                            ).apply { initCause(e) }
                        }
                        timeoutRetries++
                        Thread.sleep(PAGE_TIMEOUT_BACKOFF_MS)
                    } catch (e: IOException) {
                        recordTiming(req, started, cold, "io ${e.javaClass.simpleName}")
                        throw e
                    }
                }
            }

            var response = proceedWithTimeoutRetry()
            var attempt = 0
            while (!response.isSuccessful && response.code >= 500 && attempt < maxRetries) {
                // 先关闭旧响应，再退避重试
                response.close()
                Thread.sleep(baseDelay shl attempt)
                attempt++
                response = proceedWithTimeoutRetry()
            }
            return response
        }

        private fun recordTiming(req: Request, startedNanos: Long, cold: Boolean, outcome: String) {
            val ms = (System.nanoTime() - startedNanos) / 1_000_000
            val tag = if (cold) "冷启动" else "热"
            val line = "${req.url.encodedPath} ${ms}ms($tag,$outcome)"
            synchronized(recentTimings) {
                recentTimings.addLast(line)
                while (recentTimings.size > MAX_TIMING_RECORDS) recentTimings.removeFirst()
            }
        }

        /** 把最近几次请求耗时拼成一行，供异常消息直接展示。 */
        private fun timingReport(): String = synchronized(recentTimings) {
            if (recentTimings.isEmpty()) "无记录" else recentTimings.joinToString(" | ")
        }

        companion object {
            private const val PAGE_MAX_RETRIES = 2
            private const val PAGE_BACKOFF_MS = 800L
            private const val PAGE_TIMEOUT_RETRIES = 1
            private const val PAGE_TIMEOUT_BACKOFF_MS = 350L
            // withConnectTimeout / withReadTimeout 的入参是 Int，单位由 TimeUnit 决定。
            private const val COLD_START_CONNECT_TIMEOUT_S = 30
            private const val COLD_START_READ_TIMEOUT_S = 30
            private const val MAX_TIMING_RECORDS = 6
        }
    }
}
