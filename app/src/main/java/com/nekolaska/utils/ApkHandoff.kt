package com.nekolaska.utils

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.snackbar.Snackbar
import com.nekolaska.Builder.R
import com.nekolaska.apk.ApkHandoffCacheFull
import com.nekolaska.apk.ApkHandoffTarget
import com.nekolaska.apk.stageVerifiedApk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import androidx.core.net.toUri

private const val APK_MIME_TYPE = "application/vnd.android.package-archive"

/** Install and share always use the verified private copy, including after unknown-sources settings. */
internal class ApkHandoff(private val fragment: Fragment) {
    private data class Ready(val file: File, val install: Boolean)

    private var job: Job? = null
    private var ready: Ready? = null
    private var waitingForPermission: File? = null
    private var interrupted = false
    private var pendingMessage: Int? = null

    val busy: Boolean get() = job?.isActive == true || ready != null || waitingForPermission != null

    private val installPermission = fragment.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val file = waitingForPermission ?: return@registerForActivityResult
        waitingForPermission = null
        if (fragment.requireContext().packageManager.canRequestPackageInstalls()) {
            ready = Ready(file, install = true)
            onResume()
        } else {
            file.parentFile?.deleteRecursively()
            showMessage(R.string.install_permission_required)
        }
    }

    fun restore(state: Bundle?) {
        if (state == null) return
        waitingForPermission = state.getString("apk_waiting_permission")?.let(::File)
        ready = state.getString("apk_handoff_ready")?.let { Ready(File(it), state.getBoolean("apk_handoff_install")) }
        interrupted = state.getBoolean("apk_handoff_interrupted")
    }

    fun save(state: Bundle) {
        waitingForPermission?.let { state.putString("apk_waiting_permission", it.absolutePath) }
        ready?.let {
            state.putString("apk_handoff_ready", it.file.absolutePath)
            state.putBoolean("apk_handoff_install", it.install)
        }
        state.putBoolean("apk_handoff_interrupted", job?.isActive == true && ready == null && waitingForPermission == null)
    }

    fun start(target: ApkHandoffTarget, install: Boolean) {
        val view = fragment.view ?: return
        if (busy) return
        val cache = view.context.cacheDir
        val progress = Snackbar.make(view, R.string.history_verifying, Snackbar.LENGTH_INDEFINITE)
            .setAction(android.R.string.cancel) { job?.cancel() }
        progress.show()
        job = fragment.viewLifecycleOwner.lifecycleScope.launch {
            var staged: File? = null
            var retained = false
            try {
                val file = withContext(Dispatchers.IO) {
                    val worker = currentCoroutineContext()
                    stageVerifiedApk(Environment.getExternalStorageDirectory(), cache, target) { worker.ensureActive() }
                        .also { staged = it }
                }
                ready = Ready(file, install)
                retained = true
                progress.dismiss()
                onResume()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: ApkHandoffCacheFull) {
                progress.dismiss()
                showMessage(R.string.history_cache_full)
            } catch (_: Exception) {
                progress.dismiss()
                showMessage(R.string.history_verify_failed)
            } finally {
                progress.dismiss()
                if (!retained && staged != null) withContext(NonCancellable + Dispatchers.IO) {
                    staged.parentFile?.deleteRecursively()
                }
            }
        }
    }

    fun onResume() {
        if (!fragment.isResumed || fragment.view == null) return
        pendingMessage?.let(::showMessage)
        pendingMessage = null
        if (interrupted) {
            interrupted = false
            showMessage(R.string.history_verify_interrupted)
        }
        val action = ready ?: return
        ready = null
        val context = fragment.requireContext()
        if (!action.install) {
            if (!context.shareBuiltApk(action.file)) action.file.parentFile?.deleteRecursively()
        } else if (context.packageManager.canRequestPackageInstalls()) {
            if (!context.openApkInstaller(action.file)) action.file.parentFile?.deleteRecursively()
        } else {
            waitingForPermission = action.file
            val request = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                "package:${context.packageName}".toUri())
            runCatching { installPermission.launch(request) }.onFailure {
                waitingForPermission = null
                action.file.parentFile?.deleteRecursively()
                showMessage(R.string.install_failed)
            }
        }
    }

    private fun showMessage(resource: Int) {
        val view = fragment.view
        if (fragment.isResumed && view != null) Snackbar.make(view, resource, Snackbar.LENGTH_LONG).show()
        else pendingMessage = resource
    }
}

private fun Context.openApkInstaller(file: File): Boolean =
    runCatching {
        require(file.isFile)
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        startActivity(Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, APK_MIME_TYPE)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        })
    }.onFailure { Toaster.instance.show(getString(R.string.install_failed)) }.isSuccess

private fun Context.shareBuiltApk(file: File): Boolean =
    runCatching {
        require(file.isFile)
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        val share = Intent(Intent.ACTION_SEND).apply {
            type = APK_MIME_TYPE
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(share, getString(R.string.build_share)))
    }.onFailure { Toaster.instance.show(getString(R.string.history_share_failed)) }.isSuccess
