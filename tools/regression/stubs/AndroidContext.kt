package android.content

/** JVM 回归替身：只覆盖插件源码编译所需的 Context API。 */
open class Context {
    open val applicationContext: Context? get() = this
    open fun getSystemService(name: String): Any? = null

    companion object {
        const val CONNECTIVITY_SERVICE: String = "connectivity"
    }
}
