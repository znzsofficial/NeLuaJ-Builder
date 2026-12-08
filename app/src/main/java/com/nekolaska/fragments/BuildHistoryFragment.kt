package com.nekolaska.fragments

import android.content.Context
import android.os.Bundle
import android.os.Environment
import android.text.format.DateFormat
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import coil3.load
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.nekolaska.Builder.R
import com.nekolaska.Builder.databinding.FragmentBuildHistoryBinding
import com.nekolaska.Builder.databinding.ItemBuildHistoryBinding
import com.nekolaska.Builder.databinding.ItemBuildHistoryReceiptBinding
import com.nekolaska.apk.ApkHandoffTarget
import com.nekolaska.apk.ApkIdentity
import com.nekolaska.apk.BuildHistoryEntry
import com.nekolaska.apk.HISTORY_LIMIT
import com.nekolaska.apk.historyProjectPath
import com.nekolaska.apk.readBuildHistory
import com.nekolaska.apk.resolveSelectedProject
import com.nekolaska.base.ProviderFragment
import com.nekolaska.data.InitConfigContract
import com.nekolaska.data.ProjectItem
import com.nekolaska.ktx.view.applyNavigationBarPadding
import com.nekolaska.ktx.view.linearLayoutManager
import com.nekolaska.utils.ApkHandoff
import com.nekolaska.utils.copyBuildValue
import com.nekolaska.utils.displayIdentity
import com.nekolaska.utils.groupDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Date

class BuildHistoryFragment : ProviderFragment() {
    companion object {
        private const val ARG_PROJECT = "arg_project"

        fun newInstance(project: ProjectItem) = BuildHistoryFragment().apply {
            arguments = Bundle().apply { putParcelable(ARG_PROJECT, project) }
        }
    }

    private val project: ProjectItem by lazy {
        @Suppress("DEPRECATION")
        requireArguments().getParcelable(ARG_PROJECT)!!
    }
    private var binding: FragmentBuildHistoryBinding? = null
    private var loadJob: Job? = null
    private val apkHandoff = ApkHandoff(this)
    private var details: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        apkHandoff.restore(savedInstanceState)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        apkHandoff.save(outState)
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        return FragmentBuildHistoryBinding.inflate(inflater, container, false).also { binding = it }.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val views = checkNotNull(binding)
        views.projectName.text = project.file.name
        project.iconPath?.let { views.projectIcon.load(it) }
        val adapter = HistoryAdapter(::showEntry)
        views.historyList.linearLayoutManager()
        views.historyList.adapter = adapter
        views.historyRetry.setOnClickListener { loadHistory(views, adapter) }

        view.applyNavigationBarPadding(view)
    }

    override fun onResume() {
        super.onResume()
        activity?.setTitle(R.string.build_history_title)
        val views = binding ?: return
        apkHandoff.onResume()
        loadHistory(views, views.historyList.adapter as HistoryAdapter)
    }

    private fun loadHistory(views: FragmentBuildHistoryBinding, adapter: HistoryAdapter) {
        loadJob?.cancel()
        views.historyProgress.isVisible = true
        views.historyHint.isVisible = false
        views.historyStatus.isVisible = false
        views.historyRetry.isVisible = false
        loadJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                val entries = withContext(Dispatchers.IO) {
                    val storage = Environment.getExternalStorageDirectory()
                    val folder = resolveSelectedProject(project.file, storage)
                    val savedPackage = runCatching {
                        val source = InitConfigContract.readSource(folder.resolve("init.lua"))
                        InitConfigContract.literalIdentity(source).second
                    }.getOrNull()
                    val job = currentCoroutineContext()
                    readBuildHistory(storage, historyProjectPath(folder, storage), savedPackage) { job.ensureActive() }
                }
                adapter.submitList(entries)
                views.historyHint.isVisible = entries.isNotEmpty()
                if (entries.isEmpty()) {
                    views.historyStatus.setText(R.string.history_empty)
                    views.historyStatus.isVisible = true
                } else if (entries.size == HISTORY_LIMIT) {
                    views.historyStatus.text = getString(R.string.history_limit, HISTORY_LIMIT)
                    views.historyStatus.isVisible = true
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                adapter.submitList(emptyList())
                views.historyStatus.setText(R.string.history_load_failed)
                views.historyStatus.isVisible = true
                views.historyRetry.isVisible = true
            }
            views.historyProgress.isVisible = false
        }
    }

    private fun showEntry(entry: BuildHistoryEntry) {
        val owner = binding ?: return
        if (apkHandoff.busy || details?.isShowing == true) return
        val context = requireContext()
        val target = entry.target
        val receipt = ItemBuildHistoryReceiptBinding.inflate(layoutInflater)
        val file = Environment.getExternalStorageDirectory().resolve("LuaJ/Builds").resolve(target.apkName)
        receipt.bindReceipt(target, file, entry.base, entry.schemes, entry.modifiedAt)
        val content = ScrollView(context).apply {
            val inset = 24f.dp.toInt()
            setPadding(inset, 8f.dp.toInt(), inset, 0)
            addView(receipt.root)
        }
        details = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.history_record_title)
            .setView(content)
            .setNegativeButton(R.string.history_close_record, null)
            .setNeutralButton(R.string.build_share) { _, _ ->
                if (owner === binding && isResumed) apkHandoff.start(target, install = false)
            }
            .setPositiveButton(R.string.install) { _, _ ->
                if (owner === binding && isResumed) apkHandoff.start(target, install = true)
            }
            .show()
    }

    override fun onDestroyView() {
        details?.dismiss()
        details = null
        binding?.historyList?.adapter = null
        binding = null
        super.onDestroyView()
    }
}

