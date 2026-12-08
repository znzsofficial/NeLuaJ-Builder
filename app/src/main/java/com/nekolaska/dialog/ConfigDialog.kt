package com.nekolaska.dialog

import android.content.Context
import android.content.DialogInterface
import android.view.LayoutInflater
import android.view.WindowManager
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.nekolaska.Builder.R
import com.nekolaska.Builder.databinding.DialogConfigBinding
import com.nekolaska.data.InitConfigContract
import com.nekolaska.data.ProjectInitValues

internal class ConfigDialog(
    context: Context,
    startingValues: ProjectInitValues,
    restored: Form?,
    onApply: (ProjectInitValues) -> Unit
) {
    data class Form(
        val name: String, val packageName: String, val versionName: String, val versionCode: String,
        val targetSdk: String, val minSdk: String, val debug: Boolean
    )

    private val binding = DialogConfigBinding.inflate(LayoutInflater.from(context))
    private val initial = Form(
        startingValues.appName, startingValues.packageName, startingValues.versionName,
        startingValues.versionCode.toString(), startingValues.targetSDK.toString(),
        startingValues.minSDK.toString(), startingValues.debuggable
    )
    val dialog: AlertDialog

    fun form() = with(binding) {
        Form(editName.text.toString(), editPackage.text.toString(), editVersionName.text.toString(),
            editVersionCode.text.toString(), editTarget.text.toString(), editMin.text.toString(), editDebug.isChecked)
    }

    private fun loadForm(cfg: Form) = binding.apply {
        layoutName.error = null
        layoutPackage.error = null
        layoutVersionName.error = null
        layoutVersionCode.error = null
        layoutTarget.error = null
        layoutMin.error = null
        editName.setText(cfg.name)
        editPackage.setText(cfg.packageName)
        editVersionName.setText(cfg.versionName)
        editVersionCode.setText(cfg.versionCode)
        editTarget.setText(cfg.targetSdk)
        editMin.setText(cfg.minSdk)
        editDebug.isChecked = cfg.debug
    }

    init {
        loadForm(restored ?: initial)
        dialog = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.workflow_edit_config)
            .setView(binding.root)
            .setPositiveButton(R.string.workflow_apply, null)
            .setNegativeButton(android.R.string.cancel, null)
            .setNeutralButton(R.string.reset, null)
            .show()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        // Keep the form open while there are invalid fields.
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            val form = form()
            val versionCode = form.versionCode.trim().toIntOrNull()
            val targetSdk = form.targetSdk.trim().toIntOrNull()
            val minSdk = form.minSdk.trim().toIntOrNull()
            val edited = startingValues.copy(
                appName = form.name,
                packageName = form.packageName,
                versionName = form.versionName,
                versionCode = versionCode ?: 0,
                targetSDK = targetSdk ?: 0,
                minSDK = minSdk ?: 0,
                debuggable = form.debug
            )
            val errors = InitConfigContract.validate(edited).map { it.key }.toSet()
            val positiveNumber = context.getString(R.string.error_positive_number)
            binding.layoutName.error = context.getString(R.string.error_invalid_app_name).takeIf { "app_name" in errors }
            binding.layoutPackage.error = context.getString(R.string.error_invalid_package).takeIf { "package_name" in errors }
            binding.layoutVersionName.error = context.getString(R.string.error_required).takeIf { "ver_name" in errors }
            binding.layoutVersionCode.error = positiveNumber.takeIf { "ver_code" in errors }
            binding.layoutTarget.error = when {
                targetSdk == null || targetSdk < 1 -> positiveNumber
                "target_sdk" in errors -> context.getString(R.string.error_sdk_order)
                else -> null
            }
            binding.layoutMin.error = positiveNumber.takeIf { "min_sdk" in errors }
            val invalid = listOf(
                binding.layoutName,
                binding.layoutPackage,
                binding.layoutVersionName,
                binding.layoutVersionCode,
                binding.layoutMin,
                binding.layoutTarget
            ).firstOrNull { it.error != null }
            if (invalid != null) {
                invalid.editText?.requestFocus()
                return@setOnClickListener
            }

            onApply(edited)
            dialog.dismiss()
        }
        dialog.getButton(DialogInterface.BUTTON_NEUTRAL).setOnClickListener {
            loadForm(initial)
        }
    }
}
