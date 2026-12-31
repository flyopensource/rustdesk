package com.carriez.flutter_hbb

import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log

enum class RootCommandStyle { DASH_C, UID_SHELL }

data class RootExecutor(val command: String, val style: RootCommandStyle)

private data class RootResult(val ok: Boolean, val output: String)

data class UnattendedApplyResult(
    val status: String,
    val rootExecutor: String,
    val rootAvailable: Boolean,
    val accessibilityReady: Boolean,
    val allFilesAccessReady: Boolean,
    val sharedStorageRoot: String,
    val lastError: String,
)

object UnattendedRoot {
    private const val LOG_TAG = "UnattendedRoot"
    private const val COMMAND_TIMEOUT_MS = 3000L
    private const val ACCESSIBILITY_WAIT_MS = 1000L
    private val ACCESSIBILITY_SERVICES_REGEX = Regex("[A-Za-z0-9_./:$-]*")

    fun validRootExecutor(command: String): Boolean {
        return command.isNotEmpty() &&
            command.length <= 255 &&
            command != "disabled" &&
            command.none { it.isWhitespace() || it.isISOControl() }
    }

    fun hasSavedBootPolicy(context: Context): Boolean {
        val prefs = context.getSharedPreferences(KEY_SHARED_PREFERENCES, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_START_ON_BOOT_OPT, false)) return false
        return savedExecutor(context) != null
    }

    private fun savedExecutor(context: Context): RootExecutor? {
        val prefs = context.getSharedPreferences(KEY_SHARED_PREFERENCES, Context.MODE_PRIVATE)
        val command = prefs.getString(KEY_UNATTENDED_ROOT_COMMAND, "").orEmpty()
        if (!validRootExecutor(command)) return null
        val style = when (prefs.getString(KEY_UNATTENDED_ROOT_STYLE, "")) {
            RootCommandStyle.DASH_C.name -> RootCommandStyle.DASH_C
            RootCommandStyle.UID_SHELL.name -> RootCommandStyle.UID_SHELL
            else -> return null
        }
        return RootExecutor(command, style)
    }

    private fun runRoot(executor: RootExecutor, command: String): RootResult {
        if (!validRootExecutor(executor.command)) return RootResult(false, "")
        val commandLine = when (executor.style) {
            RootCommandStyle.DASH_C -> listOf(executor.command, "-c", command)
            RootCommandStyle.UID_SHELL -> listOf(executor.command, "0", "sh", "-c", command)
        }
        val process = try {
            ProcessBuilder(commandLine).redirectErrorStream(true).start()
        } catch (_: Exception) {
            return RootResult(false, "")
        }
        runCatching { process.outputStream.close() }
        val deadline = SystemClock.elapsedRealtime() + COMMAND_TIMEOUT_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            try {
                val code = process.exitValue()
                val output = runCatching {
                    process.inputStream.bufferedReader().use { it.readText().trim() }
                }.getOrDefault("")
                return RootResult(code == 0, output)
            } catch (_: IllegalThreadStateException) {
                try {
                    Thread.sleep(50)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }
        runCatching { process.destroy() }
        runCatching { process.inputStream.close() }
        return RootResult(false, "")
    }

    private fun verifyExecutor(executor: RootExecutor): Boolean {
        val result = runRoot(executor, "id -u")
        return result.ok && result.output == "0"
    }

    private fun findRootExecutor(requested: String): RootExecutor? {
        val candidates = when (requested) {
            "auto" -> listOf("su", "testsu")
            else -> if (validRootExecutor(requested)) listOf(requested) else emptyList()
        }
        for (command in candidates) {
            for (style in RootCommandStyle.values()) {
                val executor = RootExecutor(command, style)
                if (verifyExecutor(executor)) return executor
            }
        }
        return null
    }

    fun apply(context: Context, requested: String): UnattendedApplyResult {
        val storageBefore = ManagedStorage.ready(context)
        val storageRootBefore = if (storageBefore) ManagedStorage.root() else ""
        if (requested == "disabled") {
            context.getSharedPreferences(KEY_SHARED_PREFERENCES, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_START_ON_BOOT_OPT, false)
                .remove(KEY_UNATTENDED_ROOT_COMMAND)
                .remove(KEY_UNATTENDED_ROOT_STYLE)
                .apply()
            return UnattendedApplyResult(
                status = "disabled",
                rootExecutor = "",
                rootAvailable = false,
                accessibilityReady = InputService.isOpen,
                allFilesAccessReady = storageBefore,
                sharedStorageRoot = storageRootBefore,
                lastError = "",
            )
        }
        val executor = findRootExecutor(requested)
            ?: return UnattendedApplyResult(
                status = "pending_user_action",
                rootExecutor = "",
                rootAvailable = false,
                accessibilityReady = InputService.isOpen,
                allFilesAccessReady = storageBefore,
                sharedStorageRoot = storageRootBefore,
                lastError = "root_unavailable",
            )
        return applyWithExecutor(context, executor)
    }

    fun applyBootPolicy(context: Context, fallbackRequested: String): UnattendedApplyResult {
        val saved = savedExecutor(context)?.takeIf { verifyExecutor(it) }
        val executor = saved ?: fallbackRequested.takeIf { it.isNotEmpty() && it != "disabled" }
            ?.let { findRootExecutor(it) }
        if (executor == null) {
            val storageReady = ManagedStorage.ready(context)
            return UnattendedApplyResult(
                status = "pending_user_action",
                rootExecutor = "",
                rootAvailable = false,
                accessibilityReady = InputService.isOpen,
                allFilesAccessReady = storageReady,
                sharedStorageRoot = if (storageReady) ManagedStorage.root() else "",
                lastError = "root_unavailable",
            )
        }
        return applyWithExecutor(context, executor)
    }

    private fun applyWithExecutor(context: Context, executor: RootExecutor): UnattendedApplyResult {
        val pkg = context.packageName
        val storageSet = if (BuildConfig.MANAGED_STORAGE && !ManagedStorage.ready(context)) {
            if (Build.VERSION.SDK_INT >= 30) {
                runRoot(executor, "appops set --uid $pkg MANAGE_EXTERNAL_STORAGE allow")
            } else if (Build.VERSION.SDK_INT >= 23) {
                runRoot(
                    executor,
                    "pm grant $pkg android.permission.READ_EXTERNAL_STORAGE && " +
                        "pm grant $pkg android.permission.WRITE_EXTERNAL_STORAGE"
                )
            } else {
                RootResult(true, "")
            }
        } else {
            RootResult(true, "")
        }

        val screenSet = runRoot(executor, "input keyevent KEYCODE_WAKEUP")

        val component = ComponentName(context, InputService::class.java).flattenToString()
        val current = runRoot(executor, "settings get secure enabled_accessibility_services")
        if (!current.ok) {
            val storageReady = ManagedStorage.ready(context)
            return UnattendedApplyResult(
                status = "failed",
                rootExecutor = executor.command,
                rootAvailable = true,
                accessibilityReady = InputService.isOpen,
                allFilesAccessReady = storageReady,
                sharedStorageRoot = if (storageReady) ManagedStorage.root() else "",
                lastError = "accessibility_read_failed",
            )
        }
        val existing = current.output.takeUnless { it == "null" }.orEmpty()
        if (!existing.matches(ACCESSIBILITY_SERVICES_REGEX)) {
            val storageReady = ManagedStorage.ready(context)
            return UnattendedApplyResult(
                status = "failed",
                rootExecutor = executor.command,
                rootAvailable = true,
                accessibilityReady = InputService.isOpen,
                allFilesAccessReady = storageReady,
                sharedStorageRoot = if (storageReady) ManagedStorage.root() else "",
                lastError = "accessibility_value_invalid",
            )
        }
        val services = existing.split(':').filter { it.isNotEmpty() }.toMutableList()
        val needsComponent = !services.contains(component)
        if (needsComponent) services.add(component)
        val accessibilitySet = if (needsComponent || !InputService.isOpen) {
            runRoot(
                executor,
                "settings put secure enabled_accessibility_services ${services.joinToString(":")} && " +
                    "settings put secure accessibility_enabled 1"
            )
        } else {
            RootResult(true, "")
        }

        val projectionSet = runRoot(executor, "appops set $pkg PROJECT_MEDIA allow")
        val bootSet = runRoot(
            executor,
            "appops set $pkg SYSTEM_ALERT_WINDOW allow && dumpsys deviceidle whitelist +$pkg"
        )
        if (Build.VERSION.SDK_INT >= 33) {
            runRoot(executor, "pm grant $pkg android.permission.POST_NOTIFICATIONS")
        }

        context.getSharedPreferences(KEY_SHARED_PREFERENCES, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_START_ON_BOOT_OPT, true)
            .putString(KEY_UNATTENDED_ROOT_COMMAND, executor.command)
            .putString(KEY_UNATTENDED_ROOT_STYLE, executor.style.name)
            .apply()

        if (accessibilitySet.ok && !InputService.isOpen) {
            val waitDeadline = SystemClock.elapsedRealtime() + ACCESSIBILITY_WAIT_MS
            while (!InputService.isOpen && SystemClock.elapsedRealtime() < waitDeadline) {
                try {
                    Thread.sleep(100)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }

        val storageReady = ManagedStorage.ready(context)
        val accessibilityReady = InputService.isOpen
        val storageOk = storageSet.ok && storageReady
        val ok = storageOk && screenSet.ok && accessibilitySet.ok && projectionSet.ok && bootSet.ok
        val lastError = when {
            ok -> ""
            !BuildConfig.MANAGED_STORAGE -> "managed_storage_not_in_build"
            !storageOk -> "all_files_access_grant_failed"
            !screenSet.ok -> "screen_wake_failed"
            !accessibilitySet.ok -> "accessibility_enable_failed"
            !projectionSet.ok -> "screen_capture_grant_failed"
            else -> "boot_permission_grant_failed"
        }
        Log.d(
            LOG_TAG,
            "apply ok=$ok executor=${executor.command} style=${executor.style} " +
                "accessibility=$accessibilityReady storage=$storageReady error=$lastError"
        )
        return UnattendedApplyResult(
            status = if (ok) "success" else "partial",
            rootExecutor = executor.command,
            rootAvailable = true,
            accessibilityReady = accessibilityReady,
            allFilesAccessReady = storageReady,
            sharedStorageRoot = if (storageReady) ManagedStorage.root() else "",
            lastError = lastError,
        )
    }
}
