package moe.shizuku.manager.utils

import java.io.File

/** API-24-compatible component-wise check after resolving symlinks and dot segments. */
internal fun File.isAtOrBelow(root: File): Boolean {
    val canonicalRoot = root.canonicalFile
    var current: File? = canonicalFile
    while (current != null) {
        if (current == canonicalRoot) return true
        current = current.parentFile
    }
    return false
}
