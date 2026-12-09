package com.nekolaska.fragments

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.R as AppCompatR
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import androidx.core.view.isVisible
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import coil3.load
import com.f3401pal.FileNode
import com.f3401pal.TreeNode
import com.f3401pal.TreeNodeFactory
import com.google.android.material.R as MaterialR
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.nekolaska.Builder.R
import com.nekolaska.Builder.databinding.FragmentBuildExecutingBinding
import com.nekolaska.MainActivity
import com.nekolaska.apk.ApkHandoffTarget
import com.nekolaska.apk.ApkIdentity
import com.nekolaska.apk.BuildPreflight
import com.nekolaska.apk.BuildStage
import com.nekolaska.apk.BuildWorkspace
import com.nekolaska.apk.ExportedApk
import com.nekolaska.apk.InvalidSigningKeyException
import com.nekolaska.apk.MissingSigningKeyException
import com.nekolaska.apk.PreparedBaseChangedException
import com.nekolaska.apk.SigningIdentityChangedException
import com.nekolaska.apk.buildConfirmedApk
import com.nekolaska.apk.prepareBuild
import com.nekolaska.base.ProviderFragment
import com.nekolaska.data.BuildOptions
import com.nekolaska.data.InitConfigException
import com.nekolaska.data.ProjectItem
import com.nekolaska.dialog.SelectDialog
import com.nekolaska.ktx.io.LuaConfigParseException
import com.nekolaska.ktx.view.applyFixedFooterInsets
import com.nekolaska.ktx.view.finishPanelMotion
import com.nekolaska.ktx.view.revealLoadedPanel
import com.nekolaska.utils.ApkHandoff
import com.nekolaska.utils.Toaster
import com.nekolaska.utils.copyBuildValue
import com.nekolaska.utils.groupDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.luaj.LuaError
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class BuildExecutingFragment : ProviderFragment() {
    companion object {
        private const val ARG_PROJECT = "arg_project"
        private const val ARG_OPTIONS = "arg_options"
        private const val ARG_BASE_PACKAGE = "arg_base_package"
        private const val ARG_TITLE = "arg_title"
        private const val STATE_LOG_EXPANDED = "build_log_expanded"
        private const val STATE_CERTIFICATE_EXPANDED = "build_certificate_expanded"
        private const val STATE_REVIEW_DETAILS_EXPANDED = "build_review_details_expanded"

        fun newInstance(project: ProjectItem, options: BuildOptions, basePackage: String, title: String) =
            BuildExecutingFragment().apply {
                arguments = Bundle().apply {
                    putParcelable(ARG_PROJECT, project)
                    putParcelable(ARG_OPTIONS, options)
                    putString(ARG_BASE_PACKAGE, basePackage)
                    putString(ARG_TITLE, title)
                }
            }
    }

    private val project: ProjectItem by lazy {
        @Suppress("DEPRECATION")
        requireArguments().getParcelable(ARG_PROJECT)!!
    }
    private val options: BuildOptions by lazy {
        @Suppress("DEPRECATION")
        requireArguments().getParcelable(ARG_OPTIONS)!!
    }

    private var _binding: FragmentBuildExecutingBinding? = null
    private val session by lazy { ViewModelProvider(this)[BuildSession::class.java] }
    private val apkHandoff = ApkHandoff(this, { _binding?.bottomActions }, ::updateHandoffActions)
    private var classDialog: SelectDialog? = null
    private var displayedPhase: BuildPhase? = null
    private var logExpanded = false
    private var certificateExpanded = false
    private var reviewDetailsExpanded = false
    private var leaving = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        apkHandoff.restore(savedInstanceState)
        logExpanded = savedInstanceState?.getBoolean(STATE_LOG_EXPANDED) == true
        certificateExpanded = savedInstanceState?.getBoolean(STATE_CERTIFICATE_EXPANDED) == true
        reviewDetailsExpanded = savedInstanceState?.getBoolean(STATE_REVIEW_DETAILS_EXPANDED) == true
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        apkHandoff.save(outState)
        outState.putBoolean(STATE_LOG_EXPANDED, logExpanded)
        outState.putBoolean(STATE_CERTIFICATE_EXPANDED, certificateExpanded)
        outState.putBoolean(STATE_REVIEW_DETAILS_EXPANDED, reviewDetailsExpanded)
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        FragmentBuildExecutingBinding.inflate(inflater, container, false).also { _binding = it }.root

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val views = checkNotNull(_binding)
        leaving = false
        view.applyFixedFooterInsets(views.buildScroll, views.bottomActions)
        project.iconPath?.let { views.projectIcon.load(it) }

        requireActivity().onBackPressedDispatcher.addCallback(
            viewLifecycleOwner,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    when {
                        session.phase.canCancel -> session.cancel(requireContext())
                        session.phase != BuildPhase.CANCELLING -> returnToOptions()
                    }
                }
            }
        )

        views.toggleLog.setOnClickListener {
            views.buildSections.beginBuildDisclosure(views.logContainer, views.copyLog)
            logExpanded = !logExpanded
            renderLogDisclosure(views)
            renderLogText(views)
        }
        views.copyLog.setOnClickListener {
            views.root.copyBuildValue(R.string.build_copy_log, session.logText(), R.string.build_log_copied)
        }
        views.toggleCertificate.setOnClickListener {
            certificateExpanded = !certificateExpanded
            renderCertificate(views, animate = true)
        }
        views.toggleReviewDetails.setOnClickListener {
            reviewDetailsExpanded = !reviewDetailsExpanded
            renderReviewDetails(views, animate = true)
        }
        views.copyCertificate.setOnClickListener {
            session.preflight?.let { prepared ->
                views.root.copyBuildValue(R.string.build_copy_certificate, prepared.certificateSha256, R.string.build_certificate_copied)
            }
        }
        views.btnHistory.setOnClickListener {
            if (leaving || parentFragmentManager.isStateSaved) return@setOnClickListener
            leaving = true
            activity<MainActivity> { setFragment(BuildHistoryFragment.newInstance(project)) }
        }

        session.listener = ::render
        if (!session.hasAttempt) {
            val initialBase = requireArguments().getString(ARG_BASE_PACKAGE)
            if (savedInstanceState != null || initialBase == null) session.showInterrupted()
            else startBuild(initialBase)
        }
        render()
    }

    override fun onResume() {
        super.onResume()
        activity?.setTitle(R.string.title_build)
        render()
        apkHandoff.onResume()
    }

    private fun render() {
        val views = _binding ?: return
        val phase = session.phase
        if (phase != BuildPhase.CLASS_SELECTION) closeClassPicker()
        if (phase == BuildPhase.CANCELLED && isResumed) returnToOptions()
        if (phase != displayedPhase) {
            val hadPreviousPhase = displayedPhase != null
            if (hadPreviousPhase) {
                views.buildSections.finishBuildDisclosure()
                views.buildScroll.scrollTo(0, 0)
            }
            displayedPhase = phase
            renderPhase(views, phase)
            if (hadPreviousPhase && isResumed && views.stateCard.isLaidOut) {
                views.stateCard.revealLoadedPanel()
            } else {
                views.stateCard.finishPanelMotion()
            }
        }

        renderStatus(views, phase)
        renderLogText(views)
        if (phase == BuildPhase.CLASS_SELECTION) {
            views.primaryAction.isEnabled = session.classRequest?.tree != null
            showClassPickerIfNeeded(views)
        }
    }

    private fun renderStatus(views: FragmentBuildExecutingBinding, phase: BuildPhase) {
        val readingClasses = phase == BuildPhase.CLASS_SELECTION && session.classRequest?.tree == null
        val description = when (phase) {
            BuildPhase.BUILDING -> getString(session.stageTitle)
            BuildPhase.FAILED -> session.failure?.message?.let { getString(R.string.build_failed_at, getString(session.stageTitle)) }
            BuildPhase.CLASS_SELECTION -> getString(
                if (readingClasses) R.string.build_reading_classes else R.string.build_waiting_classes_hint
            )
            else -> phase.hint?.let(::getString)
        }
        if (description != null && views.stateDescription.text != description) views.stateDescription.text = description
        views.stateDescription.isVisible = description != null
        views.stepProgress.isVisible = readingClasses || when (phase) {
            BuildPhase.PREFLIGHT, BuildPhase.BUILDING, BuildPhase.CANCELLING -> true
            else -> false
        }
    }

    private fun renderPhase(views: FragmentBuildExecutingBinding, phase: BuildPhase) {
        val prepared = session.preflight
        views.projectName.text = prepared?.config?.appName ?: requireArguments().getString(ARG_TITLE) ?: project.file.name
        views.projectPackageVersion.isVisible = prepared != null && phase == BuildPhase.REVIEW
        if (prepared != null) views.projectPackageVersion.text = compactIdentity(prepared.appIdentity)

        views.stateTitle.setText(phase.title)
        renderStateTone(views, phase)
        views.review.isVisible = phase == BuildPhase.REVIEW
        views.buildReceipt.isVisible = phase == BuildPhase.SUCCEEDED
        views.failureMessage.isVisible = phase == BuildPhase.FAILED
        when (phase) {
            BuildPhase.REVIEW -> renderReview(views, checkNotNull(prepared))
            BuildPhase.SUCCEEDED -> renderReceipt(views, checkNotNull(prepared), checkNotNull(session.exportedApk))
            BuildPhase.FAILED -> {
                val failure = checkNotNull(session.failure)
                views.failureMessage.text = failure.message ?: getString(R.string.build_review_interrupted)
            }
            else -> Unit
        }
        renderActions(views, phase)
        renderLogDisclosure(views)
    }

    private fun renderStateTone(views: FragmentBuildExecutingBinding, phase: BuildPhase) {
        val failed = phase == BuildPhase.FAILED
        val containerColor = if (failed) MaterialR.attr.colorErrorContainer else MaterialR.attr.colorSurfaceContainerLow
        val titleColor = when (phase) {
            BuildPhase.FAILED -> MaterialR.attr.colorOnErrorContainer
            BuildPhase.SUCCEEDED -> AppCompatR.attr.colorPrimary
            else -> MaterialR.attr.colorOnSurface
        }
        val descriptionColor = if (failed) MaterialR.attr.colorOnErrorContainer else MaterialR.attr.colorOnSurfaceVariant
        views.stateCard.setCardBackgroundColor(MaterialColors.getColor(views.stateCard, containerColor))
        views.stateTitle.setTextColor(MaterialColors.getColor(views.stateTitle, titleColor))
        views.stateDescription.setTextColor(MaterialColors.getColor(views.stateDescription, descriptionColor))
    }

    private fun renderActions(views: FragmentBuildExecutingBinding, phase: BuildPhase) {
        val (primary, secondary) = when (phase) {
            BuildPhase.PREFLIGHT, BuildPhase.BUILDING -> null to BuildAction.CANCEL
            BuildPhase.REVIEW -> BuildAction.CONFIRM to BuildAction.EDIT_REVIEW
            BuildPhase.CLASS_SELECTION -> BuildAction.PICK_CLASSES to BuildAction.CANCEL
            BuildPhase.CANCELLING, BuildPhase.CANCELLED -> null to BuildAction.CANCEL
            BuildPhase.SUCCEEDED -> BuildAction.INSTALL to BuildAction.SHARE
            BuildPhase.FAILED -> checkNotNull(session.failure).recovery.actions
        }
        views.primaryAction.bindAction(primary)
        views.secondaryAction.bindAction(secondary)
        views.primaryAction.isEnabled = true
        views.secondaryAction.isEnabled = secondary != BuildAction.CANCEL || phase.canCancel
        updateHandoffActions()
    }

    private fun MaterialButton.bindAction(action: BuildAction?) {
        isVisible = action != null
        if (action != null) {
            setText(action.label)
            setOnClickListener { performAction(action) }
        } else {
            setOnClickListener(null)
        }
    }

    private fun performAction(action: BuildAction) {
        if (leaving || !isResumed || parentFragmentManager.isStateSaved) return
        when (action) {
            BuildAction.CONFIRM -> session.confirm(requireContext())
            BuildAction.PICK_CLASSES -> {
                session.classRequest?.showPicker = true
                render()
            }
            BuildAction.CANCEL, BuildAction.EDIT_REVIEW -> session.cancel(requireContext())
            BuildAction.INSTALL -> handoffExport(install = true)
            BuildAction.SHARE -> handoffExport(install = false)
            BuildAction.OPTIONS -> returnToOptions()
            BuildAction.PROJECT -> returnToOptions(projectSettings = true)
            BuildAction.BASE_SETTINGS -> activity<MainActivity> { openBaseSettings() }
            BuildAction.SIGNING_SETTINGS -> activity<MainActivity> { openSigningManager() }
            BuildAction.RECHECK_BASE -> startBuild(requireContext().selectedBasePackage())
            BuildAction.RETRY, BuildAction.RECHECK -> startBuild(
                session.basePackage ?: requireArguments().getString(ARG_BASE_PACKAGE) ?: requireContext().selectedBasePackage()
            )
        }
    }

    private fun compactIdentity(identity: ApkIdentity): String = getString(
        R.string.workflow_project_identity, identity.packageName,
        identity.versionName ?: getString(R.string.build_no_version_name), identity.versionCode
    )

    private fun renderReview(views: FragmentBuildExecutingBinding, prepared: BuildPreflight) {
        val luaMode = if (prepared.options.compileLua) R.string.build_lua_bytecode else R.string.build_lua_as_is
        val iconSource = if (prepared.project.icon != null) R.string.build_project_icon else R.string.build_base_icon
        val welcomeSource = if (prepared.project.welcome != null) R.string.build_project_welcome else R.string.build_base_welcome
        views.reviewOutput.text = "LuaJ/Builds/${prepared.apkName}"
        views.reviewAssets.text = listOf(luaMode, iconSource, welcomeSource).joinToString("\n") { getString(it) }
        views.reviewBase.text = compactIdentity(prepared.base.identity)
        val certificate = prepared.certificateSha256
        views.reviewSigning.text = getString(
            R.string.build_signing_summary, prepared.options.signingSchemes.joinToString(), certificate.take(8), certificate.takeLast(8)
        )
        views.reviewCertificate.text = getString(R.string.build_certificate_fingerprint, certificate.groupDigest())
        val deviations = prepared.options.nonDefaultLabels().map { getString(it) }
        views.reviewOptionsGroup.isVisible = deviations.isNotEmpty()
        views.reviewOptions.text = deviations.joinToString("\n")
        renderCertificate(views)
        renderReviewDetails(views)
    }

    private fun renderCertificate(views: FragmentBuildExecutingBinding, animate: Boolean = false) {
        views.buildSections.renderBuildDisclosure(
            views.toggleCertificate, views.certificateDetails, views.certificateArrow, certificateExpanded, animate
        )
        ViewCompat.replaceAccessibilityAction(
            views.toggleCertificate, AccessibilityActionCompat.ACTION_CLICK,
            getString(if (certificateExpanded) R.string.build_hide_certificate else R.string.build_show_certificate),
            null
        )
    }

    private fun renderReviewDetails(views: FragmentBuildExecutingBinding, animate: Boolean = false) {
        views.buildSections.renderBuildDisclosure(
            views.toggleReviewDetails, views.reviewDetails, views.reviewDetailsArrow, reviewDetailsExpanded, animate
        )
    }

    private fun renderReceipt(views: FragmentBuildExecutingBinding, prepared: BuildPreflight, apk: ExportedApk) {
        with(views.receipt) {
            bindReceipt(
                apk.handoffTarget(prepared), apk.file, prepared.base.identity, prepared.options.signingSchemes,
                animateVerification = true
            )
            shareApk.isVisible = false
            openFolder.isVisible = true
            openFolder.setOnClickListener { apk.file.parentFile?.let(::openOutputFolder) }
        }
    }

    private fun renderLogDisclosure(views: FragmentBuildExecutingBinding) {
        views.logContainer.isVisible = logExpanded
        views.copyLog.isVisible = logExpanded || session.phase == BuildPhase.FAILED
        views.toggleLog.setText(if (logExpanded) R.string.build_hide_log else R.string.build_show_log)
    }

    private fun renderLogText(views: FragmentBuildExecutingBinding) {
        val hasLog = session.hasLog()
        views.logGroup.isVisible = hasLog
        if (hasLog && logExpanded) {
            val log = session.logText()
            if (views.logText.text.toString() != log) views.logText.text = log
        }
    }

    private fun showClassPickerIfNeeded(views: FragmentBuildExecutingBinding) {
        val request = session.classRequest ?: return
        val tree = request.tree ?: return
        if (!request.showPicker || !isResumed || parentFragmentManager.isStateSaved || classDialog != null) return
        lateinit var picker: SelectDialog
        picker = SelectDialog(requireContext(), tree) { decision ->
            if (classDialog !== picker) return@SelectDialog
            classDialog = null
            if (_binding !== views || !isResumed || parentFragmentManager.isStateSaved) return@SelectDialog
            session.decideClasses(requireContext(), request, decision)
            render()
        }
        classDialog = picker
        picker.show()
    }

    private fun closeClassPicker() {
        val picker = classDialog
        classDialog = null
        picker?.dismiss()
    }

    private fun startBuild(basePackage: String) {
        logExpanded = false
        certificateExpanded = false
        reviewDetailsExpanded = false
        session.start(requireContext().applicationContext, project.file, basePackage, options)
        render()
    }

    private fun handoffExport(install: Boolean) {
        if (leaving || !isResumed || parentFragmentManager.isStateSaved) return
        val apk = session.exportedApk ?: return
        val prepared = session.preflight ?: return
        apkHandoff.start(apk.handoffTarget(prepared), install)
    }

    private fun openOutputFolder(folder: File) {
        runCatching {
            val relative = folder.relativeTo(Environment.getExternalStorageDirectory()).invariantSeparatorsPath
            val uri = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:$relative")
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, DocumentsContract.Document.MIME_TYPE_DIR))
        }.onFailure { Toaster.instance.show(folder.absolutePath) }
    }

    private fun updateHandoffActions() {
        val views = _binding ?: return
        if (session.phase == BuildPhase.SUCCEEDED) {
            views.primaryAction.isEnabled = !apkHandoff.busy
            views.secondaryAction.isEnabled = !apkHandoff.busy
            views.btnHistory.isEnabled = !apkHandoff.busy
        }
    }

    private fun returnToOptions(projectSettings: Boolean = false) {
        val manager = parentFragmentManager
        if (leaving || manager.isStateSaved || manager.backStackEntryCount == 0) return
        leaving = true
        apkHandoff.cancelVerification()
        if (projectSettings && manager.backStackEntryCount >= 2) {
            // The build is reached from Project settings → Build options → this attempt.
            val optionsEntry = manager.getBackStackEntryAt(manager.backStackEntryCount - 2)
            manager.popBackStack(optionsEntry.id, FragmentManager.POP_BACK_STACK_INCLUSIVE)
        } else {
            manager.popBackStack()
        }
    }

    override fun onDestroyView() {
        _binding?.let { views ->
            views.buildSections.finishBuildDisclosure()
            views.receipt.root.finishBuildDisclosure()
            views.stateCard.finishPanelMotion()
            views.certificateArrow.animate().cancel()
            views.reviewDetailsArrow.animate().cancel()
        }
        _binding = null
        displayedPhase = null
        session.listener = null
        closeClassPicker()
        super.onDestroyView()
    }
}

