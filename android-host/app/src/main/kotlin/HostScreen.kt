package com.carriez.flutter_hbb

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.os.*
import android.media.MediaCodecInfo
import android.media.MediaCodecInfo.CodecCapabilities.*
import android.media.MediaCodecList
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.view.WindowInsets
import android.widget.*
import ffi.FFI
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

class MainActivity : Activity() {
    companion object {
        // Called by the shared services, including while the UI is closed.
        var flutterMethodChannel: HostApplication? = null
        var rdClipboardManager: RdClipboardManager? = null
    }

    private val host get() = application as HostApplication
    private val main = Handler(Looper.getMainLooper())
    private val chinese get() = Locale.getDefault().language == "zh"
    private fun label(zh: String, en: String) = if (chinese) zh else en
    private fun text(id: Int) = findViewById<TextView>(id)
    private fun toggle(id: Int) = findViewById<Switch>(id)
    private fun toast(value: String) = Toast.makeText(this, value, Toast.LENGTH_SHORT).show()
    private var renderedState = ""
    private var clientState = ""
    private var sharing = false
    private var requesting = false
    private var deviceId = ""
    private var currentUnattendedPolicy = ""
    private val history = mutableMapOf<Int, ArrayDeque<String>>()
    private var chatId: Int? = null
    private var conversation: TextView? = null
    private var chatDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.host)
        if (Build.VERSION.SDK_INT >= 30) {
            findViewById<View>(R.id.root).setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        }
        text(R.id.hostVersion).text = "${getString(R.string.app_name)} Host   ·   ${BuildConfig.VERSION_NAME}"
        adjustColumns(resources.configuration)
        text(R.id.idLabel).text = label("本机 ID", "Device ID")
        text(R.id.copy).apply {
            text = label("复制", "Copy")
            setOnClickListener {
                if (deviceId.isNotBlank()) {
                    (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager)
                        .setPrimaryClip(ClipData.newPlainText("${getString(R.string.app_name)} ID", deviceId))
                    if (Build.VERSION.SDK_INT < 33) toast(label("已复制设备 ID", "Device ID copied"))
                }
            }
        }
        text(R.id.passwordLabel).text = label("临时密码", "One-time password")
        text(R.id.refresh).apply {
            text = label("刷新", "Renew")
            setOnClickListener { FFI.hostCommand("refresh"); render() }
        }
        text(R.id.share).setOnClickListener {
            if (sharing || MainService.isReady) {
                host.dismissedPolicy = currentUnattendedPolicy.ifEmpty { host.promptedPolicy }
                host.stopSharing()
                render()
            } else beginSharing()
        }
        text(R.id.permissionTitle).text = label("远程权限", "Remote permissions")
        text(R.id.settingsTitle).text = label("安全与启动", "Security & startup")
        text(R.id.input).setOnClickListener { startAction(this, Settings.ACTION_ACCESSIBILITY_SETTINGS) }
        text(R.id.storage).setOnClickListener {
            if (!ManagedStorage.request(this)) toast(label("无法打开存储设置", "Storage settings unavailable"))
        }
        option(R.id.files, "enable-file-transfer", label("文件传输", "File transfer"))
        option(R.id.clipboard, "enable-clipboard", label("剪贴板同步", "Clipboard sync"))
        option(R.id.audio, "enable-audio", label("共享设备声音", "Device audio"))
        toggle(R.id.audio).visibility = if (Build.VERSION.SDK_INT >= 30) View.VISIBLE else View.GONE
        toggle(R.id.boot).apply {
            text = label("开机提醒共享", "Remind me after reboot")
            isChecked = host.remindAfterBoot
            setOnClickListener {
                host.remindAfterBoot = isChecked
                if (isChecked && Build.VERSION.SDK_INT >= 33) {
                    requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 3)
                }
            }
        }
        text(R.id.secure).setOnClickListener { passwordDialog() }
        runCatching { registerEncoders() }.onFailure {
            android.util.Log.w("HostScreen", "Cannot query hardware encoders", it)
        }
    }

    override fun onConfigurationChanged(config: Configuration) {
        super.onConfigurationChanged(config)
        adjustColumns(config)
    }

    private fun adjustColumns(config: Configuration) {
        val wide = config.screenWidthDp >= 600
        val columns = findViewById<LinearLayout>(R.id.columns)
        columns.orientation = if (wide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        for (i in 0..1) {
            columns.getChildAt(i).layoutParams = LinearLayout.LayoutParams(
                if (wide) 0 else -1, -2, if (wide) 1f else 0f
            ).apply { if (wide && i == 1) marginStart = (20 * resources.displayMetrics.density).toInt() }
        }
    }

    private fun option(id: Int, key: String, title: String) {
        toggle(id).apply {
            text = title
            setOnClickListener {
                if (isChecked && id == R.id.audio && !host.canRecord()) {
                    isChecked = false
                    requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 2)
                } else {
                    setOption(key, isChecked)
                }
            }
        }
    }

    private fun setOption(key: String, enabled: Boolean) {
        renderedState = ""
        if (FFI.hostCommand(key, value = if (enabled) "" else "N") != "ok") {
            toast(label("当前连接或策略不允许更改", "Current connection or policy prevents changes"))
        }
        render()
    }

    private fun beginSharing() {
        if (requesting) return
        requesting = true
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        } else requestShare()
    }

    private fun requestShare() {
        if (BuildConfig.DEBUG) android.util.Log.d("HostState", "Requesting screen consent")
        val intent = Intent(this, PermissionRequestTransparentActivity::class.java)
            .setAction(ACT_REQUEST_MEDIA_PROJECTION)
        startActivityForResult(intent, REQ_INVOKE_PERMISSION_ACTIVITY_MEDIA_PROJECTION)
    }

    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        super.onActivityResult(code, result, data)
        if (code == REQ_INVOKE_PERMISSION_ACTIVITY_MEDIA_PROJECTION) {
            requesting = false
            if (result == RES_FAILED) {
                host.dismissedPolicy = host.promptedPolicy
                toast(label("已取消共享", "Sharing cancelled"))
            }
        }
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        when (code) {
            1 -> requestShare()
            2 -> if (host.canRecord()) setOption("enable-audio", true)
            3 -> if (results.firstOrNull() != PackageManager.PERMISSION_GRANTED) {
                toggle(R.id.boot).isChecked = false
                host.remindAfterBoot = false
            }
        }
        host.reportPermissions()
    }

    override fun onResume() {
        super.onResume()
        host.reportPermissions()
        renderedState = ""
        tick.run()
    }

    override fun onPause() {
        main.removeCallbacks(tick)
        text(R.id.password).text = ""
        renderedState = ""
        super.onPause()
    }

    private val tick = object : Runnable {
        override fun run() {
            render()
            main.postDelayed(this, 1000)
        }
    }

    private fun render() {
        // Avoid redrawing the page (and firing accessibility events) on idle polls.
        val raw = FFI.hostCommand("status")
        val fingerprint = "$raw/${MainService.isReady}/${MainService.isStart}/${InputService.isOpen}/${ManagedStorage.ready(this)}/${host.canRecord()}/${host.isUnattendedApplying()}/${host.rootAvailable}"
        if (renderedState != fingerprint) {
            renderedState = fingerprint
            renderStatus(JSONObject(raw))
        }
        renderClients()
    }

    private fun renderStatus(state: JSONObject) {
        deviceId = state.getString("id")
        text(R.id.deviceId).text = if (deviceId.all(Char::isDigit)) deviceId.reversed().chunked(3).joinToString(" ").reversed() else deviceId
        sharing = MainService.isReady && state.getBoolean("running")
        val online = sharing && state.getBoolean("online")
        val unattended = state.optBoolean("managed") && state.optBoolean("unattended")
        val policy = state.optString("unattendedRevision")
        currentUnattendedPolicy = if (unattended) policy else ""
        if (BuildConfig.DEBUG) {
            android.util.Log.d("HostState", "managedMode=$unattended root=${host.rootAvailable} projection=${MainService.isReady} " +
                "service=$sharing online=$online input=${InputService.isOpen}")
        }
        text(R.id.status).apply {
            text = when {
                !sharing -> label("ID 离线", "ID offline")
                !online -> label("ID 上线中", "Connecting")
                MainService.isStart -> label("正在共享", "Sharing")
                else -> label("等待连接", "Ready")
            }
            setTextColor(Color.parseColor(if (online) "#08796F" else "#51677B"))
        }
        text(R.id.share).apply {
            text = if (sharing) label("停止共享", "Stop sharing") else label("开始共享", "Start sharing")
            setBackgroundResource(if (sharing) R.drawable.host_stop else R.drawable.host_button)
        }
        val waiting = state.optBoolean("managed") && state.optString("revision").isEmpty()
        text(R.id.hint).text = when {
            sharing && !online -> label("正在连接 ID 服务器，请在显示「等待连接」后再连接。", "Connecting to the ID server. Wait for Ready before connecting.")
            sharing && !InputService.isOpen -> label("仅可查看屏幕。要允许远程操作，请开启远程输入。", "View only. Enable Remote input to allow control.")
            sharing -> label("仅向信任的人提供连接信息。停止共享将断开所有连接。", "Only share access with people you trust. Stopping disconnects everyone.")
            waiting -> label("设备配置会自动同步，无需开启共享。", "Configuration syncs automatically. No need to start sharing.")
            else -> label("点击「开始共享」并确认系统授权，ID 上线后才能远程连接。", "Tap Start sharing and approve screen access to bring this ID online.")
        }
        val password = state.optString("password")
        findViewById<View>(R.id.passwordRow).visibility = if (sharing && password.isNotEmpty()) View.VISIBLE else View.GONE
        text(R.id.password).text = if (sharing) password else ""
        text(R.id.profile).setTextColor(Color.parseColor(if (waiting) "#FFDA85" else "#BCD0DB"))
        text(R.id.profile).text = when {
            !state.optBoolean("managed") -> label("本地配置", "Local settings")
            waiting -> label("等待配置", "Waiting for configuration")
            unattended && !sharing && host.isUnattendedApplying() -> label("无人值守 · 正在自动配置", "Unattended · configuring permissions")
            unattended && !sharing && host.rootAvailable -> label("无人值守 · 正在启动共享", "Unattended · starting sharing")
            unattended && !sharing -> label("无人值守 · 等待共享授权", "Unattended · screen consent required")
            unattended && !online -> label("无人值守 · ID 上线中", "Unattended · connecting to ID server")
            unattended && !InputService.isOpen -> label("无人值守 · 仅可查看", "Unattended · view only")
            unattended -> label("无人值守 · 远程输入已就绪", "Unattended · remote input ready")
            else -> label("设备配置已同步", "Configuration synced")
        }
        text(R.id.input).text = if (InputService.isOpen) label("远程输入  ·  已授权", "Remote input  ·  Enabled")
            else label("远程输入  ·  去开启无障碍服务  ›", "Remote input  ·  Open accessibility  ›")
        text(R.id.storage).text = if (ManagedStorage.ready(this)) label("共享存储  ·  已授权", "Shared storage  ·  Enabled")
            else label("共享存储  ·  去授权  ›", "Shared storage  ·  Grant access  ›")
        toggle(R.id.files).isChecked = state.getBoolean("file")
        toggle(R.id.audio).isChecked = host.canRecord() && state.getBoolean("audio")
        toggle(R.id.clipboard).isChecked = state.getBoolean("clipboard")
        val policyAllowsPassword = state.getString("approval") != "click" &&
            state.getString("mode") != "use-temporary-password"
        text(R.id.secure).visibility = if (policyAllowsPassword) View.VISIBLE else View.GONE
        text(R.id.secure).text = if (state.getBoolean("permanent")) label("修改固定密码  ›", "Change permanent password  ›")
            else label("设置固定密码  ›", "Set permanent password  ›")

        if (unattended && policy.isNotEmpty() && host.isUnattendedApplied(policy) &&
            !host.rootAvailable && host.promptedPolicy != policy) {
            host.promptedPolicy = policy
            if (!MainService.isReady && !isFinishing && host.dismissedPolicy != policy) {
                beginSharing()
            }
        }
    }

    private fun passwordDialog() {
        val field = EditText(this).apply {
            hint = label("至少 8 个字符", "At least 8 characters")
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        AlertDialog.Builder(this).setTitle(text(R.id.secure).text).setView(field)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val saved = FFI.hostCommand("password", value = field.text.toString()) == "ok"
                toast(if (saved) label("密码已保存", "Password saved") else label("保存失败，请检查长度和设备策略", "Check password length and device policy"))
                field.text.clear()
            }.setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun renderClients() {
        val next = FFI.hostCommand("clients")
        val received = JSONArray(FFI.hostCommand("messages"))
        if (next == clientState && received.length() == 0) return
        clientState = next
        val list = JSONArray(next)
        val active = (0 until list.length()).map { list.getJSONObject(it) }
            .filterNot { it.optBoolean("disconnected") }
        val ids = active.map { it.getInt("id") }.toSet()
        if (chatId != null && chatId !in ids) chatDialog?.dismiss()
        history.keys.filterNot { it in ids }.forEach { host.service?.cancelNotification(it) }
        history.keys.retainAll(ids)
        for (i in 0 until received.length()) {
            val item = received.getJSONArray(i)
            val id = item.getInt(0)
            if (id in ids) appendMessage(id, item.getString(1))
        }
        text(R.id.clientsTitle).text = label("当前连接", "Connections") + "  ·  " + active.size
        val area = findViewById<LinearLayout>(R.id.clients)
        area.removeAllViews()
        if (active.isEmpty()) {
            area.addView(TextView(this).apply {
                text = label("暂无远程连接", "No remote connections")
                setPadding(0, dp(16), 0, dp(16))
            })
        }
        for (peer in active) {
            val id = peer.getInt("id")
            val file = peer.optBoolean("is_file_transfer")
            val allowed = peer.getBoolean("authorized")
            val peerId = peer.getString("peer_id")
            val type = when {
                file -> label("文件传输", "File transfer")
                peer.optBoolean("is_terminal") -> label("终端", "Terminal")
                peer.optBoolean("is_view_camera") -> label("摄像头", "Camera")
                peer.optString("port_forward").isNotEmpty() -> label("端口转发", "Port forwarding")
                else -> label("屏幕共享", "Screen sharing")
            }
            area.addView(TextView(this).apply {
                text = "$type  ·  $peerId"
                setPadding(0, dp(12), 0, 0)
            })
            val row = LinearLayout(this)
            fun action(title: String, block: () -> Unit) {
                row.addView(Button(this).apply {
                    text = title
                    isAllCaps = false
                    setOnClickListener { block(); render() }
                }, LinearLayout.LayoutParams(0, -2, 1f))
            }
            if (!allowed) {
                action(label("允许", "Allow")) {
                    val service = host.service ?: return@action
                    if (!MainService.isReady || !sharing) return@action
                    FFI.hostCommand("allow", id)
                    service.cancelNotification(id)
                    if (!file && !peer.optBoolean("is_terminal") && !service.startCapture()) {
                        FFI.hostCommand("close", id)
                        toast(label("请重新授权共享", "Screen consent required"))
                    }
                }
            } else if (peer.optBoolean("incoming_voice_call")) {
                action(label("接听", "Answer")) {
                    if (host.canRecord() && toggle(R.id.audio).isChecked) FFI.hostCommand("voice", id, "accept")
                    else toast(label("请先开启音频权限", "Enable audio first"))
                }
                action(label("拒接", "Decline")) { FFI.hostCommand("voice", id, "reject") }
            } else if (peer.optBoolean("in_voice_call")) {
                action(label("挂断", "Hang up")) { FFI.hostCommand("end-voice", id) }
            } else if (!file) {
                action(label("聊天", "Chat") + if (history[id].isNullOrEmpty()) "" else " •") { showChat(id, peerId) }
            }
            action(if (allowed) label("断开", "Disconnect") else label("拒绝", "Deny")) {
                FFI.hostCommand("close", id)
                host.service?.cancelNotification(id)
            }
            area.addView(row)
        }
    }

    private fun dp(size: Int) = (size * resources.displayMetrics.density).toInt()

    private fun appendMessage(id: Int, message: String) {
        val messages = history.getOrPut(id) { ArrayDeque() }
        if (messages.size == 64) messages.removeFirst()
        messages.addLast(message)
        if (id == chatId) conversation?.text = messages.joinToString("\n")
    }

    private fun showChat(id: Int, peer: String) {
        chatId = id
        val messages = TextView(this).apply {
            text = history[id]?.joinToString("\n").orEmpty()
        }
        conversation = messages
        val field = EditText(this).apply { hint = label("输入消息", "Write a message") }
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
            addView(ScrollView(context).apply { addView(messages) }, LinearLayout.LayoutParams(-1, dp(150)))
            addView(field)
        }
        val dialog = AlertDialog.Builder(this).setTitle(peer).setView(layout)
            .setPositiveButton(label("发送", "Send"), null)
            .setNegativeButton(android.R.string.cancel, null).create()
        chatDialog = dialog
        dialog.setOnDismissListener { chatId = null; chatDialog = null; conversation = null }
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val message = field.text.toString().trim()
            if (message.isNotEmpty()) {
                FFI.hostCommand("chat", id, message)
                appendMessage(id, label("我", "Me") + " · " + message)
                field.text.clear()
            }
        }
    }
}

