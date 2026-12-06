package com.nekolaska.fragments

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.OnBackPressedCallback
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import coil3.load
import com.nekolaska.Builder.R
import com.nekolaska.Builder.databinding.FragmentBuildExecutingBinding
import com.nekolaska.apk.ApkIdentity
import com.nekolaska.apk.ApkHandoffTarget
import com.nekolaska.apk.BuildPreflight
import com.nekolaska.apk.BuildStage
import com.nekolaska.apk.BuildWorkspace
import com.nekolaska.apk.ExportedApk
import com.nekolaska.apk.PreparedBaseChangedException
import com.nekolaska.apk.SigningIdentityChangedException
import com.nekolaska.apk.buildConfirmedApk
import com.nekolaska.apk.prepareBuild
import com.nekolaska.base.ProviderFragment
import com.nekolaska.data.BuildOptions
import com.nekolaska.data.ProjectItem
import com.nekolaska.dialog.SelectDialog
import com.nekolaska.ktx.view.onClick
import com.nekolaska.utils.Toaster
import com.nekolaska.utils.ApkHandoff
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
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class BuildExecutingFragment : ProviderFragment() {
    companion object {
        private const val ARG_PROJECT = "arg_project"
        private const val ARG_OPTIONS = "arg_options"
        private const val ARG_BASE_PACKAGE = "arg_base_package"

        fun newInstance(
            project: ProjectItem,
            options: BuildOptions,
            basePackage: String
        ) = BuildExecutingFragment().apply {
            arguments = Bundle().apply {
                putParcelable(ARG_PROJECT, project)
                putParcelable(ARG_OPTIONS, options)
                putString(ARG_BASE_PACKAGE, basePackage)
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
    private val binding get() = _binding!!

    private val session by lazy { ViewModelProvider(this)[BuildSession::class.java] }
    private val apkHandoff = ApkHandoff(this)
    private var classDialog: SelectDialog? = null
    private var displayedIcon: File? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        apkHandoff.restore(savedInstanceState)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        apkHandoff.save(outState)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentBuildExecutingBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        activity?.setTitle(R.string.title_build)

        requireActivity().onBackPressedDispatcher.addCallback(
            viewLifecycleOwner,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (!session.running) {
                        isEnabled = false
                        requireActivity().onBackPressedDispatcher.onBackPressed()
                    } else {
                        cancelBuild()
                    }
                }
            }
        )

        // 折叠日志处理
        var logExpanded = false
        binding.logHeader.onClick {
            logExpanded = !logExpanded
            binding.logContainer.visibility = if (logExpanded) View.VISIBLE else View.GONE
            binding.logArrow.animate()
                .rotation(if (logExpanded) 90f else 0f)
                .setDuration(200)
                .start()
        }

        binding.confirmBuild.onClick {
            if (session.awaitingConfirmation) {
                session.awaitingConfirmation = false
                session.confirmation.complete(Unit)
                render()
            }
        }
        binding.cancelReview.onClick { cancelBuild() }
        binding.btnCancel.onClick { cancelBuild() }
        binding.btnInstall.onClick {
            handoffExport(install = true)
        }
        binding.btnShare.onClick {
            handoffExport(install = false)
        }
        binding.btnOpenFolder.onClick {
            session.exportedApk?.file?.parentFile?.let { openFolder(it) }
        }
        binding.btnDone.onClick {
            parentFragmentManager.popBackStack()
        }

        // 失败状态按钮
        binding.btnCopyError.onClick {
            val cm = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Build Error", session.failureDetail))
            Toaster.instance.show(getString(R.string.build_error_copied))
        }
        binding.btnRetry.onClick {
            if (!session.running) startBuild(requireContext().selectedBasePackage())
        }
        binding.btnEditOptions.onClick { parentFragmentManager.popBackStack() }

        session.listener = { render() }
        render()
        when {
            session.job != null -> Unit
            savedInstanceState != null -> showInterrupted()
            else -> requireArguments().getString(ARG_BASE_PACKAGE)?.let(::startBuild) ?: showInterrupted()
        }
    }

    override fun onResume() {
        super.onResume()
        render()
        apkHandoff.onResume()
    }

    private fun showInterrupted() {
        session.running = false
        session.failureStep = getString(R.string.build_check_inputs)
        session.failureMessage = getString(R.string.build_review_interrupted)
        session.failureDetail = session.failureMessage.orEmpty()
        render()
    }

    private fun cancelBuild() {
        if (!session.running || session.cancelRequested) return
        session.cancelRequested = true
        session.awaitingConfirmation = false
        classDialog?.dismiss()
        classDialog = null
        session.job?.cancel()
        render()
    }

    private fun render() {
        if (_binding == null) return
        if (session.cancelled && isResumed && !parentFragmentManager.isStateSaved) {
            session.cancelled = false
            parentFragmentManager.popBackStack()
            return
        }
        val preflight = session.preflight
        binding.projectName.text = preflight?.config?.appName ?: project.file.name
        binding.projectPackageVersion.text = preflight?.appIdentity?.displayString()
        binding.projectPackageVersion.visibility = if (preflight != null) View.VISIBLE else View.GONE
        val icon = preflight?.project?.icon?.takeIf { session.running || it == displayedIcon }
        binding.projectIcon.visibility = if (icon != null) View.VISIBLE else View.GONE
        if (icon != displayedIcon) {
            displayedIcon = icon
            binding.projectIcon.load(icon)
        }
        binding.logText.text = session.logText()
        binding.currentStepTitle.text = if (session.cancelRequested) getString(R.string.build_cancelling)
            else session.stepTitle.ifBlank { getString(R.string.build_check_inputs) }
        binding.stepProgress.setProgressCompat(session.stepIndex, true)
        binding.stepSummary.text = getString(R.string.build_progress_steps, session.stepIndex, binding.stepProgress.max)
        binding.btnCancel.isEnabled = !session.cancelRequested
        binding.cardBuilding.visibility = if (session.running && !session.awaitingConfirmation) View.VISIBLE else View.GONE
        binding.cardReview.visibility = if (session.awaitingConfirmation) View.VISIBLE else View.GONE
        binding.cardSuccess.visibility = if (session.exportedApk != null) View.VISIBLE else View.GONE
        binding.cardFailure.visibility = if (session.failureStep != null) View.VISIBLE else View.GONE
        if (session.awaitingConfirmation && preflight != null) {
            binding.reviewBase.text = preflight.base.identity.displayString()
            binding.reviewAssets.text = listOf(
                if (icon != null) R.string.build_project_icon else R.string.build_base_icon,
                if (preflight.project.welcome != null) R.string.build_project_welcome else R.string.build_base_welcome,
                if (preflight.options.compileLua) R.string.build_lua_bytecode else R.string.build_lua_as_is
            ).joinToString("\n") { getString(it) }
            binding.reviewSigningSchemes.text = preflight.options.signingSchemes.joinToString(", ")
            binding.reviewCertificate.text = getString(R.string.build_certificate_fingerprint, preflight.certificateSha256)
        }
        session.exportedApk?.let { apk ->
            binding.successApkName.text = apk.file.name
            val sizeMb = apk.bytes.toDouble() / (1024 * 1024)
            binding.successApkSize.text = getString(
                R.string.build_artifact_size,
                String.format(Locale.US, "%.2f MB", sizeMb)
            )
            binding.successApkPath.text = getString(R.string.build_artifact_path, apk.file.absolutePath)
        }
        session.failureStep?.let { binding.failureStep.text = getString(R.string.build_failed_at, it) }
        binding.failureMessage.text = session.failureMessage
        showClassPickerIfNeeded()
    }

    private fun ApkIdentity.displayString() = getString(
        R.string.build_package_version, packageName,
        versionName ?: getString(R.string.build_no_version_name), versionCode.toString()
    )

    private fun showClassPickerIfNeeded() {
        val dir = session.pendingSmaliDir ?: return
        if (!isResumed || session.cancelRequested || session.classSelection.isCompleted || classDialog != null) return
        var selectedClasses = emptyList<File>()
        classDialog = SelectDialog(requireContext(), dir, {
            classDialog = null
            session.finishClassSelection(selectedClasses)
        }) { node ->
            selectedClasses = node.getAllCheckedItems().map { it.file }
        }
    }

    private fun appendLog(text: String) {
        session.append(text)
        session.requestRender(immediate = false)
    }

    private fun updateStep(context: Context, stage: BuildStage) {
        val (index, title) = when (stage) {
            BuildStage.DECODE -> 2 to R.string.build_step_decode
            BuildStage.REBUILD -> 3 to R.string.build_step_compile
            BuildStage.SIGN_AND_VERIFY -> 4 to R.string.build_sign_and_verify
            BuildStage.EXPORT -> 5 to R.string.build_step_export
        }
        session.stepIndex = index
        session.stepTitle = context.getString(title)
        session.requestRender(immediate = true)
    }

    private fun startBuild(basePackage: String) {
        val appContext = requireContext().applicationContext
        val sourceProject = project.file
        val attemptOptions = options
        val buildsDir = Environment.getExternalStorageDirectory().resolve("LuaJ").resolve("Builds")
        session.resetAttempt(appContext.getString(R.string.build_check_inputs))
        binding.buildScroll.scrollTo(0, 0)
        render()

        session.job = session.scope.launch {
            var workspace: File? = null
            var failure: Throwable? = null
            var cancellation: CancellationException? = null
            val committed = AtomicReference<ExportedApk>()
            try {
                val preflight = withContext(Dispatchers.IO) {
                    val directory = BuildWorkspace.create(appContext)
                    workspace = directory // Remember it even if cancellation discards the preflight result.
                    val job = currentCoroutineContext()
                    prepareBuild(appContext, directory, sourceProject, basePackage, attemptOptions,
                        { job.ensureActive() }, ::appendLog)
                }
                val buildWorkspace = checkNotNull(workspace)
                session.preflight = preflight
                session.awaitingConfirmation = true
                session.requestRender(immediate = true)
                session.confirmation.await()
                currentCoroutineContext().ensureActive()

                buildConfirmedApk(
                    appContext, buildWorkspace, buildsDir, preflight,
                    log = { if (isSignificantLog(it)) appendLog(it) },
                    onStage = { updateStep(appContext, it) },
                    selectSmali = { smaliDir ->
                        session.beginClassSelection(smaliDir)
                        session.classSelection.await()
                    },
                    onExportCommitted = committed::set
                )
            } catch (error: CancellationException) {
                cancellation = error
                if (error.suppressed.isNotEmpty()) failure = error
            } catch (error: Exception) {
                failure = error
            } finally {
                session.finishClassSelection()
                session.awaitingConfirmation = false
                val cleanupError = withContext(NonCancellable) {
                    withContext(Dispatchers.IO) {
                        runCatching {
                            workspace?.let {
                                if (!BuildWorkspace.release(it)) {
                                    throw IOException(appContext.getString(R.string.build_error_cleanup))
                                }
                            }
                        }.exceptionOrNull()
                    }
                }
                if (cleanupError != null) {
                    appendLog("[WARN] ${cleanupError.message}")
                    val previousFailure = failure
                    if (previousFailure == null) failure = cleanupError else previousFailure.addSuppressed(cleanupError)
                }

                session.running = false
                val result = committed.get()
                val error = failure
                when {
                    result != null -> {
                        session.exportedApk = result
                        appendLog("Exported ${result.file.name}")
                        if (isResumed) Toaster.instance.show(appContext.getString(R.string.build_success))
                    }
                    error != null -> {
                        val message = when (error) {
                            is PreparedBaseChangedException -> appContext.getString(R.string.build_error_snapshot_changed)
                            is SigningIdentityChangedException -> appContext.getString(R.string.build_error_signer_changed)
                            is CancellationException -> appContext.getString(R.string.build_error_cancel_cleanup)
                            else -> error.message ?: error.toString()
                        }
                        onBuildFailure(session.stepTitle, error, message)
                    }
                    cancellation != null -> session.cancelled = true
                }
                session.cancelRequested = false
                session.requestRender(immediate = true)
            }
            cancellation?.let { throw it }
        }
    }

    private fun isSignificantLog(line: String): Boolean {
        val trimmed = line.trim()
        if (trimmed.isEmpty()) return false
        if (trimmed.contains("error", ignoreCase = true) ||
            trimmed.contains("exception", ignoreCase = true) ||
            trimmed.contains("failed", ignoreCase = true) ||
            trimmed.contains("warn", ignoreCase = true)
        ) return true

        // 只屏蔽具体文件路径（res/、smali/、package_1/）的细碎进度日志，保留阶段提示
        val fileProgress = trimmed.startsWith("Encoding:") ||
            trimmed.startsWith("Decoding:") ||
            trimmed.startsWith("Adding:") ||
            trimmed.startsWith("Writing:") ||
            trimmed.startsWith("Reading:") ||
            trimmed.startsWith("Baksmali:") ||
            trimmed.startsWith("Inflating:") ||
            trimmed.startsWith("Extracting:") ||
            trimmed.startsWith("Scanning:") ||
            trimmed.startsWith("Sanitizing:") ||
            trimmed.startsWith("Compiling ")
        // XmlCoder 会打出不带前缀的裸资源路径行，一并视为噪声
        val barePath = trimmed.startsWith("res/") ||
            trimmed.startsWith("smali") ||
            trimmed.startsWith("assets/") ||
            trimmed.startsWith("root/") ||
            trimmed.startsWith("package_1/")
        if (!fileProgress && !barePath) return true
        return !(trimmed.contains("res/") ||
            trimmed.contains("smali/") ||
            trimmed.contains("package_1/"))
    }

    private fun onBuildFailure(step: String, error: Throwable, message: String) {
        session.running = false
        session.failureStep = step
        session.failureMessage = message
        session.failureDetail = "[$step] $message\n\n${error.stackTraceToString()}"
        appendLog("[ERROR] ${session.failureDetail}")
        session.requestRender(immediate = true)
        if (isResumed) Toaster.instance.show(getString(R.string.build_failed))
    }

    private fun handoffExport(install: Boolean) {
        val exported = session.exportedApk ?: return
        val preflight = session.preflight ?: return
        val target = ApkHandoffTarget(
            exported.file.name, exported.bytes, preflight.appIdentity, preflight.certificateSha256, exported.sha256
        )
        apkHandoff.start(target, install)
    }

    private fun openFolder(folder: File) {
        val relative = folder.absolutePath
            .removePrefix(Environment.getExternalStorageDirectory().absolutePath)
            .trimStart('/', '\\')
            .replace('\\', '/')
        val documentId = "primary:$relative"
        val uri = DocumentsContract.buildDocumentUri(
            "com.android.externalstorage.documents",
            documentId
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, DocumentsContract.Document.MIME_TYPE_DIR)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching {
            startActivity(intent)
        }.onFailure {
            Toaster.instance.show(folder.absolutePath)
        }
    }

    override fun onDestroyView() {
        classDialog?.dismiss()
        classDialog = null
        displayedIcon = null
        session.listener = null
        super.onDestroyView()
        _binding = null
    }
}

