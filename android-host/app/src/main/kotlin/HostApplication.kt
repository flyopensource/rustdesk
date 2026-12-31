package com.carriez.flutter_hbb

import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.os.*
import android.util.Log
import android.widget.Toast
import ffi.FFI
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

val DEBUG_BOOT_COMPLETED = "${BuildConfig.APPLICATION_ID}.DEBUG_BOOT_COMPLETED"
private const val QUICKBOOT_POWERON = "android.intent.action.QUICKBOOT_POWERON"

private data class UnattendedPolicyState(
    val enabled: Boolean,
    val revision: String,
    val rootCommand: String,
)

/** The service and accessibility input can both outlive the activity. */
class HostApplication : MainApplication(), ServiceConnection {
    private val logTag = "HostApplication"
    private val prefs by lazy { getSharedPreferences(KEY_SHARED_PREFERENCES, MODE_PRIVATE) }
    // A reminder must never opt users into automatic startup if they switch back.
    var remindAfterBoot: Boolean
        get() = prefs.getBoolean("host-boot-reminder", prefs.getBoolean(KEY_START_ON_BOOT_OPT, false))
        set(value) { prefs.edit().putBoolean("host-boot-reminder", value).apply() }
    // The projection grant ends with the process. Only an explicit refusal or Stop
    // should suppress the next foreground request across launches.
    var promptedPolicy = ""
    var dismissedPolicy: String
        get() = prefs.getString("host-dismissed-policy", "").orEmpty()
        set(value) { prefs.edit().putString("host-dismissed-policy", value).apply() }

    @Volatile var rootAvailable = false
        private set
    @Volatile var rootExecutor = ""
        private set
    @Volatile private var applyingUnattended = false
    @Volatile private var attemptedRevision = ""
    @Volatile private var lastAppliedRevision = ""
    @Volatile private var retryAtMs = 0L
    @Volatile private var requestingProjection = false
    @Volatile private var requestingProjectionSince = 0L

    private var bound = false
    var service: MainService? = null
        private set
    private var running = false
    private val main = Handler(Looper.getMainLooper())
    private val unattendedExecutor = Executors.newSingleThreadExecutor()

