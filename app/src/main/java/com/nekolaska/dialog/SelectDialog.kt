package com.nekolaska.dialog

import android.content.Context
import android.view.LayoutInflater
import androidx.recyclerview.widget.RecyclerView
import com.f3401pal.FileNode
import com.f3401pal.TreeNode
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.nekolaska.Builder.R
import com.nekolaska.Builder.databinding.DialogSelectBinding
import java.io.File

internal class SelectDialog(
    context: Context,
    root: TreeNode<FileNode>,
    decide: (Decision) -> Unit
) {
    sealed interface Decision {
        data class Remove(val files: List<File>) : Decision
        data object Keep : Decision
        data object CancelBuild : Decision
        data object Back : Decision
    }

    private var onDecision: ((Decision) -> Unit)? = decide
    private val binding = DialogSelectBinding.inflate(LayoutInflater.from(context))
    private val dialog = MaterialAlertDialogBuilder(context)
        .setTitle(R.string.select_file)
        .setView(binding.root)
        .setOnCancelListener { submit(Decision.Back) }
        .create()

    init {
        binding.tree.setRoots(listOf(root))
        val metrics = context.resources.displayMetrics
        binding.tree.layoutParams = binding.tree.layoutParams.apply {
            height = (metrics.heightPixels * 0.35f).toInt().coerceAtMost((360 * metrics.density).toInt())
        }
        fun selectedFiles() = root.getAllCheckedItems().map { it.file }.filter { it.extension.equals("smali", ignoreCase = true) }
        fun updateSelection() {
            val count = selectedFiles().size
            binding.selectionCount.text = context.resources.getQuantityString(R.plurals.build_class_selection_count, count, count)
            binding.btnRemove.isEnabled = count > 0
        }
        binding.tree.adapter?.registerAdapterDataObserver(object : RecyclerView.AdapterDataObserver() {
            override fun onChanged() = updateSelection()
        })
        updateSelection()
        binding.btnRemove.setOnClickListener {
            val files = selectedFiles()
            if (files.isNotEmpty()) submit(Decision.Remove(files))
        }
        binding.btnKeep.setOnClickListener { submit(Decision.Keep) }
        binding.btnCancel.setOnClickListener { submit(Decision.CancelBuild) }
        dialog.setCanceledOnTouchOutside(false)
    }

    fun show() = dialog.show()

    /** Teardown does not make a decision on behalf of the new view. */
    fun dismiss() {
        onDecision = null
        dialog.dismiss()
    }

    private fun submit(decision: Decision) {
        val submit = onDecision ?: return
        dismiss()
        submit(decision)
    }
}
