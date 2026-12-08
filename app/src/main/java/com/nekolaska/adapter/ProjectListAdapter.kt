package com.nekolaska.adapter

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.annotation.StringRes
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import coil3.dispose
import coil3.load
import com.google.android.material.color.MaterialColors
import com.nekolaska.Builder.R
import com.nekolaska.Builder.databinding.ItemProjectBinding
import com.nekolaska.data.ProjectItem
import com.nekolaska.ktx.context.getDrawableCompat
import com.nekolaska.ktx.graphic.setColorFilterFromAttr
import com.nekolaska.ktx.view.onClick
import me.zhanghai.android.fastscroll.PopupTextProvider

internal data class ProjectListEntry(val project: ProjectItem, @StringRes val issue: Int)

internal class ProjectListAdapter(
    private val onItemClick: (ProjectItem) -> Unit
) : ListAdapter<ProjectListEntry, ProjectListAdapter.ViewHolder>(object : DiffUtil.ItemCallback<ProjectListEntry>() {
    override fun areItemsTheSame(oldItem: ProjectListEntry, newItem: ProjectListEntry) =
        oldItem.project.file == newItem.project.file

    override fun areContentsTheSame(oldItem: ProjectListEntry, newItem: ProjectListEntry) = oldItem == newItem
}), PopupTextProvider {

    init {
        stateRestorationPolicy = StateRestorationPolicy.PREVENT_WHEN_EMPTY
    }

    inner class ViewHolder(private val binding: ItemProjectBinding) :
        RecyclerView.ViewHolder(binding.root) {
        fun unbind() = binding.icon.dispose()

        fun bind(entry: ProjectListEntry) {
            val item = entry.project
            binding.title.text = item.file.name
            val subtitle = binding.description
            if (entry.issue == 0) {
                subtitle.text = item.packageName
                subtitle.setTextColor(MaterialColors.getColor(subtitle, com.google.android.material.R.attr.colorOnSurfaceVariant))
            } else {
                subtitle.setText(entry.issue)
                subtitle.setTextColor(MaterialColors.getColor(subtitle, androidx.appcompat.R.attr.colorError))
            }
            itemView.onClick { onItemClick.invoke(item) }
            val defaultIcon = itemView.context.getDrawableCompat(R.drawable.ic_project)!!.apply {
                setColorFilterFromAttr(
                    itemView.context,
                    android.R.attr.colorPrimary
                )
            }
            binding.icon.dispose()
            binding.icon.setImageDrawable(defaultIcon)
            item.iconPath?.let { binding.icon.load(it) }
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        return ViewHolder(
            ItemProjectBinding.inflate(
                LayoutInflater.from(parent.context),
                parent,
                false
            )
        )
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) =
        holder.bind(getItem(position))

    override fun getPopupText(view: View, position: Int) =
        getItem(position).project.file.name.take(1)

    override fun onViewRecycled(holder: ViewHolder) = holder.unbind()
}