private fun ExportedApk.handoffTarget(prepared: BuildPreflight) = ApkHandoffTarget(
    file.name, bytes, prepared.appIdentity, prepared.certificateSha256, sha256
)

// Defaults match the options shown by fragment_process.xml. Hidden DEX controls have no effect.
private fun BuildOptions.nonDefaultLabels() = listOfNotNull(
    R.string.build_select_classes_later.takeIf { deDex },
    R.string.build_keep_smali_comments.takeIf { deDex && !skipSmaliComment },
    R.string.build_keep_dex_debug.takeIf { deDex && !skipDexDebug },
    R.string.build_omit_icon.takeUnless { keepIcon },
    R.string.build_omit_dex_cache.takeUnless { keepOpt },
    R.string.build_omit_lua_service.takeUnless { keepLuaService },
    R.string.build_keep_accessibility.takeIf { keepAService },
    R.string.build_keep_wallpaper.takeIf { keepWService },
    R.string.build_keep_notifications.takeIf { keepNotificationService }
)

internal enum class BuildPhase(val title: Int, val hint: Int? = null, val canCancel: Boolean = false) {
    PREFLIGHT(R.string.build_check_inputs, R.string.build_preflight_hint, true),
    REVIEW(R.string.build_review_title, R.string.build_frozen_inputs_hint, true),
    BUILDING(R.string.build_in_progress, canCancel = true),
    CLASS_SELECTION(R.string.build_waiting_classes, canCancel = true),
    CANCELLING(R.string.build_cancelling, R.string.build_cancel_cleanup_hint),
    CANCELLED(R.string.build_cancelled),
    SUCCEEDED(R.string.build_apk_exported, R.string.build_export_verified),
    FAILED(R.string.build_failed)
}

