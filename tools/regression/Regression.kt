package eu.kanade.tachiyomi.extension.zh.laimanhua

import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import okhttp3.Call
import okhttp3.Connection
import okhttp3.Headers
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.net.SocketTimeoutException
import java.nio.charset.Charset
import java.util.concurrent.TimeUnit

/**
 * JVM regression for LaiManHua.kt. No Android UI and no network:
 * fixtures are saved GB18030 pages, stubs replace extensions-lib/android classes.
 */
object Regression {
    private val gb18030: Charset = Charset.forName("GB18030")
    private var passed = 0
    private var failed = 0

    private class Harness {
        private val source = LaiManHua()

        val client get() = source.client

        private fun invoke(name: String, types: Array<Class<*>>, vararg args: Any?): Any? =
            LaiManHua::class.java.getDeclaredMethod(name, *types).apply { isAccessible = true }
                .invoke(source, *args)

        fun request(
            page: Int,
            query: String = "",
            filters: FilterList = FilterList(),
        ): Request = invoke(
            "searchMangaRequest",
            arrayOf(Int::class.javaPrimitiveType!!, String::class.java, FilterList::class.java),
            page,
            query,
            filters,
        ) as Request

        fun parse(response: Response) = invoke(
            "searchMangaParse",
            arrayOf(Response::class.java),
            response,
        ) as eu.kanade.tachiyomi.source.model.MangasPage

        fun latestRequest(page: Int) = invoke(
            "latestUpdatesRequest",
            arrayOf(Int::class.javaPrimitiveType!!),
            page,
        ) as Request

        fun latestParse(response: Response) = invoke(
            "latestUpdatesParse",
            arrayOf(Response::class.java),
            response,
        ) as eu.kanade.tachiyomi.source.model.MangasPage

        fun popularParse(response: Response) = invoke(
            "popularMangaParse",
            arrayOf(Response::class.java),
            response,
        ) as eu.kanade.tachiyomi.source.model.MangasPage

        fun chaptersParse(response: Response) = invoke(
            "chapterListParse",
            arrayOf(Response::class.java),
            response,
        ) as List<eu.kanade.tachiyomi.source.model.SChapter>

        fun pagesParse(response: Response) = invoke(
            "pageListParse",
            arrayOf(Response::class.java),
            response,
        ) as List<eu.kanade.tachiyomi.source.model.Page>

        fun detailsParse(response: Response) = invoke(
            "mangaDetailsParse",
            arrayOf(Response::class.java),
            response,
        ) as SManga

        fun strip(value: String) =
            invoke("stripDomain", arrayOf(String::class.java), value) as String

        fun readHtml(response: Response) =
            invoke("readHtml", arrayOf(Response::class.java), response) as String

        fun decodeBody(bytes: ByteArray, response: Response) =
            invoke(
                "decodeBody",
                arrayOf(ByteArray::class.java, Response::class.java),
                bytes,
                response,
            ) as String

        @Suppress("UNCHECKED_CAST")
        fun locks(): java.util.concurrent.ConcurrentHashMap<String, Any> =
            LaiManHua::class.java.getDeclaredField("htmlLocks")
                .apply { isAccessible = true }
                .get(source) as java.util.concurrent.ConcurrentHashMap<String, Any>

        fun pruneLocks(key: String) = invoke(
            "pruneLocks",
            arrayOf(String::class.java),
            key,
        )

        @Suppress("UNCHECKED_CAST")
        fun prune(
            cache: MutableMap<String, Pair<Long, String>>,
            max: Int,
            maxBytes: Long = Long.MAX_VALUE,
        ) = invoke(
            "prune",
            arrayOf(
                java.util.concurrent.ConcurrentHashMap::class.java,
                Int::class.javaPrimitiveType!!,
                Long::class.javaPrimitiveType!!,
            ),
            cache,
            max,
            maxBytes,
        )

        fun requestWithMode(page: Int, mode: Int, rank: Int = 0, category: Int = 0): Request {
            val filters = invoke("getFilterList", emptyArray()) as FilterList
            (filters[1] as eu.kanade.tachiyomi.source.model.Filter.Select<*>).state = mode
            (filters[2] as eu.kanade.tachiyomi.source.model.Filter.Select<*>).state = rank
            (filters[3] as eu.kanade.tachiyomi.source.model.Filter.Select<*>).state = category
            return request(page, filters = filters)
        }

        fun htmlTtl(url: String): Long =
            invoke("htmlTtl", arrayOf(String::class.java), url) as Long

        fun refererFor(path: String): String =
            invoke("imageRefererFor", arrayOf(String::class.java), path) as String

        @Suppress("UNCHECKED_CAST")
        fun rememberReferers(paths: List<String>, chapterUrl: String) = invoke(
            "rememberReferers",
            arrayOf(List::class.java, String::class.java),
            paths,
            chapterUrl,
        )

        fun rankBlock(html: String, index: Int) = invoke(
            "parseRankBlock",
            arrayOf(
                org.jsoup.nodes.Document::class.java,
                Int::class.javaPrimitiveType!!,
                String::class.java,
            ),
            org.jsoup.Jsoup.parse(html),
            index,
            "https://www.laimanhua88.com/kanmanhua/zaixian_hit.html",
        ) as List<SManga>

        fun infoValue(document: org.jsoup.nodes.Document, label: String) = invoke(
            "extractInfoValue",
            arrayOf(org.jsoup.nodes.Document::class.java, String::class.java),
            document,
            label,
        ) as String

        @Suppress("UNCHECKED_CAST")
        fun chapters(document: org.jsoup.nodes.Document, url: String): List<SChapter> = invoke(
            "parseChapters",
            arrayOf(org.jsoup.nodes.Document::class.java, String::class.java),
            document,
            url,
        ) as List<SChapter>

        fun picTree(document: org.jsoup.nodes.Document, url: String) = invoke(
            "extractPicTree",
            arrayOf(org.jsoup.nodes.Document::class.java, String::class.java),
            document,
            url,
        ) as String
    }

    /** Minimal OkHttp chain for the image-host fallback test. */
    private class FakeChain(
        private val req: Request,
        /** 记录被拦截器改写后的超时，用来证明冷启动放宽真的生效。 */
        val timeoutLog: MutableList<Pair<Int, Int>>? = null,
        private val handler: (Request) -> Response,
    ) : Interceptor.Chain {
        override fun request(): Request = req
        override fun proceed(request: Request): Response = handler(request)
        override fun connection(): Connection? = null
        override fun call(): Call = throw UnsupportedOperationException("not used")
        override fun connectTimeoutMillis(): Int = 0
        override fun withConnectTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain {
            timeoutLog?.add(timeout to unit.toSeconds(timeout.toLong()).toInt())
            return this
        }
        override fun readTimeoutMillis(): Int = 0
        override fun withReadTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
        override fun writeTimeoutMillis(): Int = 0
        override fun withWriteTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
    }

    private fun response(
        request: Request,
        html: String,
        code: Int = 200,
        headers: Headers = Headers.Builder().build(),
    ): Response = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("TEST")
        .headers(headers)
        .body(html.toByteArray(gb18030).toResponseBody(null))
        .build()

