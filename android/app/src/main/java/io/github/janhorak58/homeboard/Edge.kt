package io.github.janhorak58.homeboard

import android.app.Activity
import android.content.res.Configuration
import android.os.Build
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController

/** Edge-to-edge setup shared by the activities. */
object Edge {
    /** Draw behind the system bars. Call before setContentView. */
    @Suppress("DEPRECATION")
    fun enable(a: Activity) {
        if (Build.VERSION.SDK_INT >= 30) a.window.setDecorFitsSystemWindows(false)
        if (Build.VERSION.SDK_INT >= 29) a.window.isNavigationBarContrastEnforced = false
        a.window.decorView // creates the decor view, which the insets controller needs
        barIcons(a)
    }

    /** Dark icons on a light theme, light icons on a dark one. Call again when the dark mode changes. */
    @Suppress("DEPRECATION")
    fun barIcons(a: Activity) {
        val night = (a.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        if (Build.VERSION.SDK_INT >= 30) {
            val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            a.window.insetsController?.setSystemBarsAppearance(if (night) 0 else mask, mask)
        } else {
            var flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            if (!night) {
                flags = flags or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                flags = flags or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            }
            a.window.decorView.systemUiVisibility = flags
        }
    }

    /** Pads [root] by the system bars, the display cutout and the keyboard. */
    @Suppress("DEPRECATION")
    fun pad(root: View) {
        root.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val i = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime(),
                )
                v.setPadding(i.left, i.top, i.right, i.bottom)
                WindowInsets.CONSUMED
            } else {
                v.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
                insets.consumeSystemWindowInsets()
            }
        }
        root.requestApplyInsets()
    }
}