    private val unattendedProjectionReceiver = object : ResultReceiver(main) {
        override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
            requestingProjection = false
            if (resultCode == RES_FAILED) {
                val policy = promptedPolicy
                if (policy.isNotEmpty()) {
                    dismissedPolicy = policy
                }
                val storageReady = ManagedStorage.ready(this@HostApplication)
                saveUnattendedResult(
                    UnattendedApplyResult(
                        status = if (rootAvailable) "partial" else "pending_user_action",
                        rootExecutor = rootExecutor,
                        rootAvailable = rootAvailable,
                        accessibilityReady = InputService.isOpen,
                        allFilesAccessReady = storageReady,
                        sharedStorageRoot = if (storageReady) ManagedStorage.root() else "",
                        lastError = "screen_capture_user_action_required",
                    ),
                    policy,
                )
            }
        }
    }

    private val unattendedTick = object : Runnable {
        override fun run() {
            checkUnattendedPolicy()
            main.postDelayed(this, 1000L)
        }
    }

    fun isUnattendedApplying(): Boolean = applyingUnattended

    fun isUnattendedApplied(revision: String): Boolean =
        revision.isNotEmpty() && lastAppliedRevision == revision && !applyingUnattended

    override fun onCreate() {
        super.onCreate()
        // path_provider on Android stores RustDesk keys and configuration in app_flutter.
        val dir = getDir("flutter", MODE_PRIVATE).absolutePath
        val home = (getExternalFilesDir(null) ?: filesDir).absolutePath
        prefs.edit().putString(KEY_APP_DIR_CONFIG_PATH, dir).apply()
        val args = JSONArray().put(dir).put(home).put("${Build.BRAND}-${Build.MODEL}")
        check(FFI.hostCommand("init", value = args.toString()) == "ok")
        MainActivity.flutterMethodChannel = this
        val clipboard = RdClipboardManager(getSystemService(CLIPBOARD_SERVICE) as ClipboardManager)
        MainActivity.rdClipboardManager = clipboard
        FFI.setClipboardManager(clipboard)
        FFI.setInputServiceOpen(InputService.isOpen)
        if (!canRecord()) FFI.hostCommand("enable-audio", value = "N")
        reportPermissions()
        main.post(unattendedTick)
    }

    fun canRecord() = Build.VERSION.SDK_INT >= 30 &&
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun reportPermissions() {
        val storage = ManagedStorage.ready(this)
        val flags = (if (running && MainService.isReady) 1 else 0) or
            (if (InputService.isOpen) 2 else 0) or (if (storage) 4 else 0)
        FFI.hostCommand("permissions", flags, if (storage) ManagedStorage.root() else "")
    }

    private fun readUnattendedPolicy(): UnattendedPolicyState {
        val raw = FFI.hostCommand("unattended-policy")
        if (raw.isEmpty()) return UnattendedPolicyState(false, "", "")
        return try {
            val json = JSONObject(raw)
            UnattendedPolicyState(
                enabled = json.optBoolean("enabled", false),
                revision = json.optString("revision", ""),
                rootCommand = json.optString("rootCommand", ""),
            )
        } catch (error: Exception) {
            Log.w(logTag, "Failed to parse unattended policy", error)
            UnattendedPolicyState(false, "", "")
        }
    }

    private fun saveUnattendedResult(result: UnattendedApplyResult, appliedRevision: String) {
        val payload = JSONObject()
            .put("status", result.status)
            .put("root_executor", result.rootExecutor)
            .put("root_available", result.rootAvailable)
            .put("accessibility_ready", result.accessibilityReady)
            .put("all_files_access_ready", result.allFilesAccessReady)
            .put("shared_storage_root", result.sharedStorageRoot)
            .put("last_error", result.lastError)
            .put("applied_revision", appliedRevision)
        FFI.hostCommand("unattended-result", value = payload.toString())
    }

    private fun checkUnattendedPolicy() {
        val policy = readUnattendedPolicy()
        if (policy.revision.isEmpty()) return
        val now = SystemClock.elapsedRealtime()
        if (requestingProjection && now - requestingProjectionSince > 15_000L) {
            requestingProjection = false
        }
        if (applyingUnattended) return

        val needsApply = policy.revision != attemptedRevision ||
            (retryAtMs != 0L && now >= retryAtMs)
        if (!needsApply) {
            if (policy.enabled && rootAvailable && !MainService.isReady &&
                !requestingProjection && dismissedPolicy != policy.revision && retryAtMs == 0L) {
                retryAtMs = now + 5_000L
            }
            return
        }

        applyingUnattended = true
        attemptedRevision = policy.revision
        retryAtMs = now + 30_000L
        val requested = if (policy.enabled) policy.rootCommand.ifEmpty { "auto" } else "disabled"
        unattendedExecutor.execute {
            try {
                val result = UnattendedRoot.apply(this, requested)
                rootAvailable = result.rootAvailable
                rootExecutor = result.rootExecutor
                lastAppliedRevision = policy.revision
                saveUnattendedResult(result, policy.revision)
                main.post { reportPermissions() }

                val fullyReady = !policy.enabled ||
                    (result.status == "success" && MainService.isReady &&
                        InputService.isOpen && ManagedStorage.ready(this))
                if (fullyReady) {
                    retryAtMs = 0L
                }
                if (policy.enabled && result.rootAvailable &&
                    !MainService.isReady && dismissedPolicy != policy.revision) {
                    main.post { startUnattendedSharing(policy.revision) }
                }
            } catch (error: Exception) {
                Log.w(logTag, "Failed to apply unattended policy", error)
            } finally {
                applyingUnattended = false
            }
        }
    }

    private fun startUnattendedSharing(revision: String) {
        if (MainService.isReady) {
            requestingProjection = false
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (requestingProjection && now - requestingProjectionSince < 15_000L) return
        requestingProjection = true
        requestingProjectionSince = now
        promptedPolicy = revision
        try {
            val intent = Intent(this, PermissionRequestTransparentActivity::class.java).apply {
                action = ACT_REQUEST_MEDIA_PROJECTION
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
                putExtra(EXT_MEDIA_PROJECTION_RESULT_RECEIVER, unattendedProjectionReceiver)
            }
            startActivity(intent)
        } catch (error: Exception) {
            Log.w(logTag, "Direct projection launch failed, falling back to MainService", error)
            startMainServiceForProjection()
        }
    }

    private fun startMainServiceForProjection() {
        val intent = Intent(this, MainService::class.java).apply {
            action = ACT_INIT_MEDIA_PROJECTION_AND_SERVICE
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        } catch (error: Exception) {
            requestingProjection = false
            Log.w(logTag, "Cannot start MainService for projection", error)
        }
    }

    fun onBootCompleted(action: String, pending: BroadcastReceiver.PendingResult) {
        val shouldTryBoot = UnattendedRoot.hasSavedBootPolicy(this) || readUnattendedPolicy().enabled
        if (shouldTryBoot) {
            applyingUnattended = true
        }
        unattendedExecutor.execute {
            try {
                val policy = readUnattendedPolicy()
                if (UnattendedRoot.hasSavedBootPolicy(this) || policy.enabled) {
                    if (MainService.isReady || requestingProjection) {
                        return@execute
                    }
                    val fallback = if (policy.enabled) policy.rootCommand.ifEmpty { "auto" } else ""
                    val result = UnattendedRoot.applyBootPolicy(this, fallback)
                    rootAvailable = result.rootAvailable
                    rootExecutor = result.rootExecutor
                    if (policy.revision.isNotEmpty()) {
                        attemptedRevision = policy.revision
                        lastAppliedRevision = policy.revision
                        saveUnattendedResult(result, policy.revision)
                    }
                    if (result.rootAvailable) {
                        retryAtMs = SystemClock.elapsedRealtime() + 30_000L
                        main.post {
                            if (!MainService.isReady) {
                                requestingProjection = true
                                requestingProjectionSince = SystemClock.elapsedRealtime()
                                if (policy.revision.isNotEmpty()) {
                                    promptedPolicy = policy.revision
                                }
                                startMainServiceForProjection()
                            }
                        }
                        return@execute
                    }
                }
                if (action == Intent.ACTION_BOOT_COMPLETED && remindAfterBoot) {
                    showBootReminderNotification()
                }
            } catch (error: Exception) {
                Log.w(logTag, "Boot recovery failed", error)
            } finally {
                applyingUnattended = false
                pending.finish()
            }
        }
    }

    private fun showBootReminderNotification() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            return
        }
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = "host-start"
        val appName = getString(R.string.app_name)
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(
                NotificationChannel(channel, appName, NotificationManager.IMPORTANCE_DEFAULT)
            )
        }
        val hint = if (java.util.Locale.getDefault().language == "zh") "点击打开应用，确认屏幕共享"
            else "Open $appName to confirm screen sharing"
        val open = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        manager.notify(
            20001,
            androidx.core.app.NotificationCompat.Builder(this, channel)
                .setSmallIcon(R.mipmap.ic_stat_logo)
                .setContentTitle(appName)
                .setContentText(hint)
                .setAutoCancel(true)
                .setContentIntent(open)
                .build(),
        )
    }

    // Existing service callbacks. No Flutter engine or activity reference is needed.
    fun invokeMethod(method: String, args: Any?) {
        main.post {
            when (method) {
                "on_state_changed" -> {
                    if (MainService.isReady) {
                        requestingProjection = false
                        if (!bound) {
                            bound = bindService(Intent(this, MainService::class.java), this, 0)
                            if (!bound) stopSharing()
                        }
                        if (rootAvailable && InputService.isOpen && ManagedStorage.ready(this)) {
                            retryAtMs = 0L
                        }
                    } else if (!MainService.isReady && bound) {
                        stopSharing()
                        if (rootAvailable && lastAppliedRevision.isNotEmpty() &&
                            dismissedPolicy != lastAppliedRevision) {
                            retryAtMs = SystemClock.elapsedRealtime() + 5_000L
                        }
                    }
                    reportPermissions()
                }
                "stop_service" -> stopSharing()
                "msgbox" -> Toast.makeText(this, (args as? Map<*, *>)?.get("text")?.toString(), Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
        service = (binder as MainService.LocalBinder).getService()
        if (!MainService.isReady) return stopSharing()
        FFI.startService()
        dismissedPolicy = ""
        running = true
        requestingProjection = false
        if (rootAvailable && InputService.isOpen && ManagedStorage.ready(this)) {
            retryAtMs = 0L
        }
        reportPermissions()
    }

    override fun onServiceDisconnected(name: ComponentName) {
        service = null
        stopSharing()
    }

    fun stopSharing() {
        running = false
        requestingProjection = false
        FFI.hostCommand("stop")
        val clients = JSONArray(FFI.hostCommand("clients"))
        for (i in 0 until clients.length()) {
            val id = clients.getJSONObject(i).getInt("id")
            FFI.hostCommand("close", id)
            service?.cancelNotification(id)
        }
        if (bound) unbindService(this)
        bound = false
        service?.destroy() ?: stopService(Intent(this, MainService::class.java))
        service = null
        reportPermissions()
    }
}

// Automatically restores unattended root hosts on boot, or shows a local reminder otherwise.
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != QUICKBOOT_POWERON &&
            action != DEBUG_BOOT_COMPLETED) {
            return
        }
        val app = context.applicationContext as HostApplication
        app.onBootCompleted(action, goAsync())
    }
}