internal enum class BuildAction(val label: Int) {
    CONFIRM(R.string.build_confirm_action),
    EDIT_REVIEW(R.string.build_edit_options),
    PICK_CLASSES(R.string.build_open_class_picker),
    CANCEL(R.string.build_cancel_attempt),
    INSTALL(R.string.install),
    SHARE(R.string.build_share),
    OPTIONS(R.string.build_edit_options),
    PROJECT(R.string.build_back_to_project),
    BASE_SETTINGS(R.string.build_open_base_settings),
    SIGNING_SETTINGS(R.string.build_open_signing_settings),
    RECHECK_BASE(R.string.build_recheck_inputs),
    RECHECK(R.string.build_recheck_inputs),
    RETRY(R.string.build_retry_preflight)
}

internal enum class Recovery(primary: BuildAction, secondary: BuildAction? = null) {
    BASE(BuildAction.BASE_SETTINGS, BuildAction.RECHECK_BASE),
    SIGNING(BuildAction.SIGNING_SETTINGS, BuildAction.RECHECK),
    OPTIONS(BuildAction.OPTIONS),
    PROJECT(BuildAction.PROJECT, BuildAction.OPTIONS),
    RETRY(BuildAction.RETRY, BuildAction.OPTIONS);

    val actions = primary to secondary
}

