package com.androidmcp.bridge

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import org.json.JSONArray
import org.json.JSONObject

/**
 * 应用清单与启动解析。
 *
 * ADB 关掉之后 android_app_list 就瞎了，但「本机装了哪些 App、各自的启动组件
 * 叫什么」本来只是 PackageManager 的查询能力：清单里声明 QUERY_ALL_PACKAGES
 * （Android 11+ 的包可见性）即可，不需要运行时授权。
 *
 * 启动兜底链也在这里：不少国内 App（本次的抖音商城就是）桌面图标是快捷方式，
 * `getLaunchIntentForPackage` 返回 null，于是按 LAUNCHER → MAIN → 已导出活动
 * 的顺序逐个试，第一个真正 startActivity 成功的即返回。
 */
object Apps {

    private val MAIN_LAUNCHER: Intent
        get() = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)

    /** 桌面能看到的 App（带 label 与 component）。 */
    fun launchable(context: Context, includeSystem: Boolean): JSONArray {
        val items = JSONArray()
        val seen = HashSet<String>()
        for (info in query(context, MAIN_LAUNCHER)) {
            val activity = info.activityInfo ?: continue
            val packageName = activity.packageName
            if (!seen.add(packageName)) continue
            if (!includeSystem && isSystem(activity.applicationInfo)) continue
            items.put(
                JSONObject()
                    .put("package", packageName)
                    .put("label", label(context, info))
                    .put("component", packageName + "/" + activity.name)
                    .put("system", isSystem(activity.applicationInfo)),
            )
        }
        return items
    }

    /** 所有已安装包；checked=true 时附带桌面启动能力。 */
    fun installed(context: Context, includeSystem: Boolean): JSONArray {
        val pm = context.packageManager
        val launchablePackages = HashSet<String>()
        for (info in query(context, MAIN_LAUNCHER)) {
            info.activityInfo?.let { launchablePackages.add(it.packageName) }
        }
        val items = JSONArray()
        for (app in pm.getInstalledApplications(PackageManager.GET_META_DATA)) {
            if (!includeSystem && isSystem(app)) continue
            items.put(
                JSONObject()
                    .put("package", app.packageName)
                    .put("label", runCatching { app.loadLabel(pm).toString() }.getOrDefault(app.packageName))
                    .put("system", isSystem(app))
                    .put("launchable", launchablePackages.contains(app.packageName)),
            )
        }
        return items
    }

    fun snapshot(
        context: Context,
        all: Boolean,
        includeSystem: Boolean,
        query: String,
        limit: Int,
    ): JSONObject {
        val source = if (all) installed(context, includeSystem) else launchable(context, includeSystem)
        val needle = query.trim().lowercase()
        val items = JSONArray()
        var total = 0
        for (i in 0 until source.length()) {
            val item = source.getJSONObject(i)
            val matches = needle.isEmpty() ||
                item.getString("package").lowercase().contains(needle) ||
                item.getString("label").lowercase().contains(needle)
            if (!matches) continue
            total++
            if (limit <= 0 || items.length() < limit) items.put(item)
        }
        return JSONObject()
            .put("ok", true)
            .put("mode", if (all) "installed" else "launchable")
            .put("count", total)
            .put("items", items)
    }

    /** 按包名启动；返回实际命中的组件与尝试过的候选，供 PC 记录。 */
    fun launch(context: Context, packageName: String, clearTop: Boolean = false): JSONObject {
        val candidates = candidates(context, packageName)
        if (candidates.isEmpty()) {
            throw IllegalStateException(
                "no launchable activity for $packageName; list components with GET /v1/apps",
            )
        }
        val attempts = JSONArray()
        var lastError: String? = null
        for (intent in candidates) {
            attempts.put(describe(intent))
            try {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                if (clearTop) intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                context.startActivity(intent)
                return JSONObject()
                    .put("ok", true)
                    .put("package", packageName)
                    .put("component", describe(intent))
                    .put("attempts", attempts)
                    .put("rescued", attempts.length() > 1)
                    .put("clear_top", clearTop)
            } catch (error: Exception) {
                lastError = error.message ?: error.javaClass.simpleName
            }
        }
        throw IllegalStateException("cannot start $packageName: $lastError (attempts: $attempts)")
    }

    /** getLaunchIntent → LAUNCHER → MAIN → 已导出的活动。 */
    private fun candidates(context: Context, packageName: String): List<Intent> {
        val pm = context.packageManager
        val out = ArrayList<Intent>()
        val seen = HashSet<String>()
        fun add(intent: Intent?) {
            if (intent == null) return
            val key = describe(intent)
            if (seen.add(key)) out.add(intent)
        }

        add(pm.getLaunchIntentForPackage(packageName))
        for (info in query(context, MAIN_LAUNCHER.setPackage(packageName))) {
            add(componentIntent(packageName, info.activityInfo?.name ?: continue))
        }
        for (info in query(context, Intent(Intent.ACTION_MAIN).setPackage(packageName))) {
            add(componentIntent(packageName, info.activityInfo?.name ?: continue))
        }
        val activities = runCatching {
            pm.getPackageInfo(packageName, PackageManager.GET_ACTIVITIES).activities
        }.getOrNull() ?: emptyArray()
        val ordered = activities.sortedBy { if (looksLikeEntry(it.name)) 0 else 1 }
        for (activity in ordered) {
            if (!activity.exported) continue
            add(componentIntent(packageName, activity.name))
        }
        return out
    }

    private fun componentIntent(packageName: String, activity: String): Intent =
        Intent(Intent.ACTION_MAIN).setClassName(packageName, activity).addCategory(Intent.CATEGORY_LAUNCHER)

    private fun looksLikeEntry(name: String): Boolean {
        val short = name.substringAfterLast('.')
        return short.contains("Main", ignoreCase = true) ||
            short.contains("Home", ignoreCase = true) ||
            short.contains("Launcher", ignoreCase = true) ||
            short.contains("Splash", ignoreCase = true)
    }

    private fun describe(intent: Intent): String {
        val component = intent.component
        if (component != null) return component.packageName + "/" + component.className
        return (intent.action ?: "intent") + (intent.data?.let { " $it" } ?: "")
    }

    private fun query(context: Context, intent: Intent): List<ResolveInfo> = try {
        context.packageManager.queryIntentActivities(intent, PackageManager.MATCH_ALL)
    } catch (error: Exception) {
        emptyList()
    }

    private fun label(context: Context, info: ResolveInfo): String = try {
        info.loadLabel(context.packageManager).toString()
    } catch (error: Exception) {
        info.activityInfo?.packageName ?: ""
    }

    private fun isSystem(app: ApplicationInfo?): Boolean =
        app != null && (app.flags and ApplicationInfo.FLAG_SYSTEM) != 0
}
