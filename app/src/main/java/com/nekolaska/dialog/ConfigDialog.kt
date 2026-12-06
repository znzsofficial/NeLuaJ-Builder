package com.nekolaska.dialog

import android.annotation.SuppressLint
import android.content.Context
import android.content.DialogInterface
import android.view.LayoutInflater
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.nekolaska.Builder.R
import com.nekolaska.Builder.databinding.DialogConfigBinding
import com.nekolaska.data.InitConfigContract
import com.nekolaska.data.ProjectInitValues

@SuppressLint("SetTextI18n")
internal class ConfigDialog(
    context: Context,
    startingValues: ProjectInitValues,
    restored: Form?,
    onOk: (ProjectInitValues) -> Unit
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
        // 使用空按钮占位，在 show() 后重写点击逻辑以阻止自动关闭
        dialog = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.title_project_settings)
            .setView(binding.root)
            .setPositiveButton(android.R.string.ok, null)
            .setNegativeButton(android.R.string.cancel, null)
            .setNeutralButton(R.string.reset, null)
            .show()
        // 重写按钮点击，Reset 不关闭对话框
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
            val errors = InitConfigContract.validate(edited).associate { it.key to it.message }
            val positiveNumber = context.getString(R.string.error_positive_number)
            binding.layoutName.error = errors["app_name"]
            binding.layoutPackage.error = errors["package_name"]
            binding.layoutVersionName.error = errors["ver_name"]
            binding.layoutVersionCode.error = if (versionCode == null) positiveNumber else errors["ver_code"]
            binding.layoutTarget.error = if (targetSdk == null) positiveNumber else errors["target_sdk"]
            binding.layoutMin.error = if (minSdk == null) positiveNumber else errors["min_sdk"]
            if (listOf(
                    binding.layoutName,
                    binding.layoutPackage,
                    binding.layoutVersionName,
                    binding.layoutVersionCode,
                    binding.layoutTarget,
                    binding.layoutMin
                ).any { it.error != null }
            ) return@setOnClickListener

            onOk(edited)
            dialog.dismiss()
        }
        dialog.getButton(DialogInterface.BUTTON_NEUTRAL).setOnClickListener {
            loadForm(initial)
        }
    }
}
