package android.os

/** JVM 回归替身：SDK_INT=0 时直连底层网络分支不会执行。 */
object Build {
    object VERSION {
        @JvmField
        var SDK_INT: Int = 0
    }

    object VERSION_CODES {
        const val M: Int = 23
    }
}