internal fun ItemBuildHistoryReceiptBinding.bindReceipt(
    target: ApkHandoffTarget,
    file: File,
    base: ApkIdentity,
    schemes: List<String>,
    modifiedAt: Long? = null
) {
    val context = root.context
    apkName.text = target.apkName
    apkIdentity.text = context.displayIdentity(target.app)
    apkSize.text = context.getString(R.string.history_apk_size, target.apkSize)
    apkTime.isVisible = modifiedAt != null
    apkTime.text = modifiedAt?.let { context.getString(R.string.history_file_time, context.historyTime(it)) }
    apkPath.text = context.getString(R.string.build_artifact_path, file.absolutePath)
    baseIdentity.text = context.displayIdentity(base)
    signingSchemes.text = context.getString(R.string.history_signing_schemes, schemes.joinToString())
    v4Note.isVisible = "V4" in schemes
    signerFingerprint.text = context.getString(R.string.build_certificate_fingerprint, target.certificateSha256.groupDigest())
    apkDigest.text = context.getString(R.string.history_apk_digest, target.apkSha256.groupDigest())
    toggleVerification.setOnClickListener {
        verificationDetails.isVisible = !verificationDetails.isVisible
        toggleVerification.setText(
            if (verificationDetails.isVisible) R.string.history_hide_verification else R.string.history_show_verification
        )
    }
    copyPath.setOnClickListener {
        root.copyBuildValue(R.string.history_copy_path, file.absolutePath, R.string.history_path_copied)
    }
    copySignerFingerprint.setOnClickListener {
        root.copyBuildValue(R.string.build_copy_certificate, target.certificateSha256, R.string.build_certificate_copied)
    }
    copyApkDigest.setOnClickListener {
        root.copyBuildValue(R.string.history_copy_apk_digest, target.apkSha256, R.string.history_digest_copied)
    }
}

private fun Context.historyVersion(identity: ApkIdentity): String =
    getString(R.string.history_version, identity.versionName?.preview() ?: getString(R.string.build_no_version_name), identity.versionCode)

private fun String.preview(): String = if (length <= 180) this else take(180) + "…"

private fun Context.historyTime(timestamp: Long): String {
    val date = Date(timestamp)
    return "${DateFormat.getDateFormat(this).format(date)} · ${DateFormat.getTimeFormat(this).format(date)}"
}

private class HistoryAdapter(private val open: (BuildHistoryEntry) -> Unit) :
    ListAdapter<BuildHistoryEntry, HistoryAdapter.Holder>(object : DiffUtil.ItemCallback<BuildHistoryEntry>() {
        override fun areItemsTheSame(old: BuildHistoryEntry, new: BuildHistoryEntry) = old.target.apkName == new.target.apkName
        override fun areContentsTheSame(old: BuildHistoryEntry, new: BuildHistoryEntry) = old == new
    }) {

    init {
        stateRestorationPolicy = StateRestorationPolicy.PREVENT_WHEN_EMPTY
    }

    class Holder(val binding: ItemBuildHistoryBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(ItemBuildHistoryBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val entry = getItem(position)
        val context = holder.itemView.context
        holder.binding.buildVersion.text = context.historyVersion(entry.target.app)
        holder.binding.buildFilename.text = entry.target.apkName
        holder.binding.buildTime.text = context.getString(
            R.string.history_row_meta, context.historyTime(entry.modifiedAt), entry.target.apkSize
        )
        holder.itemView.setOnClickListener { open(entry) }
    }
}