    private fun responseRaw(
        request: Request,
        bytes: ByteArray,
        code: Int = 200,
        headers: Headers = Headers.Builder().build(),
    ): Response = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("TEST")
        .headers(headers)
        .body(bytes.toResponseBody(null))
        .build()

    private fun check(name: String, block: () -> Unit) {
        try {
            block()
            passed++
            println("PASS $name")
        } catch (t: Throwable) {
            failed++
            val cause = if (t is java.lang.reflect.InvocationTargetException) t.targetException else t
            println("FAIL $name -> ${cause.javaClass.name}: ${cause.message}")
            cause.stackTrace.take(4).forEach { println("  $it") }
        }
    }

    /** Unwraps the InvocationTargetException introduced by reflection. */
    private fun thrown(block: () -> Unit): Throwable {
        try {
            block()
        } catch (t: Throwable) {
            return if (t is java.lang.reflect.InvocationTargetException) t.targetException else t
        }
        throw AssertionError("expected an exception")
    }

    /**
     * 读扩展源码文本，用于盯源码结构的用例。
     *
     * 路径优先取 -Dlmh.src；没传就从工作目录向上找「src/main/kotlin/.../LaiManHua.kt」，
     * 保证 run.ps1 与 run.sh（CI 走后者）行为一致，不依赖谁记得加参数。
     */
    private fun sourceText(): String {
        val explicit = System.getProperty("lmh.src")
        val rel = java.io.File(
            "src/main/kotlin/eu/kanade/tachiyomi/extension/zh/laimanhua/LaiManHua.kt",
        )
        val src = if (explicit != null) {
            java.io.File(explicit)
        } else {
            var dir = java.io.File(".").absoluteFile
            var found: java.io.File? = null
            while (dir != null) {
                val candidate = java.io.File(dir, rel.path)
                if (candidate.isFile) { found = candidate; break }
                dir = dir.parentFile
            }
            found
        }
        require(src != null && src.isFile) { "找不到源码文件 LaiManHua.kt" }
        return src.readText(Charsets.UTF_8)
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val live = java.io.File(args.getOrElse(0) { "." })
        val category = live.resolve("live-category-1.html").readBytes().toString(gb18030)
        val recent = live.resolve("live-recent.html").readBytes().toString(gb18030)
        val detail = live.resolve("live-detail.html").readBytes().toString(gb18030)
        val chapter = live.resolve("live-chapter.html").readBytes().toString(gb18030)
        val rank = live.resolve("live-rank.html").readBytes().toString(gb18030)
        val yiren1 = live.resolve("live-search-yiren-1.html").readBytes()
        val yiren2 = live.resolve("live-search-yiren-2.html").readBytes()
        val douluoSearch = live.resolve("live-search-douluo.html").readBytes()
        val emptySearch = live.resolve("live-search-empty.html").readBytes()
        val utf8Headers = Headers.Builder().add("Content-Type", "text/html; charset=utf-8").build()
        val filters = FilterList()

        check("latest uses real recent page") {
            val h = Harness()
            require(h.latestRequest(1).url.toString().endsWith("/zaixian_recent.html"))
            val p = h.latestParse(response(h.latestRequest(1), recent))
            require(p.mangas.size == 100) { "size=${p.mangas.size}" }
            require(p.mangas.first().title == "\u5355\u5237\u4e4b\u738b")
            require(p.mangas.first().url == "/kanmanhua/danshuazhiwang/")
            require(p.mangas.first().thumbnail_url!!.contains("miyeye.cn"))
            require(!p.hasNextPage)
        }
        check("search query and page are sent to live endpoint") {
            val h = Harness()
            val r1 = h.request(1, "\u4e00\u4eba", filters)
            val r2 = h.request(2, "\u4e00\u4eba", filters)
            require(r1.url.encodedPath == "/statics/search.aspx" && r1.url.fragment == null)
            require(r1.url.queryParameter("key") == "\u4e00\u4eba" && r1.url.queryParameter("page") == null)
            require(r2.url.queryParameter("key") == "\u4e00\u4eba" && r2.url.queryParameter("page") == "2")
            require(h.request(1, " \u6597\u7f57\u5927\u9646 ").url.queryParameter("key") == "\u6597\u7f57\u5927\u9646")
            val rankRequest = h.requestWithMode(1, 0, rank = 2)
            require(rankRequest.url.query == null && rankRequest.url.fragment == "rank=2")
        }
        check("search yi ren first page uses live UTF-8 results") {
            val h = Harness()
            val r = h.request(1, "\u4e00\u4eba", filters)
            val p = h.parse(responseRaw(r, yiren1, headers = utf8Headers))
            require(p.mangas.size == 30) { "size=${p.mangas.size}" }
            require(p.mangas[0].title == "\u4e00\u4eba\u4e4b\u4e0b\uff08\u5f02\u4eba\uff09") {
                "title=${p.mangas[0].title}"
            }
            require(p.mangas[0].url == "/kanmanhua/25470/") { "url=${p.mangas[0].url}" }
            require(p.mangas[0].thumbnail_url!!.contains("p.miyeye.cn"))
            require(p.hasNextPage)
        }
        check("search yi ren second page terminates") {
            val h = Harness()
            val r = h.request(2, "\u4e00\u4eba", filters)
            val p = h.parse(responseRaw(r, yiren2, headers = utf8Headers))
            require(p.mangas.size == 13 && !p.hasNextPage) {
                "size=${p.mangas.size} next=${p.hasNextPage}"
            }
        }
        check("search with no match returns empty first page") {
            val h = Harness()
            val r = h.request(1, "\u4e0d\u5b58\u5728\u7684\u6f2b\u753b\u6d4b\u8bd5\u8bcd", filters)
            val p = h.parse(responseRaw(r, emptySearch, headers = utf8Headers))
            require(p.mangas.isEmpty() && !p.hasNextPage) {
                "size=${p.mangas.size} next=${p.hasNextPage}"
            }
        }
        check("search douluo uses live results without pagination") {
            val h = Harness()
            val r = h.request(1, "\u6597\u7f57\u5927\u9646", filters)
            val p = h.parse(responseRaw(r, douluoSearch, headers = utf8Headers))
            require(p.mangas.size == 12 && !p.hasNextPage) { "size=${p.mangas.size} next=${p.hasNextPage}" }
            require(p.mangas.any { it.title == "\u6597\u7f57\u5927\u96462\u7edd\u4e16\u5510\u95e8" && it.url == "/kanmanhua/11140/" })
        }
        check("category current page resets rank") {
            val h = Harness()
            h.request(1, "\u6597", filters)
            val r = h.requestWithMode(1, 1)
            val p = h.parse(response(r, category))
            require(p.mangas.size == 30) { "size=${p.mangas.size}" }
            require(p.hasNextPage)
        }
        check("rank uses selected block") {
            val h = Harness()
            val r = h.requestWithMode(1, 0, rank = 1)
            val p = h.parse(response(r, rank))
            require(p.mangas.size == 15)
        }
        check("two out-of-order searches keep own query") {
            val h = Harness()
            val first = h.request(1, "\u4e00\u4eba", filters)
            val other = h.request(1, "\u6597\u7f57\u5927\u9646", filters)
            val pOther = h.parse(responseRaw(other, douluoSearch, headers = utf8Headers))
            val pFirst = h.parse(responseRaw(first, yiren1, headers = utf8Headers))
            require(pOther.mangas.any { it.url == "/kanmanhua/11140/" })
            require(pFirst.mangas.any { it.url == "/kanmanhua/25470/" })
            require(first.url.queryParameter("key") == "\u4e00\u4eba")
            require(other.url.queryParameter("key") == "\u6597\u7f57\u5927\u9646")
        }
        check("two out-of-order ranks keep own selection") {
            val h = Harness()
            val r1 = h.requestWithMode(1, 0, rank = 0)
            val r2 = h.requestWithMode(1, 0, rank = 1)
            val p2 = h.parse(response(r2, rank))
            val p1 = h.parse(response(r1, rank))
            val rankDoc = org.jsoup.Jsoup.parse(rank)
            val t1 = rankDoc.select("div.allTop")[0].select("li a.vtip").first()!!.attr("title")
            val t2 = rankDoc.select("div.allTop")[1].select("li a.vtip").first()!!.attr("title")
            require(t1 != t2 && p1.mangas.first().title == t1 && p2.mangas.first().title == t2)
        }
        check("repeated search page is idempotent") {
            val h = Harness()
            val r1 = h.request(1, "\u4e00\u4eba", filters)
            val r2 = h.request(1, "\u4e00\u4eba", filters)
            require(r1.url == r2.url)
            val a = h.parse(responseRaw(r1, yiren1, headers = utf8Headers))
            val b = h.parse(responseRaw(r2, yiren1, headers = utf8Headers))
            require(a.mangas.map { it.url } == b.mangas.map { it.url })
        }
        check("new search cannot invalidate previous response") {
            val h = Harness()
            val old = h.request(1, "\u4e00\u4eba", filters)
            val new = h.request(1, "\u6597\u7f57\u5927\u9646", filters)
            val p = h.parse(responseRaw(old, yiren1, headers = utf8Headers))
            require(p.mangas.any { it.url == "/kanmanhua/25470/" })
            require(h.parse(responseRaw(new, douluoSearch, headers = utf8Headers))
                .mangas.any { it.url == "/kanmanhua/11140/" })
        }
        check("URL normalization and host boundary") {
            val h = Harness()
            require(h.strip("https://laimanhua88.com/kanmanhua/11105/?x=1") == "/kanmanhua/11105/?x=1")
            require(h.strip("https://[bad/") == "")
            require(h.strip("https://laimanhua88.com") == "")
            val companion = LaiManHua.Companion
            val ref = companion.javaClass
                .getDeclaredMethod("isSiteHost", String::class.java, String::class.java)
                .apply { isAccessible = true }
            val host = "www.laimanhua88.com"
            val actual = listOf(host, "m.laimanhua88.com", "evilwww.laimanhua88.com")
                .map { ref.invoke(companion, it, host) as Boolean }
            require(actual == listOf(true, false, false)) { "hostResults=$actual" }
        }
        check("live search includes middle-of-title matches") {
            val h = Harness()
            val r = h.request(1, "\u4e00\u4eba", filters)
            val p = h.parse(responseRaw(r, yiren1, headers = utf8Headers))
            require(p.mangas.any {
                it.title.contains("\u6211\u4e00\u4eba\u5373\u5929\u707e") &&
                    it.url == "/kanmanhua/quanminwanglingzhaohuanshiwoyirenjitianzai/"
            })
        }
        check("popular merges all rank blocks") {
            val h = Harness()
            val r = Request.Builder()
                .url("https://www.laimanhua88.com/kanmanhua/zaixian_hit.html")
                .build()
            val p = h.popularParse(response(r, rank))
            require(p.mangas.size == 208) { "size=${p.mangas.size}" }
        }
        check("detail and chapters") {
            val h = Harness()
            val r = Request.Builder()
                .url("https://www.laimanhua88.com/kanmanhua/11105/")
                .build()
            val d = h.detailsParse(response(r, detail))
            require(d.title == "\u6597\u7834\u82cd\u7a79")
            val c = h.chaptersParse(response(r, detail))
            require(c.size == 626) { "size=${c.size}" }
        }
        check("page list decodes current picTree") {
            val h = Harness()
            val r = Request.Builder()
                .url("https://www.laimanhua88.com/kanmanhua/11105/1806104891.html")
                .build()
            val p = h.pagesParse(response(r, chapter))
            require(p.size == 23) { "size=${p.size}" }
            require(p.first().imageUrl!!.endsWith("/0001.jpg"))
        }
        check("new qTcms chapter images") {
            val h = Harness()
            val r = Request.Builder()
                .url("https://www.laimanhua88.com/kanmanhua/11140/2014086.html")
                .build()
            val bytes = live.resolve("live-chapter-new.html").readBytes()
            val headers = Headers.Builder()
                .add("Content-Type", "text/html; charset=utf-8")
                .build()
            val p = h.pagesParse(responseRaw(r, bytes, headers = headers))
            require(p.size == 17) { "size=${p.size}" }
            require(p.first().imageUrl!!.endsWith("/0001.jpg")) { "first=${p.first().imageUrl}" }
        }

        // ---- error classification -------------------------------------------------

        check("cloudflare 403 is classified") {
            val h = Harness()
            val req = Request.Builder().url("https://www.laimanhua88.com/kanmanhua/x/").build()
            val e = thrown {
                h.readHtml(response(req, "<html>Just a moment...</html>", code = 403))
            }
            require(e is CloudflareChallengeException) {
                "e=${e.javaClass.name}: ${e.message}"
            }
        }
        check("site 5xx is classified") {
            val h = Harness()
            val req = Request.Builder().url("https://www.laimanhua88.com/kanmanhua/x/").build()
            val e = thrown { h.readHtml(response(req, "busy", code = 503)) }
            require(e is SiteUnavailableException) { "e=${e.javaClass.name}: ${e.message}" }
        }
        check("200 challenge page is classified") {
            val h = Harness()
            val req = Request.Builder().url("https://www.laimanhua88.com/kanmanhua/x/").build()
            val e = thrown {
                h.readHtml(response(req, "<html><title>Just a moment...</title></html>"))
            }
            require(e is CloudflareChallengeException) { "e=${e.javaClass.name}: ${e.message}" }
        }
        check("error page body is decoded as utf-8") {
            val h = Harness()
            val req = Request.Builder().url("https://www.laimanhua88.com/kanmanhua/x/").build()
            val text = "<html><body>\u670d\u52a1\u5668\u7e41\u5fd9\uff0c\u8bf7\u7a0d\u540e\u91cd\u8bd5</body></html>"
            val bytes = text.toByteArray(Charsets.UTF_8)
            // \u9519\u8bef\u9875\u5e26\u4e0d\u5e26 charset\uff0c\u6309\u9ed8\u8ba4 GB18030 \u89e3\u4f1a\u628a\u4e2d\u6587\u5168\u89e3\u6210\u4e71\u7801
            val got = h.decodeBody(bytes, response(req, "", code = 503))
            require(got == text) { "decoded=${got.take(40)}" }
        }
        check("empty category page is a structure error") {
            val h = Harness()
            val r = h.requestWithMode(1, 1)
            val e = thrown { h.parse(response(r, "<html><body></body></html>")) }
            require(e is SiteChangedException) { "e=${e.javaClass.name}: ${e.message}" }
        }
        check("empty latest page is a structure error") {
            val h = Harness()
            val r = h.latestRequest(1)
            val e = thrown { h.latestParse(response(r, "<html><body></body></html>")) }
            require(e is SiteChangedException) { "e=${e.javaClass.name}: ${e.message}" }
        }
        check("empty chapter list is a structure error") {
            val h = Harness()
            val r = Request.Builder().url("https://www.laimanhua88.com/kanmanhua/1/").build()
            val e = thrown { h.chaptersParse(response(r, "<html><body></body></html>")) }
            require(e is SiteChangedException) { "e=${e.javaClass.name}: ${e.message}" }
        }

        // ---- detail / chapter normalization ---------------------------------------

        check("detail fields are normalized") {
            val h = Harness()
            val req = Request.Builder().url("https://www.laimanhua88.com/kanmanhua/1/").build()
            val html = "<html><head>" +
                "<meta property=\"og:title\" content=\"Test\">" +
                "<meta property=\"og:novel:author\" content=\"A\u3001B/A\">" +
                "<meta property=\"og:novel:category\" " +
                "content=\"\u5c11\u5e74\u70ed\u8840/\u5192\u9669/\u5c11\u5e74\u70ed\u8840\">" +
                "<meta property=\"og:novel:status\" content=\"\u5df2\u5b8c\u672c\">" +
                "<meta property=\"og:novel:update_time\" content=\"2026-01-02   03:04\">" +
                "<meta property=\"og:image\" content=\"http://p.miyeye.cn/x.jpg@!180x240\">" +
                "<meta property=\"og:description\" content=\"Desc\">" +
                "</head><body></body></html>"
            val d = h.detailsParse(response(req, html))
            require(d.author == "A, B") { "author=${d.author}" }
            require(d.genre == "\u5c11\u5e74\u70ed\u8840, \u5192\u9669") { "genre=${d.genre}" }
            require(d.status == SManga.COMPLETED) { "status=${d.status}" }
            require(d.thumbnail_url!!.startsWith("https://")) { "thumb=${d.thumbnail_url}" }
            require(d.description!!.contains("\u66f4\u65b0\u65f6\u95f4\uff1a2026-01-02 03:04")) {
                "desc=${d.description}"
            }
        }
        check("chapters dedupe and parse chapter number") {
            val h = Harness()
            val req = Request.Builder().url("https://www.laimanhua88.com/kanmanhua/1/").build()
            val html = "<html><body><div class=\"plist\"><ul>" +
                "<li><a href=\"/kanmanhua/1/1001.html\">\u7b2c1\u8bdd</a></li>" +
                "<li><a href=\"/kanmanhua/1/1001.html\">\u7b2c1\u8bdd</a></li>" +
                "<li><a href=\"/kanmanhua/1/1002.html\">\u7b2c2\u8bdd</a></li>" +
                "<li><a href=\"/kanmanhua/1/1003.html\">\u7b2c1-3\u8bdd</a></li>" +
                "</ul></div></body></html>"
            val c = h.chaptersParse(response(req, html))
            require(c.size == 3) { "size=${c.size}" }
            require(c[0].chapter_number == 1f) { "n0=${c[0].chapter_number}" }
            require(c[2].chapter_number == 1f) { "n2=${c[2].chapter_number}" }
        }
        check("duplicate chapter in real fixture is removed") {
            val h = Harness()
            val r = Request.Builder()
                .url("https://www.laimanhua88.com/kanmanhua/11105/")
                .build()
            val c = h.chaptersParse(response(r, detail))
            val dup = c.filter { it.name == "\u7b2c1145\u8bdd\u6597\u5e1d\u4e4b\u95e8" }
            require(dup.size == 1) { "dup=${dup.size}" }
            require(dup[0].chapter_number == 1145f) { "num=${dup[0].chapter_number}" }
        }
        check("new UTF-8 template without og tags") {
            val h = Harness()
            val r = Request.Builder()
                .url("https://www.laimanhua88.com/kanmanhua/11140/")
                .build()
            val bytes = live.resolve("live-detail-new.html").readBytes()
            val headers = Headers.Builder()
                .add("Content-Type", "text/html; charset=utf-8")
                .build()
            val d = h.detailsParse(responseRaw(r, bytes, headers = headers))
            require(d.title == "\u6597\u7f57\u5927\u96462\u7edd\u4e16\u5510\u95e8") { "title=${d.title}" }
            require(d.author == "\u5510\u5bb6\u4e09\u5c11") { "author=${d.author}" }
            require(d.genre == "\u63a8\u7406") { "genre=${d.genre}" }
            require(d.status == SManga.ONGOING) { "status=${d.status}" }
            require(d.thumbnail_url!!.contains("p.miyeye.cn")) { "thumb=${d.thumbnail_url}" }
            val c = h.chaptersParse(responseRaw(r, bytes, headers = headers))
            require(c.size == 1028) { "size=${c.size}" }
            require(c.first().name == "\u756a\u5916 \u5c0f\u96c5\u7684\u751f\u65e5") { "first=${c.first().name}" }
        }
        check("single chapter list is kept") {
            val h = Harness()
            val r = Request.Builder().url("https://www.laimanhua88.com/kanmanhua/1/").build()
            val html = "<html><body><div class=\"plist\"><ul>" +
                "<li><a href=\"/kanmanhua/1/1001.html\">\u7b2c1\u8bdd</a></li>" +
                "</ul></div></body></html>"
            val c = h.chaptersParse(response(r, html))
            require(c.size == 1) { "size=${c.size}" }
        }
        check("unnumbered same title keeps distinct chapters") {
            val h = Harness()
            val r = Request.Builder().url("https://www.laimanhua88.com/kanmanhua/1/").build()
            val html = "<html><body><div class=\"plist\"><ul>" +
                "<li><a href=\"/kanmanhua/1/1001.html\">\u756a\u5916</a></li>" +
                "<li><a href=\"/kanmanhua/1/1002.html\">\u756a\u5916</a></li>" +
                "</ul></div></body></html>"
            val c = h.chaptersParse(response(r, html))
            require(c.size == 2) { "size=${c.size}" }
        }
        check("numbered duplicate title is deduped") {
            val h = Harness()
            val r = Request.Builder().url("https://www.laimanhua88.com/kanmanhua/1/").build()
            val html = "<html><body><div class=\"plist\"><ul>" +
                "<li><a href=\"/kanmanhua/1/1001.html\">\u7b2c1\u8bdd</a></li>" +
                "<li><a href=\"/kanmanhua/1/1002.html\">\u7b2c1\u8bdd</a></li>" +
                "</ul></div></body></html>"
            val c = h.chaptersParse(response(r, html))
            require(c.size == 1) { "size=${c.size}" }
        }
        check("page GET retries one transient socket timeout") {
            val cls = Class.forName(
                "eu.kanade.tachiyomi.extension.zh.laimanhua.LaiManHua\$RetryInterceptor",
            )
            val ctor = cls.declaredConstructors.first { it.parameterCount == 1 }
            ctor.isAccessible = true
            val interceptor = ctor.newInstance("www.laimanhua88.com") as Interceptor
            val req = Request.Builder()
                .url("https://www.laimanhua88.com/kanmanhua/zaixian_hit.html").build()
            var attempts = 0
            val result = interceptor.intercept(FakeChain(req) { r ->
                attempts++
                if (attempts == 1) throw SocketTimeoutException("first attempt timed out")
                response(r, "ok")
            })
            require(result.isSuccessful && attempts == 2) { "attempts=$attempts" }
        }
        check("page GET stops after one additional socket timeout") {
            val cls = Class.forName(
                "eu.kanade.tachiyomi.extension.zh.laimanhua.LaiManHua\$RetryInterceptor",
            )
            val ctor = cls.declaredConstructors.first { it.parameterCount == 1 }
            ctor.isAccessible = true
            val interceptor = ctor.newInstance("www.laimanhua88.com") as Interceptor
            val req = Request.Builder()
                .url("https://www.laimanhua88.com/kanmanhua/zaixian_hit.html").build()
            var attempts = 0
            val error = thrown {
                interceptor.intercept(FakeChain(req) { _ ->
                    attempts++
                    throw SocketTimeoutException("site did not respond")
                })
            }
            require(error is SocketTimeoutException && attempts == 2 &&
                error.message.orEmpty().contains("已重试一次") &&
                error.message.orEmpty().contains("zaixian_hit.html")) {
                "error=$error attempts=$attempts"
            }
        }
        check("first page request after cold start widens connect timeout") {
            val cls = Class.forName(
                "eu.kanade.tachiyomi.extension.zh.laimanhua.LaiManHua\$RetryInterceptor",
            )
            val ctor = cls.declaredConstructors.first { it.parameterCount == 1 }
            ctor.isAccessible = true
            val interceptor = ctor.newInstance("www.laimanhua88.com") as Interceptor
            val req = Request.Builder()
                .url("https://www.laimanhua88.com/kanmanhua/zaixian_hit.html").build()
            val log = ArrayList<Pair<Int, Int>>()
            val chain = FakeChain(req, timeoutLog = log) { r -> response(r, "ok") }
            interceptor.intercept(chain)
            // 冷启动第一次必须真的调用 withConnectTimeout，且秒数大于热路径的 10s。
            require(log.size == 1 && log[0].second >= 30) { "log=$log" }
        }
        check("cold start widening applies only to the first request") {
            val cls = Class.forName(
                "eu.kanade.tachiyomi.extension.zh.laimanhua.LaiManHua\$RetryInterceptor",
            )
            val ctor = cls.declaredConstructors.first { it.parameterCount == 1 }
            ctor.isAccessible = true
            val interceptor = ctor.newInstance("www.laimanhua88.com") as Interceptor
            val req = Request.Builder()
                .url("https://www.laimanhua88.com/kanmanhua/zaixian_hit.html").build()
            val log = ArrayList<Pair<Int, Int>>()
            val chain = FakeChain(req, timeoutLog = log) { r -> response(r, "ok") }
            interceptor.intercept(chain)
            interceptor.intercept(chain)
            // 第二次必须回到热路径口径，否则每次请求都在等 30 秒。
            require(log.size == 1) { "log=$log" }
        }
        check("timeout error carries per-request timing evidence") {
            val cls = Class.forName(
                "eu.kanade.tachiyomi.extension.zh.laimanhua.LaiManHua\$RetryInterceptor",
            )
            val ctor = cls.declaredConstructors.first { it.parameterCount == 1 }
            ctor.isAccessible = true
            val interceptor = ctor.newInstance("www.laimanhua88.com") as Interceptor
            val req = Request.Builder()
                .url("https://www.laimanhua88.com/kanmanhua/zaixian_hit.html").build()
            var attempts = 0
            val error = thrown {
                interceptor.intercept(FakeChain(req) { _ ->
                    attempts++
                    throw SocketTimeoutException("site did not respond")
                })
            }
            // 用户拿不到 logcat，异常消息就是唯一可截图的证据来源：
            // 必须带出「冷启动/热」标签与每次尝试的真实毫秒数。
            val msg = error.message.orEmpty()
            require(attempts == 2 && msg.contains("耗时明细") && msg.contains("冷启动") &&
                msg.contains("timeout")) {
                "attempts=$attempts msg=$msg"
            }
        }
        check("image GET does not retry socket timeout at page layer") {
            val cls = Class.forName(
                "eu.kanade.tachiyomi.extension.zh.laimanhua.LaiManHua\$RetryInterceptor",
            )
            val ctor = cls.declaredConstructors.first { it.parameterCount == 1 }
            ctor.isAccessible = true
            val interceptor = ctor.newInstance("www.laimanhua88.com") as Interceptor
            val req = Request.Builder().url("https://mhpic5eer.tgmhfc.uk/p/1.jpg").build()
            var attempts = 0
            val error = thrown {
                interceptor.intercept(FakeChain(req) { _ ->
                    attempts++
                    throw SocketTimeoutException("image timed out")
                })
            }
            require(error is SocketTimeoutException && attempts == 1) {
                "error=$error attempts=$attempts"
            }
        }
        check("image 5xx is not retried at the page layer") {
            val cls = Class.forName(
                "eu.kanade.tachiyomi.extension.zh.laimanhua.LaiManHua\$RetryInterceptor",
            )
            val ctor = cls.declaredConstructors.first { it.parameterCount == 1 }
            ctor.isAccessible = true
            val interceptor = ctor.newInstance("www.laimanhua88.com") as Interceptor
            val req = Request.Builder().url("https://mhpic5eer.tgmhfc.uk/p/1.jpg").build()
            var attempts = 0
            val resp = interceptor.intercept(FakeChain(req) { r ->
                attempts++
                response(r, "busy", 503)
            })
            // ImageHostFallbackInterceptor \u672c\u6765\u5c31\u4f1a\u6362\u4e3b\u673a\u91cd\u8bd5\uff0c
            // \u518d\u53e0\u4e00\u5c42\u4f1a\u628a\u5355\u5f20\u56fe\u7247\u653e\u5927\u5230 6 \u6b21\u8bf7\u6c42
            require(attempts == 1 && resp.code == 503) { "attempts=$attempts code=${resp.code}" }
        }
        check("client does not override proxy settings") {
            // 回归最初设计：插件不碰代理，完整继承 Mihon 客户端的代理设置。
            // 这里断言「没有显式指定 NO_PROXY」——OkHttp 里没设置过 proxy 时为 null。
            val h = Harness()
            require(h.client.proxy == null) {
                "插件不应固定代理策略，proxy=${h.client.proxy}"
            }
            val src = sourceText()
            require(!src.contains("Proxy.NO_PROXY")) { "仍残留 Proxy.NO_PROXY" }
            require(!src.contains("DirectNetworkInterceptor")) { "仍残留直连拦截器" }
            require(!src.contains("VPN 下无法建立直连")) { "仍残留 VPN 强制报错文案" }
        }
        check("client keeps referer and retry interceptors") {
            val h = Harness()
            val names = h.client.interceptors.map { it.javaClass.simpleName }
            require(names.contains("RefererInterceptor")) { "缺少 Referer 拦截器：$names" }
            require(names.contains("RetryInterceptor")) { "缺少重试拦截器：$names" }
            require(names.contains("ImageHostFallbackInterceptor")) { "缺少图片主机切换：$names" }
        }
        check("image host fallback switches on 404") {
            val hosts = listOf("https://img-a.example", "https://img-b.example")
            val cls = Class.forName(
                "eu.kanade.tachiyomi.extension.zh.laimanhua.LaiManHua\$ImageHostFallbackInterceptor",
            )
            val ctor = cls.declaredConstructors.first { it.parameterCount == 3 }
            ctor.isAccessible = true
            val interceptor = ctor.newInstance(
                hosts,
                { null as String? },
                { _: String -> },
            ) as Interceptor
            val req = Request.Builder().url("https://img-a.example/p/1.jpg").build()
            val seen = mutableListOf<String>()
            val resp = interceptor.intercept(
                FakeChain(req) { r ->
                    seen.add(r.url.host)
                    if (r.url.host == "img-a.example") {
                        response(r, "missing", 404)
                    } else {
                        response(r, "ok", 200)
                    }
                },
            )
            require(resp.isSuccessful) { "code=${resp.code}" }
            require(seen == listOf("img-a.example", "img-b.example")) { "seen=$seen" }
        }

        // ---- HTML cache policy ----------------------------------------------------

        check("prune evicts the oldest entries") {
            val h = Harness()
            val cache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, String>>()
            val now = System.currentTimeMillis()
            for (i in 1..5) cache["k$i"] = (now + i) to "page-$i"
            h.prune(cache, max = 3)
            require(cache.size == 3) { "size=${cache.size}" }
            require(cache.keys.sorted() == listOf("k3", "k4", "k5")) { "keys=${cache.keys.sorted()}" }
        }
        check("prune keeps the cache when it is within bounds") {
            val h = Harness()
            val cache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, String>>()
            cache["a"] = System.currentTimeMillis() to "small"
            h.prune(cache, max = 20)
            require(cache.size == 1) { "size=${cache.size}" }
        }
        check("prune also enforces the byte limit") {
            val h = Harness()
            val cache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, String>>()
            val now = System.currentTimeMillis()
            // 每条约 2000 字符 ≈ 4000 字节；上限 9000 字节只能留下 2 条。
            for (i in 1..5) cache["k$i"] = (now + i) to "x".repeat(2000)
            h.prune(cache, max = 20, maxBytes = 9000L)
            require(cache.size == 2) { "size=${cache.size}" }
            require(cache.keys.sorted() == listOf("k4", "k5")) { "keys=${cache.keys.sorted()}" }
        }
        check("locks are reclaimed so the map cannot grow forever") {
            val h = Harness()
            // 模拟大量不同 URL 访问后留下的锁（缓存早已清空，锁仍在）。
            for (i in 1..200) h.locks()["https://example.invalid/page-$i"] = Any()
            h.pruneLocks("https://example.invalid/page-1")
            val size = h.locks().size
            require(size <= 20 * 2) { "locks=$size" }
        }

        // ---- 缓存分档：详情页可刷新、章节页长缓存 -------------------------------

        check("detail page uses the short ttl so refresh sees new chapters") {
            val h = Harness()
            val ttl = h.htmlTtl("https://www.laimanhua88.com/kanmanhua/11140/")
            // 详情页若缓存到小时级，Mihon 的下拉刷新会读到旧章节列表。
            require(ttl <= 60_000L) { "detail ttl=${ttl}ms，刷新会拿到旧数据" }
        }
        check("chapter page keeps the long ttl") {
            val h = Harness()
            val ttl = h.htmlTtl("https://www.laimanhua88.com/kanmanhua/11140/2014086.html")
            require(ttl >= 60 * 60 * 1000L) { "chapter ttl=${ttl}ms，重看同一章还要重新下载" }
        }
        check("category page is not mistaken for a chapter page") {
            val h = Harness()
            // 分类分页末段是小页码，不能套用章节页的长缓存。
            val ttl = h.htmlTtl("https://www.laimanhua88.com/kanmanhua/rexue/2.html")
            require(ttl <= 60_000L) { "category ttl=${ttl}ms，翻页会读到旧列表" }
        }

        // ---- 图片 Referer 按路径归属，批量下载不串章 -----------------------------

        check("each chapter's images keep their own referer") {
            val h = Harness()
            val a = "https://www.laimanhua88.com/kanmanhua/11140/2014086.html"
            val b = "https://www.laimanhua88.com/kanmanhua/11140/2014087.html"
            // 模拟两章并发解析：先登记 A 再登记 B，A 的图片 Referer 不能被 B 覆盖。
            h.rememberReferers(listOf("/mh160tuku/a/0001.jpg", "/mh160tuku/a/0002.jpg"), a)
            h.rememberReferers(listOf("/mh160tuku/b/0001.jpg"), b)
            require(h.refererFor("/mh160tuku/a/0001.jpg") == a) {
                "a 的图被指向 ${h.refererFor("/mh160tuku/a/0001.jpg")}"
            }
            require(h.refererFor("/mh160tuku/b/0001.jpg") == b)
        }
        check("referer lookup matches real encoded image URLs") {
            // 真实图片路径含中文（实测 /mh160tuku/d/斗破苍穹_11105/番外05焚决_80058896/0001.jpg）。
            // 拦截器查表用 req.url.encodedPath（已 percent-encode），
            // 而登记时用的是 picTree 里的原始路径（未编码）。
            //
            // 关键：必须让回退值（lastChapterUrl）与期望值不同，否则查表失败会被
            // 回退悄悄兜住，用例变成假通过——先登记 A，再登记 B，B 就是回退值。
            val h = Harness()
            val chapterA = "https://www.laimanhua88.com/kanmanhua/11140/2014086.html"
            val chapterB = "https://www.laimanhua88.com/kanmanhua/11140/2014087.html"
            val rawPath = "/mh160tuku/d/斗破苍穹_11105/番外05焚决_80058896/0001.jpg"
            h.rememberReferers(listOf(rawPath), chapterA)
            h.rememberReferers(listOf("/mh160tuku/d/other/0001.jpg"), chapterB)

            val url = ("https://mhpic5eer.tgmhfc.uk" + rawPath).toHttpUrl()
            val lookupKey = url.encodedPath
            require(lookupKey != rawPath) { "该路径未发生编码，用例失去意义：$lookupKey" }
            val got = h.refererFor(lookupKey)
            require(got == chapterA) { "A 章的图被指向 $got（回退值应是 $chapterB）" }
        }
        check("unknown image path falls back to the last chapter") {
            val h = Harness()
            val c = "https://www.laimanhua88.com/kanmanhua/11140/2014086.html"
            h.rememberReferers(listOf("/mh160tuku/c/0001.jpg"), c)
            // 站点若把图片换到新目录，路径查不到，回退到最近章节而不是空 Referer。
            require(h.refererFor("/mh160tuku/newdir/0001.jpg") == c)
        }
        check("referer lookup accepts the raw unencoded path") {
            val h = Harness()
            val c = "https://www.laimanhua88.com/kanmanhua/11140/2014086.html"
            val rawPath = "/mh160tuku/d/\u6597\u7834\u82cd\u7a79_11105/0001.jpg"
            h.rememberReferers(listOf(rawPath), c)
            // 调用方可能直接拿 picTree 里的原始路径来查，不能只认编码后的键
            require(h.refererFor(rawPath) == c) { "raw path lookup -> ${h.refererFor(rawPath)}" }
            val encoded = ("https://x.invalid" + rawPath).toHttpUrl().encodedPath
            require(encoded != rawPath)
            require(h.refererFor(encoded) == c) { "encoded path lookup -> ${h.refererFor(encoded)}" }
        }
        check("referer keeps recent chapters instead of clearing everything") {
            val h = Harness()
            // 25 章 x 100 页 = 2500 键，超过 2400 上限且超过 20 章上限。
            // 旧实现整体 clear() 会让在途下载的章节全部 miss；新实现按章淘汰。
            for (chapter in 1..25) {
                val url = "https://www.laimanhua88.com/kanmanhua/1/$chapter.html"
                h.rememberReferers((1..100).map { "/mh160tuku/c$chapter/$it.jpg" }, url)
            }
            val newest = "https://www.laimanhua88.com/kanmanhua/1/25.html"
            require(h.refererFor("/mh160tuku/c25/100.jpg") == newest) {
                "\u6700\u8fd1\u7ae0\u8282\u5e94\u4fdd\u7559\uff0c\u5b9e\u9645 " +
                    h.refererFor("/mh160tuku/c25/100.jpg")
            }
            require(h.refererFor("/mh160tuku/c24/1.jpg") ==
                "https://www.laimanhua88.com/kanmanhua/1/24.html")
            // 最旧的章节应被淘汰，查表回退到最近章节（而不是返回它自己的 URL）
            require(h.refererFor("/mh160tuku/c1/1.jpg") == newest) {
                "\u6700\u65e7\u7ae0\u8282\u5e94\u5df2\u88ab\u6dd8\u6c70"
            }
        }
        check("referer table is bounded") {
            val h = Harness()
            val chapter = "https://www.laimanhua88.com/kanmanhua/1/1.html"
            // 灌满超过上限，映射表必须被清空重建，不能无限增长。
            repeat(3) { round ->
                val paths = (1..1000).map { "/mh160tuku/r$round/$it.jpg" }
                h.rememberReferers(paths, chapter)
            }
            // 最后一轮登记的路径必须仍可查到。
            require(h.refererFor("/mh160tuku/r2/999.jpg") == chapter)
        }

        // ---- 榜单序号越界必须报错，不能静默返回别的榜 ---------------------------

        check("rank index beyond available blocks is a structure error") {
            val h = Harness()
            val blocks = org.jsoup.Jsoup.parse(rank).select("div.allTop").size
            require(blocks > 0) { "fixture 没有榜单块" }
            // 下拉项比页面块多（站点删榜）时必须报错，而不是拿最后一组充数。
            val e = thrown { h.rankBlock(rank, blocks + 3) }
            require(e is SiteChangedException) { "e=${e.javaClass.name}: ${e.message}" }
        }
        check("rank index within range still works") {
            val h = Harness()
            val blocks = org.jsoup.Jsoup.parse(rank).select("div.allTop").size
            val list = h.rankBlock(rank, blocks - 1)
            require(list.isNotEmpty()) { "最后一组榜为空" }
        }

        // ---- info 标签精确匹配优先，避免「作者」抢走「原著作者」 ------------------

        check("info label prefers exact match over substring") {
            val h = Harness()
            val html = """
                <html><body><div class="info">
                  <p><em>原著作者</em>：尾田荣一郎</p>
                  <p><em>作者</em>：集英社</p>
                </div></body></html>
            """.trimIndent()
            val doc = org.jsoup.Jsoup.parse(html)
            val got = h.infoValue(doc, "作者")
            // 精确匹配应命中「作者」这一行，而不是包含它的「原著作者」。
            require(got == "集英社") { "got=$got" }
        }

        // ---------------------------------------------------------------- 本轮修复

        check("chapter fallback skips category pages by slug") {
            val h = Harness()
            // 外壳类名全部改掉，逼着走正则兜底；同时混入分类分页链接。
            // 关键：分类页码刻意取 >= 100（150 / 320 / 100），这样「ID >= CHAPTER_ID_MIN」
            // 那道闸放行它们——只有 slug 精确排除能拦住。用小页码做用例的话，
            // 测试会被 ID 阈值顺便兜住，测不出 slug 逻辑是否存在。
            val html = """
                <html><body>
                  <div class="totally-renamed">
                    <a href="/kanmanhua/rexue/150.html">热血 第150页</a>
                    <a href="/kanmanhua/shaonv/320.html">少女 第320页</a>
                    <a href="/kanmanhua/zaixian_wanjie/100.html">完结 第100页</a>
                    <a href="/kanmanhua/doupocangqiong/987654.html">第一话</a>
                    <a href="/kanmanhua/doupocangqiong/987655.html">第二话</a>
                  </div>
                </body></html>
            """.trimIndent()
            val got = h.chapters(
                org.jsoup.Jsoup.parse(html),
                "https://www.laimanhua88.com/kanmanhua/doupocangqiong/",
            )
            require(got.size == 2) { "分类页被误收成章节，size=${got.size} -> ${got.map { it.url }}" }
            require(got.none { it.url.contains("rexue") || it.url.contains("shaonv") || it.url.contains("wanjie") }) {
                "分类 slug 未排除：${got.map { it.url }}"
            }
        }

        check("rank items parsing is shared and skips empty hrefs") {
            val h = Harness()
            val html = """
                <html><body>
                  <div class="allTop">
                    <ul>
                      <li><a class="vtip" href="/kanmanhua/a/1.html" title="作品A" i="/pic/a.jpg"></a></li>
                      <li><a class="vtip" href="" title="空链接"></a></li>
                      <li><a class="vtip" href="/kanmanhua/b/2.html" title="作品B" i="/pic/b.jpg"></a></li>
                    </ul>
                  </div>
                </body></html>
            """.trimIndent()
            val got = h.rankBlock(html, 0)
            require(got.size == 2) { "空 href 未被跳过，size=${got.size}" }
            require(got[0].title == "作品A" && got[1].title == "作品B") {
                "标题解析异常：${got.map { it.title }}"
            }
            require(got[0].thumbnail_url?.endsWith("/pic/a.jpg") == true) {
                "封面解析异常：${got[0].thumbnail_url}"
            }
        }

        check("source keeps no leftover direct-network plumbing") {
            // 1.4.85 删掉了整套直连/VPN 逻辑，这里盯源码结构防止半删残留：
            // 只要还有 DirectNetwork*、Proxy.NO_PROXY 或 VPN 报错文案，就说明删漏了。
            val text = sourceText()
            listOf(
                "DirectNetworkInterceptor",
                "DirectNetworkRouter",
                "DirectNetworkDns",
                "DirectRoute",
                "Proxy.NO_PROXY",
                "ConnectivityManager",
                "NetworkCapabilities",
                "VPN 下无法建立直连",
            ).forEach { marker ->
                require(!text.contains(marker)) { "源码仍残留直连/VPN 代码：$marker" }
            }
        }

        check("rank list dedupes across blocks") {
            val h = Harness()
            val html = """
                <html><body>
                  <div class="allTop"><ul>
                    <li><a class="vtip" href="/kanmanhua/same/1.html" title="同一本"></a></li>
                  </ul></div>
                  <div class="allTop"><ul>
                    <li><a class="vtip" href="/kanmanhua/same/1.html" title="同一本"></a></li>
                    <li><a class="vtip" href="/kanmanhua/other/2.html" title="另一本"></a></li>
                  </ul></div>
                </body></html>
            """.trimIndent()
            val r = Request.Builder()
                .url("https://www.laimanhua88.com/kanmanhua/zaixian_hit.html")
                .build()
            val p = h.popularParse(response(r, html))
            require(p.mangas.size == 2) { "跨榜去重失败，size=${p.mangas.size}" }
        }

        // ---- 本轮审计修复的回归守卫 ---------------------------------------------

        check("h1 with empty text still falls back to document title") {
            // h1 存在但文本为空（<h1><img></h1>）时，旧写法 ?: 拿到空串而非 null，
            // document.title() 回退永远走不到，整页误报「站点改版」。
            val h = Harness()
            val r = Request.Builder().url("https://www.laimanhua88.com/kanmanhua/1/").build()
            val html = "<html><head><title>Foo漫画,Test,Comic</title></head>" +
                "<body><h1><img src=\"a.jpg\"></h1></body></html>"
            val d = h.detailsParse(response(r, html))
            require(d.title == "Foo") { "title=[${d.title}]，空 h1 未回退到 <title>" }
        }

        check("unfinished status is not read as completed") {
            // 「未完结」同时含「完结」，肯定式排在前面会被判成 COMPLETED。
            val h = Harness()
            val r = Request.Builder().url("https://www.laimanhua88.com/kanmanhua/1/").build()
            fun st(word: String): Int {
                val html = "<html><head><meta property=\"og:title\" content=\"T\">" +
                    "<meta property=\"og:novel:status\" content=\"$word\"></head><body></body></html>"
                return h.detailsParse(response(r, html)).status
            }
            require(st("未完结") == SManga.ONGOING) { "未完结 -> ${st("未完结")}" }
            require(st("连载中") == SManga.ONGOING) { "连载中 -> ${st("连载中")}" }
            require(st("已完结") == SManga.COMPLETED) { "已完结 -> ${st("已完结")}" }
            require(st("已完本") == SManga.COMPLETED) { "已完本 -> ${st("已完本")}" }
        }

        check("description has no blank or leading newline") {
            val h = Harness()
            val r = Request.Builder().url("https://www.laimanhua88.com/kanmanhua/1/").build()
            // 有描述 + 有时间：旧写法会多出一个空行
            val withDesc = "<html><head><meta property=\"og:title\" content=\"T\">" +
                "<meta property=\"og:description\" content=\"D\">" +
                "<meta property=\"og:novel:update_time\" content=\"2026-01-02 03:04\">" +
                "</head><body></body></html>"
            val d1 = h.detailsParse(response(r, withDesc)).description!!
            require(!d1.contains("\n\n")) { "出现空行: ${d1.replace("\n", "\\n")}" }
            require(d1.startsWith("D")) { "描述被前置内容污染: $d1" }
            // 无描述 + 有时间：旧写法会留下前导换行
            val noDesc = "<html><head><meta property=\"og:title\" content=\"T\">" +
                "<meta property=\"og:novel:update_time\" content=\"2026-01-02 03:04\">" +
                "</head><body></body></html>"
            val d2 = h.detailsParse(response(r, noDesc)).description!!
            require(!d2.startsWith("\n")) { "前导换行: ${d2.replace("\n", "\\n")}" }
        }

        check("chapter page really goes through the cache path") {
            // 守卫「fetchPageList 覆写」本身：旧实现没覆写，章节页绕过 fetchHtml，
            // htmlTtl 的章节页分支永远拿不到章节 URL，4 小时缓存形同虚设。
            val src = sourceText()
            require(src.contains("override fun fetchPageList")) {
                "未覆写 fetchPageList，章节页不会经过 fetchHtml，章节缓存失效"
            }
            // 覆写必须真的调用 fetchHtml，否则等于只是换了个入口名。
            val fn = Regex("""override fun fetchPageList[\s\S]*?\n    \}""").find(src)
                ?.value ?: error("找不到 fetchPageList")
            require(fn.contains("fetchHtml(url)")) {
                "fetchPageList 未经过 fetchHtml，章节页缓存仍然无效"
            }
        }

        check("image host probe records the host that actually answered") {
            // 探测请求走完整拦截器链：A 返回 404 时拦截器会换到 B 并记下 B，
            // 旧代码随后用循环变量 host(A) 覆盖，导致之后 10 分钟全走坏主机。
            val src = sourceText()
            require(src.contains("resp.request.url.host")) {
                "探测成功时未以响应实际主机为准，会把失败主机记回缓存"
            }
        }

        check("referer removal and write share one lock") {
            // 旧实现：快照在锁内、remove/put 在锁外，
            // 并发时会把刚登记的活映射删掉，导致旧章图片拿到新章 Referer。
            val src = sourceText()
            val body = Regex("""private fun rememberReferers[\s\S]*?\n    \}""").find(src)
                ?.value ?: error("找不到 rememberReferers")
            val lockBody = Regex("""synchronized\(refererLock\)\s*\{[\s\S]*?\n        \}""").find(body)
                ?.value ?: error("找不到 synchronized(refererLock) 块")
            require(lockBody.contains("imageReferers.remove(")) {
                "imageReferers.remove 仍在锁外，存在 check-then-act 竞态"
            }
            require(lockBody.contains("imageReferers[key] = chapterUrl")) {
                "imageReferers 写入仍在锁外，存在 check-then-act 竞态"
            }
        }

        println("RESULT passed=$passed failed=$failed total=${passed + failed}")
        if (failed > 0) kotlin.system.exitProcess(1)
    }
}