private fun Activity.registerEncoders() {
    val size = getScreenSize(windowManager)
    val w = (size.first + 63) / 64 * 64
    val h = (size.second + 63) / 64 * 64
    val codecs = JSONArray()
    for (codec in MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos) {
        if (!codec.isEncoder) continue
        val hardware = if (Build.VERSION.SDK_INT >= 29) codec.isHardwareAccelerated
            else listOf("OMX.qcom.", "OMX.Exynos.", "OMX.MTK.", "OMX.hisi.", "OMX.Intel.", "OMX.Nvidia.")
                .any { codec.name.startsWith(it, ignoreCase = true) }
        if (!hardware) continue
        for (mime in codec.supportedTypes.filter { it == "video/avc" || it == "video/hevc" }) {
            val caps = codec.getCapabilitiesForType(mime)
            val video = caps.videoCapabilities ?: continue
            val nv12 = COLOR_FormatYUV420SemiPlanar in caps.colorFormats
            val surface = COLOR_FormatSurface in caps.colorFormats
            if (!nv12 && !surface) continue
            if (!video.isSizeSupported(w, h) && !video.isSizeSupported(h, w)) continue
            codecs.put(JSONObject().put("name", codec.name).put("mime_type", mime)
                .put("hw", true).put("is_encoder", true).put("nv12", nv12).put("surface", surface)
                .put("min_width", video.supportedWidths.lower).put("max_width", video.supportedWidths.upper)
                .put("min_height", video.supportedHeights.lower).put("max_height", video.supportedHeights.upper)
                .put("min_bitrate", video.bitrateRange.lower / 1000).put("max_bitrate", video.bitrateRange.upper / 1000))
        }
    }
    FFI.setCodecInfo(JSONObject().put("version", Build.VERSION.SDK_INT).put("w", w).put("h", h).put("codecs", codecs).toString())
}