internal class BuildSession : ViewModel() {
    private val log = StringBuilder()
    private val logLock = Any()
    private var lineCount = 0
    private val maxLines = 300
    private val scopeJob = SupervisorJob()
    val scope = CoroutineScope(scopeJob + Dispatchers.Main.immediate)
    var stepIndex = 1
    var stepTitle = ""
    var running = true
    var cancelRequested = false
    var cancelled = false
    var preflight: BuildPreflight? = null
    var awaitingConfirmation = false
    var confirmation = CompletableDeferred<Unit>()
    var exportedApk: ExportedApk? = null
    var failureStep: String? = null
    var failureMessage: String? = null
    var failureDetail = ""
    var job: Job? = null
    var listener: (() -> Unit)? = null
    var pendingSmaliDir: File? = null
    var classSelection = CompletableDeferred<List<File>>()
    private val renderScheduled = AtomicBoolean()
    private val renderRunnable = Runnable {
        renderScheduled.set(false)
        listener?.invoke()
    }

    fun resetAttempt(firstStep: String) {
        synchronized(logLock) {
            log.clear()
            lineCount = 0
        }
        running = true
        cancelled = false
        cancelRequested = false
        preflight = null
        awaitingConfirmation = false
        confirmation = CompletableDeferred()
        stepIndex = 1
        stepTitle = firstStep
        exportedApk = null
        failureStep = null
        failureMessage = null
        failureDetail = ""
    }

