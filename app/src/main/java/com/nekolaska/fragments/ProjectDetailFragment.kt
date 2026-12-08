package com.nekolaska.fragments

import android.app.Dialog
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.OnBackPressedCallback
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import coil3.load
import com.nekolaska.Builder.R
import com.nekolaska.Builder.databinding.FragmentDetailBinding
import com.nekolaska.MainActivity
import com.nekolaska.base.ProviderFragment
import com.nekolaska.data.InitConfigContract
import com.nekolaska.data.InitConfigException
import com.nekolaska.data.InitConfigFile
import com.nekolaska.data.ProjectInitValues
import com.nekolaska.data.ProjectItem
import com.nekolaska.data.StaleInitConfigException
import com.nekolaska.data.manifestPermissionName
import com.nekolaska.dialog.ConfigDialog
import com.nekolaska.dialog.PermissionDialog
import com.nekolaska.ktx.context.alertDialog
import com.nekolaska.ktx.io.InitConfigBusyException
import com.nekolaska.ktx.view.applyFixedFooterInsets
import com.nekolaska.ktx.view.onClick
import com.nekolaska.utils.PermissionHelper
import org.luaj.LuaError
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes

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
    private val session by lazy { ViewModelProvider(this)[ProjectConfigSession::class.java] }
    private val initFile get() = project.file.resolve("init.lua")
    private var editDialog: Dialog? = null
    private var configDialog: ConfigDialog? = null
    private var notice: AlertDialog? = null
    private var _binding: FragmentDetailBinding? = null
    private val binding get() = _binding!!
    private val draftBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            confirmDiscard(R.string.workflow_discard_changes, R.string.workflow_discard_leave) {
                if (!parentFragmentManager.isStateSaved) {
                    isEnabled = false
                    requireActivity().onBackPressedDispatcher.onBackPressed()
                }
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentDetailBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, draftBack)
        view.applyFixedFooterInsets(binding.contentScroll, binding.bottomActions)

        binding.configPath.text = initFile.absolutePath
        project.iconPath?.let { binding.projectIcon.load(it) }
        binding.buildHistory.onClick {
            activity<MainActivity> { setFragment(BuildHistoryFragment.newInstance(project)) }
        }
        binding.btnEditConfig.onClick { openConfigEditor() }
        binding.btnEditPermissions.onClick { openPermissions() }
        binding.reloadButton.onClick {
            if (session.editor?.isDirty == true) {
                confirmDiscard(R.string.config_reload_discard, R.string.workflow_discard_reload) { reloadConfig() }
            } else {
                reloadConfig()
            }
        }
        binding.saveButton.onClick { session.editor?.let(::saveConfig) }
        binding.buildButton.onClick { openBuildOptions() }
        render()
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

    private fun render() {
        val editor = session.editor
        val config = editor?.draft
        val dirty = editor?.isDirty == true
        draftBack.isEnabled = dirty
        val validation = editor?.let(::validationProblem)
        val issue = session.problem ?: validation

        with(binding) {
            projectName.text = config?.appName?.takeIf(String::isNotBlank) ?: project.file.name
            projectPackageVersion.isVisible = config != null
            if (config != null) projectPackageVersion.text = packageVersion(config)

            configState.isVisible = config != null
            configState.setText(if (dirty) R.string.workflow_config_draft else R.string.workflow_config_saved)
            configInfo.isVisible = config != null
            permissionInfo.isVisible = config != null
            configProblem.isVisible = issue != null
            if (issue != null) {
                problemTitle.setText(issue.title)
                problemDetail.isVisible = !issue.detail.isNullOrBlank()
                problemDetail.text = issue.detail
            }
            reloadButton.isVisible = issue?.requiresReload == true

            val canContinue = editor != null && issue?.requiresReload != true && validation == null
            saveButton.isVisible = dirty
            saveButton.isEnabled = canContinue
            buildButton.isEnabled = canContinue
            buildButton.setText(if (dirty) R.string.workflow_save_continue else R.string.title_build_options)
            if (config != null) {
                configSdk.text = getString(R.string.workflow_config_sdk, config.minSDK, config.targetSDK)
                configDebug.setText(if (config.debuggable) R.string.workflow_debug_on else R.string.workflow_debug_off)
                permissions.text = if (config.userPermission.isEmpty()) getString(R.string.no_permissions)
                    else config.userPermission.joinToString("\n", transform = ::permissionLabel)
            }
        }
    }

    private fun packageVersion(config: ProjectInitValues): String = getString(
        R.string.workflow_project_identity,
        config.packageName.ifBlank { getString(R.string.workflow_project_missing_package) },
        config.versionName,
        config.versionCode
    )

    private fun permissionLabel(permission: String): String {
        val manifestName = manifestPermissionName(permission) ?: return permission
        val name = PermissionHelper.instance.getName(manifestName)
        return if (name.isBlank() || name == manifestName || name == permission) permission else "$name ($permission)"
    }

    private fun validationProblem(editor: InitConfigFile): ConfigProblem? {
        val errors = if (editor.isDirty) InitConfigContract.validate(editor.draft) else editor.validationErrors()
        if (errors.isEmpty()) return null
        val title = if (editor.draft.packageName.isBlank()) R.string.workflow_project_missing_package
            else R.string.error_invalid_config
        val detail = errors.joinToString("\n")
        val editInSource = errors.any { it.key == "NeLuaJ_Theme" || it.key == "theme" || it.key == "user_permission" }
        return if (editInSource) {
            ConfigProblem(title, "$detail\n${getString(R.string.workflow_config_check_source)}", requiresReload = true)
        } else {
            ConfigProblem(title, detail)
        }
    }

    private fun openConfigEditor(restored: ConfigDialog.Form? = null) {
        val editor = session.editor ?: return
        session.openForm = null
        val form = ConfigDialog(requireActivity(), editor.draft, restored) { updated ->
            updateDraft(editor, updated)
        }
        configDialog = form
        editDialog = form.dialog
        form.dialog.setOnDismissListener {
            editDialog = null
            configDialog = null
        }
    }

    private fun openPermissions() {
        val editor = session.editor ?: return
        val dialog = PermissionDialog(requireActivity(), viewLifecycleOwner, editor.draft.userPermission) { selection ->
            updateDraft(editor, editor.draft.copy(userPermission = selection))
        }
        editDialog = dialog
        dialog.setOnDismissListener { editDialog = null }
        dialog.show()
    }

    private fun updateDraft(editor: InitConfigFile, edited: ProjectInitValues) {
        editor.draft = edited
        if (!editor.isDirty && session.problem?.requiresReload == false) session.problem = null
        render()
    }

    private fun reloadConfig(): InitConfigFile? {
        val editor = try {
            val attributes = Files.readAttributes(initFile.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            if (!attributes.isRegularFile) return showLoadError(R.string.workflow_project_invalid_config_file)
            InitConfigFile.open(initFile)
        } catch (_: NoSuchFileException) {
            return showLoadError(R.string.workflow_project_missing_config)
        } catch (error: Exception) {
            val title = when {
                error is InitConfigException || error.cause is LuaError || error.cause is StackOverflowError ->
                    R.string.error_invalid_config
                else -> R.string.workflow_project_config_read_failed
            }
            return showLoadError(title, error.message ?: error.toString())
        }
        session.editor = editor
        session.problem = null
        render()
        return editor
    }

    private fun showLoadError(@StringRes title: Int, detail: String? = null): InitConfigFile? {
        if (session.editor?.isDirty != true) session.editor = null
        val hint = getString(R.string.workflow_config_check_source)
        session.problem = ConfigProblem(title, listOfNotNull(detail, hint).joinToString("\n"), requiresReload = true)
        render()
        return null
    }

    private fun saveConfig(editor: InitConfigFile): Boolean {
        session.problem = try {
            editor.save()
            null
        } catch (error: StaleInitConfigException) {
            if (error.cause == null) {
                ConfigProblem(R.string.config_changed_title, getString(R.string.config_changed_message), requiresReload = true)
            } else {
                val detail = listOfNotNull(
                    getString(R.string.workflow_project_config_read_failed),
                    error.cause?.message,
                    getString(R.string.workflow_config_check_source)
                )
                ConfigProblem(R.string.save_fail, detail.joinToString("\n"), requiresReload = true)
            }
        } catch (_: InitConfigBusyException) {
            ConfigProblem(R.string.save_fail, getString(R.string.config_save_busy))
        } catch (error: Exception) {
            ConfigProblem(R.string.save_fail, error.message ?: error.toString())
        }
        render()
        if (session.problem != null) binding.contentScroll.smoothScrollTo(0, 0)
        return session.problem == null
    }

    private fun openBuildOptions() {
        val editor = session.editor ?: return
        if (editor.isDirty && !saveConfig(editor)) return
        val latest = reloadConfig()
        if (latest == null || latest.validationErrors().isNotEmpty()) {
            binding.contentScroll.smoothScrollTo(0, 0)
            return
        }
        val config = latest.draft
        activity<MainActivity> {
            setFragment(AppProcessFragment.newInstance(project, config.appName, packageVersion(config), config.minSDK, config.targetSDK))
        }
    }

    private fun confirmDiscard(@StringRes action: Int, @StringRes message: Int, onDiscard: () -> Unit) {
        if (notice?.isShowing == true) return
        notice = requireContext().alertDialog(getString(R.string.config_not_save), getString(message)) {
            setNegativeButton(R.string.config_keep_editing, null)
            setPositiveButton(action) { _, _ -> onDiscard() }
        }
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

internal data class ConfigProblem(
    @StringRes val title: Int,
    val detail: String?,
    val requiresReload: Boolean = false
)

internal class ProjectConfigSession : ViewModel() {
    var editor: InitConfigFile? = null
    var openForm: ConfigDialog.Form? = null
    var problem: ConfigProblem? = null
}