internal data class BuildFailure(val message: String?, val recovery: Recovery)

internal class ClassSelectionRequest {
    val selection = CompletableDeferred<List<File>>()
    var tree: TreeNode<FileNode>? = null
    var showPicker = true
}

internal class BuildSession : ViewModel() {
    private val log = ArrayDeque<String>()
    private val logLock = Any()
    private val scopeJob = SupervisorJob()
    private val scope = CoroutineScope(scopeJob + Dispatchers.Main.immediate)
    private var job: Job? = null
    private var confirmation = CompletableDeferred<Unit>()
    private val renderScheduled = AtomicBoolean()
    private val renderRunnable = Runnable {
        renderScheduled.set(false)
        listener?.invoke()
    }

    val hasAttempt: Boolean get() = job != null || failure != null
    val stageTitle: Int get() = when (stage) {
        null -> R.string.build_check_inputs
        BuildStage.DECODE -> R.string.build_step_decode
        BuildStage.REBUILD -> R.string.build_step_compile
        BuildStage.SIGN_AND_VERIFY -> R.string.build_sign_and_verify
        BuildStage.EXPORT -> R.string.build_step_export
    }
    var phase = BuildPhase.PREFLIGHT
        private set
    private var stage: BuildStage? = null
    var basePackage: String? = null
        private set
    var preflight: BuildPreflight? = null
        private set
    var exportedApk: ExportedApk? = null
        private set
    var failure: BuildFailure? = null
        private set
    var classRequest: ClassSelectionRequest? = null
        private set
    var listener: (() -> Unit)? = null

