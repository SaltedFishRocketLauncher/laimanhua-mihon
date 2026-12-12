package eu.kanade.tachiyomi.source.online

import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import rx.Observable

/** JVM 测试替身：仅替代 extensions-lib 的 HttpSource 构造器，业务实现仍使用真实插件源码。 */
abstract class HttpSource : Source {
    override val id: Long = 0L
    abstract override val name: String
    abstract val baseUrl: String
    abstract val lang: String
    open val supportsLatest: Boolean = false
    open val client: OkHttpClient = OkHttpClient()
    val headers: Headers by lazy { headersBuilder().build() }
    open fun headersBuilder(): Headers.Builder = Headers.Builder()
    open fun getFilterList(): FilterList = FilterList()
    protected abstract fun popularMangaRequest(page: Int): Request
    protected abstract fun popularMangaParse(response: Response): MangasPage
    protected abstract fun latestUpdatesRequest(page: Int): Request
    protected abstract fun latestUpdatesParse(response: Response): MangasPage
    protected abstract fun searchMangaRequest(page: Int, query: String, filters: FilterList): Request
    protected abstract fun searchMangaParse(response: Response): MangasPage
    open fun mangaDetailsRequest(manga: SManga): Request = TODO()
    override open fun fetchMangaDetails(manga: SManga): Observable<SManga> = TODO()
    protected abstract fun mangaDetailsParse(response: Response): SManga
    open fun chapterListRequest(manga: SManga): Request = TODO()
    override open fun fetchChapterList(manga: SManga): Observable<List<SChapter>> = TODO()
    protected abstract fun chapterListParse(response: Response): List<SChapter>
    override fun fetchPageList(chapter: SChapter): Observable<List<Page>> =
        Observable.fromCallable { pageListParse(client.newCall(pageListRequest(chapter)).execute()) }
    open fun pageListRequest(chapter: SChapter): Request = TODO()
    protected abstract fun pageListParse(response: Response): List<Page>
    protected open fun imageUrlParse(response: Response): String = TODO()
}
