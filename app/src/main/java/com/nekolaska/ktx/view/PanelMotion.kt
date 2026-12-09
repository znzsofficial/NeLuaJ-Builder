package com.nekolaska.ktx.view

import android.animation.ValueAnimator
import android.view.View
import android.view.animation.DecelerateInterpolator

internal fun View.revealLoadedPanel() {
    finishPanelMotion()
    if (!isShown || !ValueAnimator.areAnimatorsEnabled()) return
    alpha = 0.8f
    animate().alpha(1f).setDuration(140L).setInterpolator(DecelerateInterpolator()).start()
}

internal fun View.finishPanelMotion() {
    animate().cancel()
    alpha = 1f
}
