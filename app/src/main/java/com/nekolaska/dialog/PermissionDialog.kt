package com.nekolaska.dialog

import android.animation.ValueAnimator
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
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
import com.nekolaska.ktx.view.finishPanelMotion
import com.nekolaska.ktx.view.linearLayoutManager
import com.nekolaska.ktx.view.onClick
import com.nekolaska.ktx.view.revealLoadedPanel
import com.nekolaska.utils.PermissionHelper
import com.nekolaska.widget.SkeletonShape
import com.nekolaska.widget.configureSkeleton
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
    private val motionLifecycle = LifecycleEventObserver { _, event ->
        when (event) {
            Lifecycle.Event.ON_START -> {
                dismissWithAnimation = ValueAnimator.areAnimatorsEnabled()
                if (loadJob?.isActive == true) binding.permissionLoading.root.showIfSlow()
            }
            Lifecycle.Event.ON_STOP -> finishMotion()
            else -> Unit
        }
    }

    init {
        setContentView(binding.root)
        behavior.skipCollapsed = true
        binding.permissionLoading.configureSkeleton(SkeletonShape.PERMISSIONS, R.string.workflow_permissions_loading)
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
        if (options == null) loadOptions()
        owner.lifecycle.addObserver(motionLifecycle)
    }

    private fun loadOptions() {
        val placeholder = binding.permissionLoading.root
        binding.permissionStatus.isVisible = false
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
                placeholder.clear()
                binding.permissionStatus.setText(R.string.workflow_permissions_read_failed)
                binding.permissionStatus.isVisible = true
                return@launch
            }
            val showedPlaceholder = placeholder.isVisible
            placeholder.clear()
            options = loaded
            binding.recyclerView.adapter = Adapter(loaded)
            binding.recyclerView.isVisible = true
            if (showedPlaceholder) binding.recyclerView.revealLoadedPanel()
            binding.applyButton.isEnabled = true
        }
    }

    override fun onStop() {
        owner.lifecycle.removeObserver(motionLifecycle)
        loadJob?.cancel()
        loadJob = null
        finishMotion()
        super.onStop()
    }

    private fun finishMotion() {
        binding.permissionLoading.root.clear()
        binding.recyclerView.finishPanelMotion()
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
