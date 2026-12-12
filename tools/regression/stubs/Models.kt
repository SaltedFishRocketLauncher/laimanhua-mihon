package eu.kanade.tachiyomi.source.model

import android.net.Uri

// JVM 回归专用模型；字段和 create()/常量与 extensions-lib 1.4.2.1 对齐。
data class MangasPage(val mangas: List<SManga>, val hasNextPage: Boolean)
data class Page(val index: Int, val url: String, var imageUrl: String? = null, var uri: Uri? = null)
class FilterList(private val list: List<Filter<*>>) : List<Filter<*>> by list {
    constructor(vararg filters: Filter<*>) : this(filters.toList())
}
sealed class Filter<T>(val name: String, var state: T) {
    class Header(name: String) : Filter<Unit>(name, Unit)
    abstract class Select<V>(name: String, val values: Array<V>, state: Int = 0) : Filter<Int>(name, state)
}
enum class UpdateStrategy { ALWAYS_UPDATE, ONLY_FETCH_ONCE }
interface SManga {
    var url: String
    var title: String
    var artist: String?
    var author: String?
    var description: String?
    var genre: String?
    var status: Int
    var thumbnail_url: String?
    var update_strategy: UpdateStrategy
    var initialized: Boolean
    companion object {
        const val UNKNOWN = 0
        const val ONGOING = 1
        const val COMPLETED = 2
        const val LICENSED = 3
        const val PUBLISHING_FINISHED = 4
        const val CANCELLED = 5
        const val ON_HIATUS = 6
        fun create(): SManga = SMangaImpl()
    }
}
private class SMangaImpl : SManga {
    override var url = ""; override var title = ""; override var artist: String? = null
    override var author: String? = null; override var description: String? = null
    override var genre: String? = null; override var status = 0; override var thumbnail_url: String? = null
    override var update_strategy = UpdateStrategy.ALWAYS_UPDATE; override var initialized = false
}
interface SChapter {
    var url: String
    var name: String
    var date_upload: Long
    var chapter_number: Float
    var scanlator: String?
    companion object { fun create(): SChapter = SChapterImpl() }
}
private class SChapterImpl : SChapter {
    override var url = ""; override var name = ""; override var date_upload = 0L
    override var chapter_number = -1f; override var scanlator: String? = null
}
