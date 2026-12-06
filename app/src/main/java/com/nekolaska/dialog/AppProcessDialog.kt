package com.nekolaska.dialog

import android.app.Dialog
import android.content.Context
import android.graphics.Color.TRANSPARENT
import androidx.core.graphics.drawable.toDrawable
import com.nekolaska.Builder.databinding.DialogProcessBinding

class AppProcessDialog(context: Context) : Dialog(context) {
    private val binding = DialogProcessBinding.inflate(layoutInflater).apply {
        setContentView(root)
        setCancelable(false)
        setCanceledOnTouchOutside(false)
    }

    init {
        window?.apply {
            setBackgroundDrawable(TRANSPARENT.toDrawable())
            // 固定窗口尺寸，防止文字变化时抖动
            val width = (240 * context.resources.displayMetrics.density).toInt()
            setLayout(width, android.view.WindowManager.LayoutParams.WRAP_CONTENT)
        }
    }

    fun setMessage(message: String) {
        binding.dialogText.post {
            binding.dialogText.text = message
        }
    }
}