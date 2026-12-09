package com.nekolaska.fragments

import android.animation.ValueAnimator
import android.transition.ChangeBounds
import android.transition.Fade
import android.transition.TransitionManager
import android.transition.TransitionSet
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import com.nekolaska.Builder.R

private const val BUILD_MOTION_DURATION = 180L
private val buildMotionEasing = PathInterpolator(0.2f, 0f, 0f, 1f)

private fun View.canAnimateBuildChange() = isLaidOut && isAttachedToWindow && ValueAnimator.areAnimatorsEnabled()

internal fun ViewGroup.finishBuildDisclosure() = TransitionManager.endTransitions(this)

internal fun ViewGroup.beginBuildDisclosure(vararg details: View) {
    finishBuildDisclosure()
    if (!canAnimateBuildChange()) return

    val fade = Fade()
    details.forEach { fade.addTarget(it) }
    val transition = TransitionSet()
        .addTransition(ChangeBounds())
        .addTransition(fade)
        .setDuration(BUILD_MOTION_DURATION)
        .setInterpolator(buildMotionEasing)
    TransitionManager.beginDelayedTransition(this, transition)
}

internal fun ViewGroup.renderBuildDisclosure(
    header: View,
    content: View,
    chevron: View,
    expanded: Boolean,
    animate: Boolean = false
) {
    if (animate) beginBuildDisclosure(content)
    content.isVisible = expanded
    ViewCompat.setStateDescription(
        header,
        context.getString(if (expanded) R.string.workflow_expanded else R.string.workflow_collapsed)
    )

    val rotation = if (expanded) 90f else 0f
    chevron.animate().cancel()
    if (animate && chevron.canAnimateBuildChange()) {
        chevron.animate().rotation(rotation).setDuration(BUILD_MOTION_DURATION)
            .setInterpolator(buildMotionEasing).start()
    } else {
        chevron.rotation = rotation
    }
}
