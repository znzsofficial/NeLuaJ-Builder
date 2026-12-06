package com.nekolaska.fragments

import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AlertDialog
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import coil3.load
import com.google.android.material.chip.Chip
import com.google.android.material.color.MaterialColors
import com.nekolaska.Builder.R
import com.nekolaska.Builder.databinding.FragmentDetailBinding
import com.nekolaska.MainActivity
import com.nekolaska.base.ProviderFragment
import com.nekolaska.data.InitConfigFile
import com.nekolaska.data.ProjectItem
import com.nekolaska.data.StaleInitConfigException
import com.nekolaska.ktx.io.InitConfigBusyException
import com.nekolaska.data.manifestPermissionName
import com.nekolaska.dialog.ConfigDialog
import com.nekolaska.dialog.PermissionDialog
import com.nekolaska.ktx.context.alertDialog
import com.nekolaska.ktx.dialog.negativeButton
import com.nekolaska.ktx.dialog.positiveButton
import com.nekolaska.ktx.view.onClick
import com.nekolaska.utils.PermissionHelper
import com.nekolaska.utils.Toaster
import kotlin.properties.Delegates

class ProjectDetailFragment : ProviderFragment() {
    companion object {
        private const val ARG_PROJECT = "arg_project"
        fun newInstance(project: ProjectItem) = ProjectDetailFragment().apply {
            arguments = Bundle().apply { putParcelable(ARG_PROJECT, project) }
        }
    }

    private val project: ProjectItem by lazy {
        @Suppress("DEPRECATION")
        requireArguments().getParcelable(ARG_PROJECT)!!
    }
    private var colorPrimary by Delegates.notNull<Int>()
    private val session by lazy { ViewModelProvider(this)[ProjectConfigSession::class.java] }
    private val initFile get() = project.file.resolve("init.lua")
    private var editDialog: Dialog? = null
    private var configDialog: ConfigDialog? = null
    private var notice: AlertDialog? = null
    private var _binding: FragmentDetailBinding? = null
    private val binding get() = _binding!!

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentDetailBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onResume() {
        super.onResume()
        activity?.setTitle(R.string.title_project_settings)
        if (editDialog != null) return
        val restored = session.openForm
        if (restored != null && session.editor != null) {
            openConfigEditor(restored)
        } else if (session.editor?.isDirty != true) {
            reloadConfig()
        }
    }

    override fun onAttach(context: Context) {
        super.onAttach(context)
        colorPrimary = MaterialColors.getColor(
            context,
            android.R.attr.colorPrimary,
            0
        )
    }

    private fun refreshDraft() {
        val config = session.editor?.draft
        val visibility = if (config == null) View.GONE else View.VISIBLE
        binding.configCard.visibility = visibility
        binding.permissionCard.visibility = visibility
        binding.saveButton.isEnabled = config != null
        binding.buildButton.isEnabled = config != null
        if (config == null) return
        binding.valAppName.text = config.appName
        binding.valPackageName.text = config.packageName
        binding.valVersion.text = "${config.versionName} (${config.versionCode})"
        binding.valSdk.text = "Min: ${config.minSDK}  |  Target: ${config.targetSDK}"
        binding.valDebug.text = config.debuggable.toString()
        refreshPermissions(config.userPermission)
    }

