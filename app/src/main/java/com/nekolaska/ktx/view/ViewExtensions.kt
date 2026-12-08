package com.nekolaska.ktx.view

import android.view.View
import android.widget.ImageView
import androidx.annotation.AttrRes
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.google.android.material.color.MaterialColors

fun ImageView.setColorFilterFromAttr(@AttrRes colorAttributeResId: Int) {
    setColorFilter(MaterialColors.getColor(this, colorAttributeResId))
}
/**
 * Registers the [block] lambda as [View.OnClickListener] to this View.
 *
 * If this View is not clickable, it becomes clickable.
 */
@Suppress("NOTHING_TO_INLINE")
inline fun View.onClick(block: View.OnClickListener) = setOnClickListener(block)

internal fun View.applyNavigationBarPadding(vararg paddedViews: View) =
    applyNavigationInsets(paddedViews.asList())

internal fun View.applyFixedFooterInsets(scroll: View, footer: View) =
    applyNavigationInsets(listOf(scroll, footer), horizontalOnly = scroll)

private fun View.applyNavigationInsets(paddedViews: List<View>, horizontalOnly: View? = null) {
    val initialPadding = paddedViews.associateWith { view ->
        Insets.of(view.paddingLeft, view.paddingTop, view.paddingRight, view.paddingBottom)
    }
    ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
        val safeArea = insets.getInsets(
            WindowInsetsCompat.Type.navigationBars() or WindowInsetsCompat.Type.displayCutout()
        )
        for ((view, padding) in initialPadding) {
            view.updatePadding(
                left = padding.left + safeArea.left,
                right = padding.right + safeArea.right,
                bottom = if (view === horizontalOnly) padding.bottom else padding.bottom + safeArea.bottom
            )
        }
        insets
    }
    ViewCompat.requestApplyInsets(this)
}
