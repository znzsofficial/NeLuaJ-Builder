package com.nekolaska.dialog

import android.content.DialogInterface.BUTTON_NEGATIVE
import android.content.DialogInterface.BUTTON_POSITIVE
import android.net.Uri
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.nekolaska.Builder.R
import com.nekolaska.Builder.databinding.DialogSignConfigBinding
import com.nekolaska.Builder.databinding.DialogSignImportBinding
import com.nekolaska.Builder.databinding.SignCredentialsFieldsBinding
import com.nekolaska.apk.DifferentSigningAliasException
import com.nekolaska.apk.InvalidSigningKeyException
import com.nekolaska.apk.MissingSigningKeyException
import com.nekolaska.apk.MySigner
import com.nekolaska.apk.SigningConfig
import com.nekolaska.apk.SigningCredentials
import com.nekolaska.apk.SigningIdentityChangedException
import com.nekolaska.apk.SigningSettings
import com.nekolaska.utils.Toaster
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
    private val exportCurrentKey: (SigningSettings) -> Unit
) {
    private val signer = MySigner(activity.applicationContext)
    private val canShowDialog: Boolean
        get() = !activity.isFinishing && !activity.isDestroyed

    fun show() = activity.lifecycleScope.launch {
        val settings = readSettings() ?: return@launch
        if (!canShowDialog) return@launch
        val binding = DialogSignConfigBinding.inflate(activity.layoutInflater)
        val config = settings.config
        with(binding) {
            credentials.editAlias.setText(config.credentials.alias)
            credentials.editKeyPass.setText(config.credentials.keyPass)
            credentials.editStorePass.setText(config.credentials.storePass)
            editCn.setText(config.commonName)
            editOrg.setText(config.organization)
            editCountry.setText(config.country)
            editValidity.setText(config.validityYears.toString())
        }
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.sign_config)
            .setView(binding.root)
            .setPositiveButton(R.string.save, null)
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        val actions = DialogActions(dialog, binding.signStatus) { busy ->
            binding.btnNewIdentity.isEnabled = !busy
        }
        dialog.getButton(BUTTON_POSITIVE).setOnClickListener {
            val proposed = readForm(binding) ?: return@setOnClickListener
            actions.run(R.string.sign_saving, R.string.sign_save_failed) {
                withContext(Dispatchers.IO) {
                    signer.saveSettings(settings, proposed, currentCoroutineContext()::ensureActive)
                }
                if (dialog.isShowing) {
                    dialog.dismiss()
                    notify(R.string.sign_saved)
                }
            }
        }
        binding.btnNewIdentity.setOnClickListener {
            val proposed = readForm(binding) ?: return@setOnClickListener
            if (proposed.credentials.keyPass.isEmpty() || proposed.credentials.storePass.isEmpty()) {
                actions.showStatus(R.string.sign_new_credentials_required)
                return@setOnClickListener
            }
            confirmReplacement(
                R.string.sign_new_identity,
                R.string.sign_create_identity,
                activity.getString(
                    if (settings.hasKey) R.string.sign_confirm_new_identity else R.string.sign_confirm_first_identity
                ),
                settings,
                onConfirm = {
                    actions.run(R.string.sign_generating, R.string.sign_replace_failed) {
                        val staged = withContext(Dispatchers.IO) {
                            signer.stageNewIdentity(proposed, currentCoroutineContext()::ensureActive)
                        }
                        publishReplacement(R.string.sign_identity_created) { checkActive ->
                            signer.replaceWithStagedKey(settings, staged, proposed, checkActive)
                        }
                    }
                }
            )
        }
    }

    fun showImport(uri: Uri) = activity.lifecycleScope.launch {
        val settings = readSettings() ?: return@launch
        if (!canShowDialog) return@launch
        val binding = DialogSignImportBinding.inflate(activity.layoutInflater)
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.sign_import_key)
            .setView(binding.root)
            .setPositiveButton(R.string.sign_check_key, null)
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        val actions = DialogActions(dialog, binding.signStatus)
        dialog.getButton(BUTTON_POSITIVE).setOnClickListener {
            val credentials = readCredentials(binding.credentials) ?: return@setOnClickListener
            actions.run(R.string.sign_validating, R.string.sign_import_read_failed) {
                val staged = withContext(Dispatchers.IO) {
                    val work = currentCoroutineContext()
                    activity.contentResolver.openInputStream(uri)?.use { input ->
                        signer.stageImport(input, credentials, work::ensureActive)
                    } ?: throw IOException("No document stream")
                }
                if (!dialog.isShowing) return@run
                showStatus(null)
                val fingerprint = staged.certificateSha256.chunked(8).chunked(4)
                    .joinToString("\n") { it.joinToString(" ") }
                confirmReplacement(
                    R.string.sign_confirm_import_title,
                    R.string.sign_replace_key,
                    activity.getString(
                        if (settings.hasKey) R.string.sign_confirm_import else R.string.sign_confirm_first_import,
                        fingerprint
                    ),
                    settings,
                    onConfirm = {
                        actions.run(R.string.sign_replacing, R.string.sign_replace_failed) {
                            publishReplacement(R.string.sign_identity_imported) { checkActive ->
                                signer.replaceWithStagedKey(settings, staged, checkActive = checkActive)
                            }
                        }
                    }
                )
            }
        }
    }

    private suspend fun readSettings() = try {
        withContext(Dispatchers.IO) { signer.settings() }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        notify(R.string.sign_settings_unavailable)
        null
    }

    private fun readForm(binding: DialogSignConfigBinding): SigningConfig? {
        val text = binding.editValidity.text.toString()
        val years = if (text.isBlank()) MySigner.DEFAULT_VALIDITY_YEARS else text.toIntOrNull()
        if (years == null || years !in 1..MySigner.MAX_VALIDITY_YEARS) {
            binding.layoutValidity.error = activity.getString(R.string.sign_validity_invalid, MySigner.MAX_VALIDITY_YEARS)
            binding.editValidity.requestFocus()
            return null
        }
        binding.layoutValidity.error = null
        return SigningConfig(
            credentials = readCredentials(binding.credentials) ?: return null,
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

    private fun confirmReplacement(
        title: Int,
        action: Int,
        message: String,
        settings: SigningSettings,
        onConfirm: () -> Unit
    ) {
        if (!canShowDialog) return
        val confirmation = MaterialAlertDialogBuilder(activity)
            .setTitle(title)
            .setMessage(message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(action, null)
            .apply {
                if (settings.hasKey) {
                    setNeutralButton(R.string.sign_backup_key) { _, _ -> exportCurrentKey(settings) }
                }
            }
            .show()
        confirmation.dismissOnDestroy()
        confirmation.getButton(BUTTON_POSITIVE).setOnClickListener {
            if (!confirmation.isShowing) return@setOnClickListener
            confirmation.dismiss()
            onConfirm()
        }
    }

    private fun AlertDialog.dismissOnDestroy(onDismiss: () -> Unit = {}) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_DESTROY) dismiss()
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
        private val onBusyChanged: (Boolean) -> Unit = {}
    ) {
        private var job: Job? = null
        private var publishing = false

        init {
            dialog.dismissOnDestroy { job?.cancel() }
        }

        fun showStatus(message: Int?) {
            status.text = message?.let { activity.getString(it) }.orEmpty()
            status.visibility = if (message != null) View.VISIBLE else View.GONE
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
                        is InvalidSigningKeyException -> R.string.sign_key_invalid
                        is MissingSigningKeyException -> R.string.sign_no_key_save_credentials
                        is DifferentSigningAliasException -> R.string.sign_credentials_different_certificate
                        else -> fallbackError
                    }
                    if (dialog.isShowing && canShowDialog) {
                        showStatus(message)
                    } else if (publishing) {
                        notify(fallbackError)
                    }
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

        suspend fun publishReplacement(success: Int, block: (() -> Unit) -> Unit) {
            if (!dialog.isShowing || !canShowDialog) return
            val work = currentCoroutineContext()
            work.ensureActive()
            publishing = true
            setUserDismissible(false)
            showStatus(R.string.sign_replacing)
            // Keep the commit result after destruction, but still allow rollback using the original job.
            withContext(NonCancellable) {
                withContext(Dispatchers.IO) {
                    work.ensureActive()
                    block(work::ensureActive)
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
