package com.nekolaska.widget

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import android.widget.LinearLayout
import androidx.annotation.StringRes
import androidx.core.view.isVisible
import com.google.android.material.color.MaterialColors
import com.nekolaska.Builder.databinding.ViewLoadingSkeletonBinding
import kotlin.math.roundToInt
import com.google.android.material.R as MaterialR

private const val PLACEHOLDER_DELAY_MS = 180L

internal class LoadingSkeleton(context: Context, attributes: AttributeSet) : LinearLayout(context, attributes) {
    var loadingMessage: CharSequence? = null
    private val reveal = Runnable {
        isVisible = true
        contentDescription = loadingMessage
    }

    fun showIfSlow() {
        removeCallbacks(reveal)
        postDelayed(reveal, PLACEHOLDER_DELAY_MS)
    }

    fun clear() {
        removeCallbacks(reveal)
        isVisible = false
        contentDescription = null
    }

    override fun onDetachedFromWindow() {
        clear()
        super.onDetachedFromWindow()
    }
}

internal fun ViewLoadingSkeletonBinding.configureSkeleton(shape: SkeletonShape, @StringRes message: Int) {
    skeletonShapes.shape = shape
    root.loadingMessage = root.context.getText(message)
}

internal enum class SkeletonShape(val rowHeight: Float, val gap: Float, val top: Float) {
    PROJECTS(76f, 8f, 4f),
    HISTORY(76f, 8f, 0f),
    PERMISSIONS(58f, 6f, 3f),
    IDENTITY(22f, 0f, 0f)
}

internal class SkeletonShapesView(context: Context, attributes: AttributeSet) : View(context, attributes) {
    var shape = SkeletonShape.PROJECTS
        set(value) {
            field = value
            requestLayout()
            invalidate()
        }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val card = MaterialColors.getColor(this, MaterialR.attr.colorSurfaceContainerLow)
    private val outline = MaterialColors.getColor(this, MaterialR.attr.colorOutlineVariant)
    private val placeholder = MaterialColors.getColor(this, MaterialR.attr.colorSurfaceVariant)
    private val density get() = resources.displayMetrics.density
    private val rowCount get() = if (shape == SkeletonShape.IDENTITY) 1 else 3
    private val rowHeight: Float
        get() {
            val fontGrowth = (resources.configuration.fontScale - 1).coerceAtLeast(0f)
            return shape.rowHeight * (1 + 0.6f * fontGrowth)
        }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val height = shape.top + rowCount * rowHeight + (rowCount - 1) * shape.gap
        setMeasuredDimension(
            resolveSize(suggestedMinimumWidth, widthMeasureSpec),
            resolveSize((height * density).roundToInt(), heightMeasureSpec)
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val scale = density
        val rowWidth = width / scale
        val saved = canvas.save()
        if (layoutDirection == LAYOUT_DIRECTION_RTL) {
            canvas.translate(width.toFloat(), 0f)
            canvas.scale(-scale, scale)
        } else {
            canvas.scale(scale, scale)
        }
        val measuredRowHeight = rowHeight
        if (shape == SkeletonShape.IDENTITY) {
            paint.color = placeholder
            canvas.block(0f, (measuredRowHeight - 10f) / 2, rowWidth * 0.55f, 10f, 5f)
        } else {
            for (row in 0 until rowCount) {
                val top = shape.top + row * (measuredRowHeight + shape.gap)
                if (top * scale >= height) break
                drawRow(canvas, top, rowWidth, measuredRowHeight)
            }
        }
        canvas.restoreToCount(saved)
    }

    private fun drawRow(canvas: Canvas, top: Float, width: Float, height: Float) {
        val project = shape == SkeletonShape.PROJECTS
        val history = shape == SkeletonShape.HISTORY
        val permission = shape == SkeletonShape.PERMISSIONS
        val center = top + height / 2
        if (permission) {
            paint.color = outline
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1f
            canvas.block(16.5f, top + 0.5f, width - 33f, height - 1f, 12f)
            paint.style = Paint.Style.FILL
        } else {
            paint.color = card
            canvas.block(16f, top, width - 32f, height, 16f)
        }
        paint.color = placeholder
        val textStart = if (project) 96f else if (history) 32f else 30f
        val textEndInset = if (permission) 30f else 58f
        val textWidth = width - textStart - textEndInset
        if (project) canvas.block(32f, center - 24f, 48f, 48f, 12f)
        canvas.block(textStart, center - if (history) 21f else 13f, textWidth * 0.64f, 11f, 5f)
        canvas.block(textStart, center + if (history) -4f else 5f, textWidth * 0.86f, 8f, 4f)
        if (history) canvas.block(textStart, center + 10f, textWidth * 0.48f, 8f, 4f)
    }

    private fun Canvas.block(left: Float, top: Float, width: Float, height: Float, radius: Float) {
        if (width > 0) drawRoundRect(left, top, left + width, top + height, radius, radius, paint)
    }
}