    fun showInterrupted() {
        failure = BuildFailure(null, Recovery.RETRY)
        phase = BuildPhase.FAILED
    }

    fun start(context: Context, sourceProject: File, basePackage: String, options: BuildOptions) {
        if (job?.isActive == true) return
        this.basePackage = basePackage
        phase = BuildPhase.PREFLIGHT
        stage = null
        preflight = null
        exportedApk = null
        failure = null
        confirmation = CompletableDeferred()
        synchronized(logLock) { log.clear() }
        appendLog(context.getString(R.string.build_check_inputs))

        val buildsDir = Environment.getExternalStorageDirectory().resolve("LuaJ/Builds")
        job = scope.launch {
            var workspace: File? = null
            var failureCause: Exception? = null
            var cancellation: CancellationException? = null
            val committed = AtomicReference<ExportedApk>()
            try {
                val prepared = withContext(Dispatchers.IO) {
                    val directory = BuildWorkspace.create(context)
                    workspace = directory // Retain it even if cancellation discards the preflight result.
                    val worker = currentCoroutineContext()
                    prepareBuild(context, directory, sourceProject, basePackage, options, worker::ensureActive, ::appendLog)
                }
                preflight = prepared
                phase = BuildPhase.REVIEW
                appendLog(context.getString(R.string.build_review_title))
                requestRender(immediate = true)
                confirmation.await()
                currentCoroutineContext().ensureActive()

                buildConfirmedApk(
                    context, checkNotNull(workspace), buildsDir, prepared,
                    log = { if (isSignificantLog(it)) appendLog(it) },
                    onStage = {
                        stage = it
                        appendLog(context.getString(stageTitle))
                        requestRender(immediate = true)
                    },
                    selectSmali = { selectClasses(context, it) },
                    onExportCommitted = committed::set
                )
            } catch (error: CancellationException) {
                cancellation = error
                if (error.suppressed.isNotEmpty()) failureCause = error
            } catch (error: Exception) {
                failureCause = error
            } finally {
                classRequest = null
                val cleanupError = withContext(NonCancellable) {
                    withContext(Dispatchers.IO) {
                        try {
                            workspace?.let {
                                if (!BuildWorkspace.release(it)) throw IOException(context.getString(R.string.build_error_cleanup))
                            }
                            null
                        } catch (error: Exception) {
                            error
                        }
                    }
                }
                if (cleanupError != null) {
                    appendLog("[WARN] ${cleanupError.message}")
                    val original = failureCause ?: cancellation
                    if (original == null) failureCause = cleanupError
                    else {
                        original.addSuppressed(cleanupError)
                        failureCause = original
                    }
                }

                val result = committed.get()
                val error = failureCause
                phase = when {
                    result != null -> {
                        exportedApk = result
                        appendLog(context.getString(R.string.build_export_event, result.file.name))
                        BuildPhase.SUCCEEDED
                    }
                    error != null -> {
                        val message = error.friendlyMessage(context)
                        appendLog("[ERROR] [${context.getString(stageTitle)}] $message\n\n${error.stackTraceToString()}")
                        failure = BuildFailure(message, error.recovery(context, basePackage))
                        BuildPhase.FAILED
                    }
                    else -> BuildPhase.CANCELLED
                }
                requestRender(immediate = true)
            }
            cancellation?.let { throw it }
        }
    }

