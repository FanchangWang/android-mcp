package com.androidmcp.bridge.ui

import com.androidmcp.bridge.Permissions

/** Chinese labels for the permission vocabulary the APK reports over HTTP in English ids. */
internal fun categoryLabel(permission: String): String = when (Permissions.category(permission)) {
    "required" -> "必要"
    "guide" -> "引导"
    else -> "可选"
}

internal fun howLabel(permission: String): String = when {
    permission == Permissions.ADB_PAIRING -> "同意后自动读配对码，不用手输"
    permission == Permissions.ADB_WIRELESS -> "同意后自动跳页并代你打开开关"
    // manifest 只声明了 READ_SMS，但系统按权限组提示成「发送和查看」，先说清楚。
    permission == Permissions.SMS -> "同意后弹系统框（提示会写成「发送和查看」，实际只读）"
    Permissions.how(permission) == "manual" -> "需在系统设置里手动开启"
    Permissions.how(permission) == "system_dialog" -> "同意后弹系统框"
    Permissions.how(permission) == "automatic" -> "安装即得"
    Permissions.how(permission) == "none" -> "随无障碍服务生效"
    else -> "无需操作"
}