    fun beginClassSelection(dir: File) {
        pendingSmaliDir = dir
        if (classSelection.isCompleted) classSelection = CompletableDeferred()
        requestRender(immediate = true)
    }

    fun finishClassSelection(selectedClasses: List<File> = emptyList()) {
        pendingSmaliDir = null
        if (!classSelection.isCompleted) classSelection.complete(selectedClasses)
    }

    fun requestRender(immediate: Boolean) {
        if (immediate) {
            mainHandler.removeCallbacks(renderRunnable)
            renderScheduled.set(true)
            mainHandler.post(renderRunnable)
            return
        }
        if (renderScheduled.compareAndSet(false, true)) mainHandler.postDelayed(renderRunnable, 200)
    }

    fun append(text: String) {
        synchronized(logLock) {
            if (lineCount >= maxLines) {
                // 滑动窗口清理旧日志，保留前 100 行空间
                val firstBreak = log.indexOf('\n', log.length / 3)
                if (firstBreak != -1) {
                    log.delete(0, firstBreak + 1)
                    lineCount = log.count { it == '\n' }
                }
            }
            if (log.isNotEmpty()) log.append('\n')
            log.append(text)
            lineCount++
        }
    }

    fun logText(): String = synchronized(logLock) { log.toString() }

    override fun onCleared() {
        listener = null
        mainHandler.removeCallbacks(renderRunnable)
        scopeJob.cancel()
    }
}

private val mainHandler = Handler(Looper.getMainLooper())

internal fun Context.selectedBasePackage(): String = getSharedPreferences("config", Context.MODE_PRIVATE)
    .getString("baseApkPackage", "github.znzsofficial.neluaj") ?: "github.znzsofficial.neluaj"