    fun confirm(context: Context) {
        if (phase != BuildPhase.REVIEW) return
        phase = BuildPhase.BUILDING
        appendLog(context.getString(R.string.build_confirmed_event))
        confirmation.complete(Unit)
        requestRender(immediate = true)
    }

    fun cancel(context: Context) {
        if (!phase.canCancel) return
        phase = BuildPhase.CANCELLING
        classRequest = null
        appendLog(context.getString(R.string.build_cancelling))
        job?.cancel()
        requestRender(immediate = true)
    }

    private suspend fun selectClasses(context: Context, dir: File): List<File> {
        val request = ClassSelectionRequest()
        classRequest = request
        phase = BuildPhase.CLASS_SELECTION
        appendLog(context.getString(R.string.build_waiting_classes))
        requestRender(immediate = true)
        request.tree = withContext(Dispatchers.IO) { TreeNodeFactory.buildFileTree(dir).apply { isExpanded = true } }
        requestRender(immediate = true)
        return request.selection.await()
    }

    fun decideClasses(context: Context, request: ClassSelectionRequest, decision: SelectDialog.Decision) {
        if (phase != BuildPhase.CLASS_SELECTION || classRequest !== request || request.tree == null) return
        when (decision) {
            SelectDialog.Decision.Back -> request.showPicker = false
            SelectDialog.Decision.CancelBuild -> cancel(context)
            SelectDialog.Decision.Keep -> continueBuild(context, request, emptyList())
            is SelectDialog.Decision.Remove -> continueBuild(context, request, decision.files)
        }
    }