    private fun refreshPermissions(permissionList: List<String>) {
        val chipGroup = binding.permissionChipGroup
        chipGroup.removeAllViews()
        if (permissionList.isEmpty()) {
            binding.noPermissionHint.visibility = View.VISIBLE
            chipGroup.visibility = View.GONE
        } else {
            binding.noPermissionHint.visibility = View.GONE
            chipGroup.visibility = View.VISIBLE
            val helper = PermissionHelper.instance
            permissionList.forEach { perm ->
                val chip = Chip(requireContext()).apply {
                    val manifestName = manifestPermissionName(perm)
                    val friendlyName = manifestName?.let(helper::getName)
                    text = if (!friendlyName.isNullOrBlank() && friendlyName != manifestName && friendlyName != perm) {
                        "$friendlyName ($perm)"
                    } else perm
                    isCheckable = false
                    isClickable = false
                    setChipBackgroundColorResource(android.R.color.transparent)
                    chipStrokeWidth = 1f.dp
                    chipStrokeColor = ColorStateList.valueOf(
                        MaterialColors.getColor(this, com.google.android.material.R.attr.colorOutline)
                    )
                    shapeAppearanceModel = shapeAppearanceModel.toBuilder()
                        .setAllCornerSizes(12f.dp)
                        .build()
                }
                chipGroup.addView(chip)
            }
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        applyBottomBarInsets()

        // 顶部项目卡片
        binding.projectDirName.text = project.file.name
        binding.projectPath.text = project.file.absolutePath
        project.iconPath?.let { binding.projectIcon.load(it) }
        binding.buildHistory.onClick {
            activity<MainActivity> { setFragment(BuildHistoryFragment.newInstance(project)) }
        }

        // 编辑配置入口
        binding.btnEditConfig.onClick { openConfigEditor() }

        // 编辑权限入口
        binding.btnEditPermissions.onClick {
            val editor = session.editor ?: return@onClick
            val current = editor.draft.userPermission
            editDialog = PermissionDialog(requireActivity(), viewLifecycleOwner, current) { selection ->
                editDialog = null
                editor.draft = editor.draft.copy(userPermission = selection)
                if (_binding != null) refreshPermissions(editor.draft.userPermission)
            }
        }

        // 保存文件
        binding.saveButton.onClick {
            val editor = session.editor ?: return@onClick
            if (saveConfig(editor)) Toaster.instance.show(R.string.save_success.strRes())
        }

        // 下一步：前往打包配置
        binding.buildButton.onClick { build() }
        refreshDraft()
    }

    private fun openConfigEditor(restored: ConfigDialog.Form? = null) {
        val editor = session.editor ?: return
        session.openForm = null
        val editorDialog = ConfigDialog(requireActivity(), editor.draft, restored) { updated ->
            editor.draft = updated
            refreshDraft()
        }
        editorDialog.dialog.setOnDismissListener {
            editDialog = null
            configDialog = null
        }
        configDialog = editorDialog
        editDialog = editorDialog.dialog
    }

    private fun reloadConfig(): InitConfigFile? {
        val editor = try {
            InitConfigFile.open(initFile)
        } catch (error: Exception) {
            if (session.editor?.isDirty != true) {
                session.editor = null
                refreshDraft()
            }
            showConfigError(R.string.error_invalid_config, error.message ?: error.toString())
            return null
        }
        session.editor = editor
        notice?.dismiss()
        refreshDraft()
        return editor
    }

    private fun saveConfig(editor: InitConfigFile): Boolean {
        try {
            editor.save()
            refreshDraft()
            return true
        } catch (_: StaleInitConfigException) {
            showStaleConfig()
        } catch (_: InitConfigBusyException) {
            showConfigError(R.string.save_fail, getString(R.string.config_save_busy))
        } catch (error: Exception) {
            showConfigError(R.string.save_fail, error.message ?: error.toString())
        }
        return false
    }

    private fun build() {
        val editor = session.editor ?: return
        if (!editor.isDirty) {
            openBuildOptions()
            return
        }
        try {
            editor.requireUnchanged()
        } catch (_: StaleInitConfigException) {
            showStaleConfig()
            return
        }
        notice = requireContext().alertDialog(
            getString(R.string.config_not_save), getString(R.string.config_not_save_message)
        ) {
            positiveButton(R.string.save) { if (saveConfig(editor)) openBuildOptions() }
            negativeButton(android.R.string.cancel) { it.dismiss() }
        }
    }

    private fun openBuildOptions() {
        val latest = reloadConfig() ?: return
        val errors = latest.validationErrors()
        if (errors.isNotEmpty()) {
            showConfigError(R.string.error_invalid_config, errors.joinToString("\n"))
            return
        }
        val config = latest.draft
        val title = config.appName.ifBlank { project.file.name }
        val packageVersion = "${config.packageName} · ${config.versionName} (${config.versionCode})"
        activity<MainActivity> { setFragment(AppProcessFragment.newInstance(project, title, packageVersion)) }
    }

    private fun showStaleConfig() {
        notice?.dismiss()
        notice = requireContext().alertDialog(
            getString(R.string.config_changed_title), getString(R.string.config_changed_message)
        ) {
            positiveButton(R.string.config_keep_editing) { it.dismiss() }
            negativeButton(R.string.config_reload_discard) { reloadConfig() }
        }
    }

    private fun showConfigError(title: Int, detail: String) {
        val location = getString(R.string.config_open_in_ide, initFile.absolutePath)
        notice?.dismiss()
        notice = requireContext().alertDialog(getString(title), "$detail\n\n$location") {
            positiveButton(android.R.string.ok) { it.dismiss() }
        }
    }

    private fun applyBottomBarInsets() {
        val scrollPadding = binding.contentScroll.paddingBottom
        val barPadding = binding.bottomBar.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.bottomBar) { bar, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            bar.updatePadding(bottom = barPadding + bars.bottom)
            binding.contentScroll.updatePadding(bottom = scrollPadding + bars.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(binding.bottomBar)
    }

    override fun onDestroyView() {
        configDialog?.let { session.openForm = it.form() }
        editDialog?.dismiss()
        editDialog = null
        configDialog = null
        notice?.dismiss()
        notice = null
        super.onDestroyView()
        _binding = null
    }
}

internal class ProjectConfigSession : ViewModel() {
    var editor: InitConfigFile? = null
    var openForm: ConfigDialog.Form? = null
}
