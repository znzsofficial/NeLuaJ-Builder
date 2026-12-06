package com.nekolaska.utils

import android.Manifest
import android.content.Context
import android.content.pm.PermissionInfo
import com.nekolaska.data.InitConfigContract
import com.nekolaska.data.PermissionItem

class PermissionHelper private constructor(context: Context) {
    companion object : SingletonHolder<PermissionHelper, Context>(::PermissionHelper)

    private val packageManager = context.packageManager

    // 获取所有的权限
    fun getPermissions(): MutableList<PermissionItem> {
        val permissions = linkedMapOf<String, PermissionItem>()
        val clazz = Manifest.permission::class.java
        for (field in clazz.declaredFields) {
            val value = field.get(null) as? String ?: continue
            val key = InitConfigContract.normalizePermission(value) ?: continue
            if (!value.isSystemPermission) {
                permissions[key] = PermissionItem(key, getName(value), false)
            }
        }
        permissions.putIfAbsent("MANAGE_EXTERNAL_STORAGE", PermissionItem("MANAGE_EXTERNAL_STORAGE", "管理外部存储", false))
        return permissions.values.toMutableList()
    }

    fun getName(permission: String): String =
        runCatching {
            packageManager.getPermissionInfo(permission, 0).loadLabel(packageManager).toString()
        }.getOrDefault(permission) // 如果发生异常返回传入的权限名

    @Suppress("DEPRECATION")
    private val String.isSystemPermission: Boolean
        get() = runCatching {
            packageManager.getPermissionInfo(
                this,
                0
            ).protectionLevel and PermissionInfo.PROTECTION_SIGNATURE != 0
        }.getOrDefault(false)
}