    private fun continueBuild(context: Context, request: ClassSelectionRequest, selected: List<File>) {
        classRequest = null
        phase = BuildPhase.BUILDING
        appendLog(if (selected.isEmpty()) context.getString(R.string.build_keep_classes_continue) else {
            context.resources.getQuantityString(R.plurals.build_class_removal_event, selected.size, selected.size)
        })
        request.selection.complete(selected)
        requestRender(immediate = true)
    }

    private fun requestRender(immediate: Boolean) {
        if (immediate) {
            mainHandler.removeCallbacks(renderRunnable)
            renderScheduled.set(true)
            mainHandler.post(renderRunnable)
        } else if (renderScheduled.compareAndSet(false, true)) {
            mainHandler.postDelayed(renderRunnable, 200)
        }
    }

    private fun appendLog(text: String) {
        synchronized(logLock) {
            if (log.size == 300) log.removeFirst()
            log.addLast(text)
        }
        requestRender(immediate = false)
    }

    fun hasLog(): Boolean = synchronized(logLock) { log.isNotEmpty() }

    fun logText(): String = synchronized(logLock) { log.joinToString("\n") }

    override fun onCleared() {
        listener = null
        mainHandler.removeCallbacks(renderRunnable)
        scopeJob.cancel()
    }
}

