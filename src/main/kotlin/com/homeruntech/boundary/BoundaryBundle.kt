// Adapted from the IntelliJ Platform Plugin Template; see NOTICE.
package com.homeruntech.boundary

import com.intellij.DynamicBundle
import org.jetbrains.annotations.NonNls
import org.jetbrains.annotations.PropertyKey

@NonNls
private const val BUNDLE = "messages.BoundaryBundle"

object BoundaryBundle : DynamicBundle(BoundaryBundle::class.java, BUNDLE) {
    @JvmStatic
    fun message(@PropertyKey(resourceBundle = BUNDLE) key: String, vararg params: Any): String =
        getMessage(key, *params)
}
