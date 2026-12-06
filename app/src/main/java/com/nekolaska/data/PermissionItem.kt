package com.nekolaska.data

class PermissionItem(val key: String, val value: String, var checked: Boolean)

internal const val PLATFORM_PERMISSION_PREFIX = "android.permission."

internal fun manifestPermissionName(permission: String): String? =
    InitConfigContract.normalizePermission(permission)?.let { normalized ->
        if ('.' in normalized) normalized else PLATFORM_PERMISSION_PREFIX + normalized
    }

internal fun mergePermissionSelection(current: List<String>, options: List<PermissionItem>): List<String> {
    val available = options.mapTo(mutableSetOf()) { it.key }
    val selected = options.filter { it.checked }.mapTo(linkedSetOf()) { it.key }
    return current.filter { it !in available || it in selected } + (selected - current.toSet())
}
