package com.nekolaska.dialog

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.nekolaska.Builder.R
import com.nekolaska.Builder.databinding.DialogPermissionBinding
import com.nekolaska.Builder.databinding.ItemPermissionBinding
import com.nekolaska.data.PermissionItem
import com.nekolaska.data.mergePermissionSelection
import com.nekolaska.ktx.view.fastScroller
import com.nekolaska.ktx.view.linearLayoutManager
import com.nekolaska.ktx.view.onClick
import com.nekolaska.utils.PermissionHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.zhanghai.android.fastscroll.PopupTextProvider

class PermissionDialog(
    context: FragmentActivity,
    private val owner: LifecycleOwner,
    private val current: List<String>,
    onApply: (List<String>) -> Unit
) : BottomSheetDialog(context) {
    private val binding = DialogPermissionBinding.inflate(layoutInflater)
    private var options: List<PermissionItem>? = null
    private var loadJob: Job? = null

    init {
        setContentView(binding.root)
        dismissWithAnimation = true
        behavior.skipCollapsed = true
        binding.recyclerView.apply {
            linearLayoutManager()
            fastScroller().setPadding(0, 16, 4, 16).build()
        }
        binding.cancelButton.onClick { dismiss() }
        binding.applyButton.onClick {
            val selection = options ?: return@onClick
            binding.applyButton.isEnabled = false
            onApply(mergePermissionSelection(current, selection))
            dismiss()
        }
    }

    override fun onStart() {
        super.onStart()
        behavior.state = BottomSheetBehavior.STATE_EXPANDED
        if (options != null) return
        loadJob = owner.lifecycleScope.launch {
            val loaded = try {
                withContext(Dispatchers.IO) {
                    PermissionHelper.instance.getPermissions().sortedBy { it.key }.onEach {
                        it.checked = it.key in current
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                binding.permissionStatus.setText(R.string.workflow_permissions_read_failed)
                return@launch
            }
            options = loaded
            binding.permissionStatus.isVisible = false
            binding.recyclerView.adapter = Adapter(loaded)
            binding.applyButton.isEnabled = true
        }
    }

    override fun onStop() {
        loadJob?.cancel()
        loadJob = null
        super.onStop()
    }

    private class ViewHolder(private val binding: ItemPermissionBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(item: PermissionItem) {
            binding.title.text = item.key
            binding.description.text = item.value
            binding.root.apply {
                isChecked = item.checked
                onClick {
                    item.checked = !item.checked
                    isChecked = item.checked
                }
            }
        }
    }

    private class Adapter(private val options: List<PermissionItem>) : RecyclerView.Adapter<ViewHolder>(),
        PopupTextProvider {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = ViewHolder(
            ItemPermissionBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        )

        override fun getItemCount() = options.size

        override fun getPopupText(view: View, position: Int) = options[position].key.take(1)

        override fun onBindViewHolder(holder: ViewHolder, position: Int) = holder.bind(options[position])
    }
}
