package tr.net.projecttienediagadv.owlwatch.ui

import android.view.View
import android.view.ViewGroup
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlin.math.roundToInt

/**
 * Android 15 (targetSdk = 35) zorunlu Edge-to-Edge sistem çubuğu (status bar,
 * 3 tuşlu / jest navigasyon çubuğu, display cutout ve isteğe bağlı IME klavye)
 * boşluklarını view başlangıç padding'i üzerine güvenle ekleyen yardımcı sınıf.
 */
object WindowInsetsHelper {

    fun applySystemBarInsets(
        view: View,
        applyTop: Boolean = true,
        applyBottom: Boolean = true,
        includeIme: Boolean = false,
        extraBottomDp: Int = 0
    ) {
        val initialLeft = view.paddingLeft
        val initialTop = view.paddingTop
        val initialRight = view.paddingRight
        val initialBottom = view.paddingBottom
        val extraBottomPx = (extraBottomDp * view.resources.displayMetrics.density).roundToInt()

        if (view is ViewGroup) {
            view.clipToPadding = false
        }

        val mask = WindowInsetsCompat.Type.systemBars() or
            WindowInsetsCompat.Type.displayCutout() or
            (if (includeIme) WindowInsetsCompat.Type.ime() else 0)

        ViewCompat.setOnApplyWindowInsetsListener(view) { target, windowInsets ->
            val bars = windowInsets.getInsets(mask)
            val newTop = if (applyTop) initialTop + bars.top else initialTop
            val newBottom = if (applyBottom) initialBottom + bars.bottom + extraBottomPx else initialBottom
            target.setPadding(
                initialLeft + bars.left,
                newTop,
                initialRight + bars.right,
                newBottom
            )
            windowInsets
        }

        if (view.isAttachedToWindow) {
            ViewCompat.requestApplyInsets(view)
        } else {
            view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    v.removeOnAttachStateChangeListener(this)
                    ViewCompat.requestApplyInsets(v)
                }

                override fun onViewDetachedFromWindow(v: View) = Unit
            })
        }
    }
}