private fun Exception.friendlyMessage(context: Context): String = when (this) {
    is PreparedBaseChangedException -> context.getString(R.string.build_error_snapshot_changed)
    is SigningIdentityChangedException -> context.getString(R.string.build_error_signer_changed)
    is InvalidSigningKeyException -> context.getString(R.string.sign_key_invalid)
    is CancellationException -> context.getString(R.string.build_error_cancel_cleanup)
    else -> message ?: toString()
}

private fun Exception.recovery(context: Context, basePackage: String): Recovery {
    val causes = generateSequence<Throwable>(this) { it.cause }.take(12).toList()
    val detail = message.orEmpty()
    // Older engine diagnostics are IOExceptions. Recognize their existing messages for UI routing only.
    return when {
        causes.any { it is PreparedBaseChangedException || it is PackageManager.NameNotFoundException } -> Recovery.BASE
        causes.any { it is SigningIdentityChangedException || it is MissingSigningKeyException || it is InvalidSigningKeyException } -> Recovery.SIGNING
        detail == "The current signing key is missing; import a backup or confirm a new key" ||
            detail.endsWith("signing certificate differs from the confirmed certificate") -> Recovery.SIGNING
        detail.startsWith(context.getString(R.string.build_error_init_return_table)) ||
            detail.contains("with try-loop transfer ABI") ||
            detail.startsWith("The base APK ", ignoreCase = true) ||
            listOf(R.string.build_error_base_split, R.string.build_error_base_source, R.string.build_error_base_changed)
                .any { detail == context.getString(it, basePackage) } -> Recovery.BASE
        detail.startsWith(context.getString(R.string.build_error_init_bom)) ||
            listOf(R.string.build_error_no_signature, R.string.build_error_v4_needs_apk_signature)
                .any { detail == context.getString(it) } ||
            listOf(R.string.build_error_signature_min_sdk, R.string.build_error_signature_target_sdk)
                .any { detail.startsWith(context.getString(it).substringBefore("%1\$d")) } -> Recovery.OPTIONS
        causes.any { it is LuaConfigParseException || it is InitConfigException || it is LuaError } ||
            detail == context.getString(R.string.build_error_main_lua_missing) ||
            detail.contains(context.getString(R.string.config_open_in_ide).substringBefore("%1\$s")) ||
            detail.startsWith("welcome.lua") || detail.startsWith("Project is outside LuaJ/Projects:") ||
            detail.startsWith("Project directory changed or is outside LuaJ/Projects:") -> Recovery.PROJECT
        else -> Recovery.RETRY
    }
}

private fun isSignificantLog(line: String): Boolean {
    val trimmed = line.trim()
    if (trimmed.isEmpty()) return false
    if (trimmed.contains("error", ignoreCase = true) || trimmed.contains("exception", ignoreCase = true) ||
        trimmed.contains("failed", ignoreCase = true) || trimmed.contains("warn", ignoreCase = true)
    ) return true

    // Keep stage messages and summaries, omitting noisy per-file progress under decoded resources.
    val fileProgress = trimmed.startsWith("Encoding:") || trimmed.startsWith("Decoding:") ||
        trimmed.startsWith("Adding:") || trimmed.startsWith("Writing:") || trimmed.startsWith("Reading:") ||
        trimmed.startsWith("Baksmali:") || trimmed.startsWith("Inflating:") || trimmed.startsWith("Extracting:") ||
        trimmed.startsWith("Scanning:") || trimmed.startsWith("Sanitizing:") || trimmed.startsWith("Compiling ")
    val barePath = trimmed.startsWith("res/") || trimmed.startsWith("smali") || trimmed.startsWith("assets/") ||
        trimmed.startsWith("root/") || trimmed.startsWith("package_1/")
    return (!fileProgress && !barePath) ||
        !(trimmed.contains("res/") || trimmed.contains("smali/") || trimmed.contains("package_1/"))
}

private val mainHandler = Handler(Looper.getMainLooper())

internal fun Context.selectedBasePackage(): String = getSharedPreferences("config", Context.MODE_PRIVATE)
    .getString("baseApkPackage", "github.znzsofficial.neluaj") ?: "github.znzsofficial.neluaj"
