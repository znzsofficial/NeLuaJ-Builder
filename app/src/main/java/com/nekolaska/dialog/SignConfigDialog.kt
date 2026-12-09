package com.nekolaska.dialog

import android.content.DialogInterface.BUTTON_NEGATIVE
import android.content.DialogInterface.BUTTON_NEUTRAL
import android.content.DialogInterface.BUTTON_POSITIVE
import android.graphics.Rect
import android.net.Uri
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.nekolaska.Builder.R
import com.nekolaska.Builder.databinding.DialogSignConfigBinding
import com.nekolaska.Builder.databinding.DialogSignGenerateBinding
import com.nekolaska.Builder.databinding.DialogSignImportBinding
import com.nekolaska.Builder.databinding.DialogSignReplacementBinding
import com.nekolaska.Builder.databinding.SignCredentialsFieldsBinding
import com.nekolaska.apk.DifferentSigningAliasException
import com.nekolaska.apk.InvalidSigningKeyException
import com.nekolaska.apk.MissingSigningKeyException
import com.nekolaska.apk.MySigner
import com.nekolaska.apk.SigningConfig
import com.nekolaska.apk.SigningCredentials
import com.nekolaska.apk.SigningIdentityChangedException
import com.nekolaska.apk.SigningSettings
import com.nekolaska.apk.StagedSigningKey
import com.nekolaska.ktx.view.finishPanelMotion
import com.nekolaska.ktx.view.revealLoadedPanel
import com.nekolaska.utils.Toaster
import com.nekolaska.utils.copyBuildValue
import com.nekolaska.utils.groupDigest
import com.nekolaska.widget.SkeletonShape
import com.nekolaska.widget.configureSkeleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

internal class SignConfigDialog(
    private val activity: AppCompatActivity,
    private val exportCurrentKey: (SigningSettings) -> Unit,
    private val openImportPicker: (() -> Unit)? = null
) {
    private data class Identity(val settings: SigningSettings, val fingerprint: String?)

    private val signer = MySigner(activity.applicationContext)
    private val canShowDialog: Boolean get() = !activity.isFinishing && !activity.isDestroyed

    fun show() {
        if (!canShowDialog) return
        val binding = DialogSignConfigBinding.inflate(activity.layoutInflater)
        binding.identityLoading.configureSkeleton(SkeletonShape.IDENTITY, R.string.sign_loading_identity)
        val placeholder = binding.identityLoading.root
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.sign_manager_title)
            .setView(binding.root)
            .setNegativeButton(R.string.sign_close_manager, null)
            .show()
        val loading = activity.lifecycleScope.launch {
            val identity = readIdentity()
            if (!dialog.isShowing) return@launch
            val showedPlaceholder = placeholder.isVisible
            placeholder.clear()
            if (identity == null) {
                binding.identityStatus.setText(R.string.sign_settings_unavailable)
                binding.identityStatus.isVisible = true
                return@launch
            }
            val settings = identity.settings
            val fingerprint = identity.fingerprint
            binding.identityStatus.text = when {
                fingerprint != null -> activity.getString(R.string.sign_current_alias, settings.config.credentials.alias)
                settings.hasKey -> activity.getString(R.string.sign_current_unreadable, settings.config.credentials.alias)
                else -> activity.getString(R.string.sign_current_missing)
            }
            binding.identityStatus.isVisible = true
            binding.fingerprintDetails.isVisible = fingerprint != null
            if (fingerprint != null) {
                binding.currentFingerprint.text = fingerprint.groupDigest()
                binding.copyFingerprint.setOnClickListener {
                    binding.root.copyBuildValue(R.string.build_copy_certificate, fingerprint, R.string.build_certificate_copied)
                }
            }
            binding.editCredentials.isVisible = settings.hasKey
            binding.editCredentials.setOnClickListener {
                dialog.dismiss()
                showCredentials(identity)
            }
            binding.exportKey.isVisible = settings.hasKey
            binding.exportKey.setOnClickListener { exportCurrentKey(settings) }
            binding.replacementHeading.setText(
                if (settings.hasKey) R.string.sign_replace_key_section else R.string.sign_set_up_key_section
            )
            binding.generateKey.setOnClickListener {
                dialog.dismiss()
                showGenerate(identity)
            }
            binding.importKey.isVisible = openImportPicker != null
            binding.importKey.setOnClickListener {
                dialog.dismiss()
                openImportPicker?.invoke()
            }
            binding.identityActions.isVisible = true
            if (showedPlaceholder) binding.identityActions.revealLoadedPanel()
        }
        dialog.dismissOnDestroy(onEvent = { event ->
            if (event == Lifecycle.Event.ON_START && loading.isActive) placeholder.showIfSlow()
            if (event == Lifecycle.Event.ON_STOP) {
                placeholder.clear()
                binding.identityActions.finishPanelMotion()
            }
        }) {
            loading.cancel()
            placeholder.clear()
            binding.identityActions.finishPanelMotion()
        }
    }

    fun showImport(uri: Uri) = activity.lifecycleScope.launch {
        val identity = readIdentity()
        if (identity == null) notify(R.string.sign_settings_unavailable)
        else if (canShowDialog) showCredentials(identity, uri)
    }

    private fun showCredentials(identity: Identity, uri: Uri? = null) {
        if (!canShowDialog) return
        val settings = identity.settings
        val binding = DialogSignImportBinding.inflate(activity.layoutInflater)
        val importing = uri != null
        binding.credentialsHint.setText(if (importing) R.string.sign_import_explanation else R.string.sign_save_explanation)
        if (!importing) with(binding.credentials) {
            editAlias.setText(settings.config.credentials.alias)
            editKeyPass.setText(settings.config.credentials.keyPass)
            editStorePass.setText(settings.config.credentials.storePass)
        }
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(if (importing) R.string.sign_import_form_title else R.string.sign_edit_credentials)
            .setView(binding.root)
            .setPositiveButton(if (importing) R.string.sign_check_key else R.string.save, null)
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        val actions = DialogActions(dialog, binding.signStatus) { busy -> binding.credentials.setEditable(!busy) }
        dialog.getButton(BUTTON_POSITIVE).setOnClickListener {
            val credentials = readCredentials(binding.credentials) ?: return@setOnClickListener
            if (uri == null) {
                actions.saveSettings(settings, settings.config.copy(credentials = credentials))
            } else {
                actions.run(R.string.sign_validating, R.string.sign_import_read_failed) {
                    val staged = withContext(Dispatchers.IO) {
                        val worker = currentCoroutineContext()
                        activity.contentResolver.openInputStream(uri)?.use { signer.stageImport(it, credentials, worker::ensureActive) }
                            ?: throw IOException("No document stream")
                    }
                    previewReplacement(identity, staged, R.string.sign_confirm_import_title, R.string.sign_identity_imported)
                }
            }
        }
    }

    private fun showGenerate(identity: Identity) {
        if (!canShowDialog) return
        val binding = DialogSignGenerateBinding.inflate(activity.layoutInflater)
        val defaults = identity.settings.config
        binding.credentials.editAlias.setText(defaults.credentials.alias)
        binding.editCn.setText(defaults.commonName)
        binding.editOrg.setText(defaults.organization)
        binding.editCountry.setText(defaults.country)
        binding.editValidity.setText(defaults.validityYears.toString())
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.sign_generate_form_title)
            .setView(binding.root)
            .setPositiveButton(R.string.sign_create_identity, null)
            .setNegativeButton(android.R.string.cancel, null)
            .setNeutralButton(R.string.sign_save_generation_defaults, null)
            .show()
        val actions = DialogActions(dialog, binding.signStatus) { busy ->
            binding.credentials.setEditable(!busy)
            listOf(binding.editCn, binding.editOrg, binding.editCountry, binding.editValidity).forEach { it.isEnabled = !busy }
            dialog.getButton(BUTTON_NEUTRAL).isEnabled = !busy
        }
        dialog.getButton(BUTTON_NEUTRAL).setOnClickListener {
            val config = readGenerationForm(binding, defaults.credentials) ?: return@setOnClickListener
            actions.saveSettings(identity.settings, config)
        }
        dialog.getButton(BUTTON_POSITIVE).setOnClickListener {
            val credentials = readCredentials(binding.credentials) ?: return@setOnClickListener
            if (credentials.keyPass.isEmpty() || credentials.storePass.isEmpty()) {
                actions.showStatus(R.string.sign_new_credentials_required, error = true)
                return@setOnClickListener
            }
            val config = readGenerationForm(binding, credentials) ?: return@setOnClickListener
            actions.run(R.string.sign_generating, R.string.sign_generate_failed) {
                val staged = withContext(Dispatchers.IO) {
                    signer.stageNewIdentity(config, currentCoroutineContext()::ensureActive)
                }
                previewReplacement(identity, staged, R.string.sign_confirm_generated_title, R.string.sign_identity_created, config)
            }
        }
    }

    private suspend fun readIdentity(): Identity? = withContext(Dispatchers.IO) {
        try {
            val settings = signer.settings()
            val fingerprint = try {
                signer.currentCertificateSha256(settings)
            } catch (changed: SigningIdentityChangedException) {
                throw changed
            } catch (_: IOException) {
                // Bad credentials still need to be repairable, and the existing JKS can be backed up.
                null
            }
            Identity(settings, fingerprint)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    private fun readGenerationForm(binding: DialogSignGenerateBinding, credentials: SigningCredentials): SigningConfig? {
        val text = binding.editValidity.text.toString()
        val years = if (text.isBlank()) MySigner.DEFAULT_VALIDITY_YEARS else text.toIntOrNull()
        if (years == null || years !in 1..MySigner.MAX_VALIDITY_YEARS) {
            binding.layoutValidity.error = activity.getString(R.string.sign_validity_invalid, MySigner.MAX_VALIDITY_YEARS)
            binding.editValidity.requestFocus()
            return null
        }
        binding.layoutValidity.error = null
        return SigningConfig(
            credentials = credentials,
            commonName = binding.editCn.text.toString().ifBlank { MySigner.DEFAULT_CN },
            organization = binding.editOrg.text.toString().ifBlank { MySigner.DEFAULT_ORG },
            country = binding.editCountry.text.toString().ifBlank { MySigner.DEFAULT_COUNTRY },
            validityYears = years
        )
    }

    private fun readCredentials(binding: SignCredentialsFieldsBinding): SigningCredentials? {
        val alias = binding.editAlias.text.toString()
        if (alias.isBlank()) {
            binding.layoutAlias.error = activity.getString(R.string.sign_alias_required)
            binding.editAlias.requestFocus()
            return null
        }
        binding.layoutAlias.error = null
        return SigningCredentials(alias, binding.editKeyPass.text.toString(), binding.editStorePass.text.toString())
    }

    private fun SignCredentialsFieldsBinding.setEditable(editable: Boolean) {
        editAlias.isEnabled = editable
        editKeyPass.isEnabled = editable
        editStorePass.isEnabled = editable
    }

    private fun AlertDialog.dismissOnDestroy(
        onEvent: (Lifecycle.Event) -> Unit = {},
        onDismiss: () -> Unit = {}
    ) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_DESTROY) dismiss() else onEvent(event)
        }
        setOnDismissListener {
            activity.lifecycle.removeObserver(observer)
            onDismiss()
        }
        activity.lifecycle.addObserver(observer)
    }

    private fun notify(message: Int) = Toaster.instance.show(activity.getString(message))

    private inner class DialogActions(
        private val dialog: AlertDialog,
        private val status: TextView,
        private val onBusyChanged: (Boolean) -> Unit
    ) {
        private var job: Job? = null
        private var confirmation: AlertDialog? = null
        private var publishing = false
        private val statusColors = status.textColors

        init {
            dialog.dismissOnDestroy {
                confirmation?.dismiss()
                confirmation = null
                job?.cancel()
            }
        }

        fun showStatus(message: Int?, error: Boolean = false) {
            status.text = message?.let(activity::getString).orEmpty()
            status.isVisible = message != null
            if (error) status.setTextColor(MaterialColors.getColor(status, androidx.appcompat.R.attr.colorError))
            else status.setTextColor(statusColors)
            if (message != null) status.post {
                if (dialog.isShowing && status.isVisible) {
                    status.requestRectangleOnScreen(Rect(0, 0, status.width, status.height))
                }
            }
        }

        fun saveSettings(settings: SigningSettings, config: SigningConfig) = run(R.string.sign_saving, R.string.sign_save_failed) {
            withContext(Dispatchers.IO) {
                signer.saveSettings(settings, config, currentCoroutineContext()::ensureActive)
            }
            if (dialog.isShowing) {
                dialog.dismiss()
                notify(R.string.sign_saved)
            }
        }

        fun run(progress: Int, fallbackError: Int, block: suspend DialogActions.() -> Unit) {
            if (job?.isActive == true || !dialog.isShowing || !canShowDialog) return
            dialog.getButton(BUTTON_POSITIVE).isEnabled = false
            onBusyChanged(true)
            showStatus(progress)
            job = activity.lifecycleScope.launch {
                try {
                    block()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    val message = when (error) {
                        is SigningIdentityChangedException -> R.string.sign_settings_changed
                        is InvalidSigningKeyException -> if (fallbackError == R.string.sign_generate_failed) fallbackError else R.string.sign_key_invalid
                        is MissingSigningKeyException -> R.string.sign_no_key_save_credentials
                        is DifferentSigningAliasException -> R.string.sign_credentials_different_certificate
                        else -> fallbackError
                    }
                    if (dialog.isShowing && canShowDialog) showStatus(message, error = true)
                    else if (publishing) notify(message)
                } finally {
                    if (dialog.isShowing) {
                        if (publishing) setUserDismissible(true)
                        dialog.getButton(BUTTON_POSITIVE).isEnabled = true
                        onBusyChanged(false)
                    }
                    publishing = false
                }
            }
        }

        fun previewReplacement(identity: Identity, staged: StagedSigningKey, title: Int, success: Int, config: SigningConfig? = null) {
            if (!dialog.isShowing || !canShowDialog) return
            showStatus(null)
            val binding = DialogSignReplacementBinding.inflate(activity.layoutInflater)
            val settings = identity.settings
            val fingerprint = identity.fingerprint
            binding.identityComparison.setText(when {
                !settings.hasKey -> R.string.sign_no_current_comparison
                fingerprint == null -> R.string.sign_unknown_comparison
                fingerprint.equals(staged.certificateSha256, ignoreCase = true) -> R.string.sign_same_comparison
                else -> R.string.sign_different_comparison
            })
            binding.currentCertificate.isVisible = fingerprint != null
            if (fingerprint != null) binding.currentCertificate.text = activity.getString(R.string.sign_current_certificate, fingerprint.groupDigest())
            binding.candidateCertificate.text = activity.getString(R.string.sign_candidate_certificate, staged.certificateSha256.groupDigest())
            binding.backupHint.isVisible = settings.hasKey
            binding.backupKey.isVisible = settings.hasKey
            binding.backupKey.setOnClickListener { exportCurrentKey(settings) }

            val review = MaterialAlertDialogBuilder(activity)
                .setTitle(title)
                .setView(binding.root)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.sign_replace_key, null)
                .show()
            confirmation = review
            review.dismissOnDestroy { if (confirmation === review) confirmation = null }
            review.getButton(BUTTON_POSITIVE).setOnClickListener {
                if (confirmation !== review || !review.isShowing || !dialog.isShowing) return@setOnClickListener
                confirmation = null
                review.dismiss()
                run(R.string.sign_replacing, R.string.sign_replace_failed) {
                    publishReplacement(success) { checkActive ->
                        if (config == null) signer.replaceWithStagedKey(settings, staged, checkActive = checkActive)
                        else signer.replaceWithStagedKey(settings, staged, config, checkActive)
                    }
                }
            }
        }

        private suspend fun publishReplacement(success: Int, block: (() -> Unit) -> Unit) {
            if (!dialog.isShowing || !canShowDialog) return
            val worker = currentCoroutineContext()
            worker.ensureActive()
            publishing = true
            setUserDismissible(false)
            // Keep the commit result after destruction, but allow rollback using the original job.
            withContext(NonCancellable) {
                withContext(Dispatchers.IO) {
                    worker.ensureActive()
                    block(worker::ensureActive)
                }
                if (dialog.isShowing) dialog.dismiss()
                notify(success)
            }
        }

        private fun setUserDismissible(dismissible: Boolean) {
            dialog.getButton(BUTTON_NEGATIVE).isEnabled = dismissible
            dialog.setCancelable(dismissible)
            dialog.setCanceledOnTouchOutside(dismissible)
        }
    }
}
