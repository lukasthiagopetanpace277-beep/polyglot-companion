package dev.polyglot.companion

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import org.json.JSONObject
import android.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** User-started, visible, authenticated queue agent with a strict command allowlist. */
class AndroidCommandAgent : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private val inFlight = AtomicBoolean(false)
    @Volatile private var stopping = false

    private val poll = object : Runnable {
        override fun run() {
            if (stopping || !inFlight.compareAndSet(false, true)) return
            thread(name = "companion-poll") {
                try {
                    val response = SecurePairingClient(this@AndroidCommandAgent).signedPost("/v1/device/poll")
                    if (!response.isNull("commandId") && !response.isNull("command")) {
                        val id = response.getString("commandId")
                        val command = response.getString("command")
                        val args = response.optJSONObject("args") ?: JSONObject()
                        val result = executeAllowed(command, args)
                        SecurePairingClient(this@AndroidCommandAgent).signedPost(
                            "/v1/device/result",
                            JSONObject().put("commandId", id).put("ok", result.first).put("result", result.second)
                        )
                        if (command == "stop") handler.post { stopAgent() }
                    }
                } catch (_: Exception) {
                    // Transient network failures are retried; no credential or payload is logged.
                } finally {
                    inFlight.set(false)
                    if (!stopping) handler.postDelayed(poll, POLL_MS)
                }
            }
        }
    }


    override fun onCreate() {
        super.onCreate()
        startForeground(NOTIFICATION_ID, notification())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopAgent(); return START_NOT_STICKY }
        if (CredentialVaultAccess.hasCredential(this)) handler.post(poll) else stopAgent()
        return START_NOT_STICKY
    }

    private fun executeAllowed(command: String, args: JSONObject): Pair<Boolean, JSONObject> {
        return try {
            when (command) {
                "status" -> {
                    require(args.length() == 0)
                    true to JSONObject()
                        .put("apiLevel", Build.VERSION.SDK_INT)
                        .put("paired", true)
                        .put("captureActive", CaptureService.isActive)
                        .put("accessibilityEnabled", isAccessibilityEnabled())
                        .put("accessibilityConnected", CompanionAccessibilityService.isConnected())
                        .put("remoteActionsArmed", RemoteActionGate.isArmed(this))
                }
                "capture" -> {
                    require(args.length() == 0)
                    val frame = CaptureService.captureJpeg(this)
                        ?: error(if (CaptureService.isActive) "frame_unavailable" else "media_projection_not_authorized")
                    require(frame.size <= CaptureService.MAX_FRAME_BYTES)
                    true to JSONObject().put("mimeType", "image/jpeg").put("encoding", "base64")
                        .put("image", Base64.encodeToString(frame, Base64.NO_WRAP))
                }
                "tap" -> {
                    requireOnly(args, setOf("x", "y"))
                    val x = args.getInt("x"); val y = args.getInt("y")
                    require(x >= 0 && y >= 0)
                    require(RemoteActionGate.isArmed(this)) { "remote_actions_not_armed_locally" }
                    require(CompanionAccessibilityService.tapNow(this, x, y)) { "tap_not_performed_or_accessibility_unavailable" }
                    true to JSONObject().put("performed", true)
                }
                "swipe" -> {
                    requireOnly(args, setOf("x1", "y1", "x2", "y2", "durationMs"))
                    require(RemoteActionGate.isArmed(this)) { "remote_actions_not_armed_locally" }
                    val ok = CompanionAccessibilityService.swipeNow(this, args.getInt("x1"), args.getInt("y1"),
                        args.getInt("x2"), args.getInt("y2"), args.getLong("durationMs"))
                    require(ok) { "swipe_not_performed_or_accessibility_unavailable" }
                    true to JSONObject().put("performed", true)
                }
                "input_text" -> {
                    requireOnly(args, setOf("text"))
                    require(RemoteActionGate.isArmed(this)) { "remote_actions_not_armed_locally" }
                    val value = args.getString("text")
                    require(value.length in 1..500) { "text_length_invalid" }
                    require(CompanionAccessibilityService.inputNow(this, value)) { "text_not_entered_or_field_not_allowed" }
                    true to JSONObject().put("performed", true).put("characters", value.length)
                }
                "stop" -> {
                    require(args.length() == 0)
                    RemoteActionGate.setArmed(this, false)
                    startService(Intent(this, CaptureService::class.java).setAction(CaptureService.ACTION_STOP))
                    true to JSONObject().put("stopped", true)
                }
                else -> false to JSONObject().put("error", "command_not_allowed")
            }
        } catch (e: Exception) {
            false to JSONObject().put("error", e.message?.take(120) ?: "command_rejected")
        }
    }

    private fun requireOnly(args: JSONObject, allowed: Set<String>) {
        val keys = args.keys()
        while (keys.hasNext()) require(keys.next() in allowed) { "unexpected_argument" }
        require(args.length() == allowed.size) { "missing_argument" }
    }

    private fun isAccessibilityEnabled(): Boolean {
        val manager = getSystemService(ACCESSIBILITY_SERVICE) as AccessibilityManager
        val expected = ComponentName(this, CompanionAccessibilityService::class.java)
        return manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            .any { it.resolveInfo.serviceInfo.let { info -> ComponentName(info.packageName, info.name) == expected } }
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel(CHANNEL, "Conexão do Companion", NotificationManager.IMPORTANCE_LOW))
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else Notification.Builder(this)
        return b.setContentTitle("Polyglot Companion conectado")
            .setContentText("Agente autenticado ativo. Use Parar no aplicativo para desconectar.")
            .setSmallIcon(android.R.drawable.stat_sys_upload).setOngoing(true).build()
    }

    private fun stopAgent() {
        stopping = true
        handler.removeCallbacksAndMessages(null)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() { stopping = true; handler.removeCallbacksAndMessages(null); super.onDestroy() }
    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_START = "dev.polyglot.companion.START_AGENT"
        const val ACTION_STOP = "dev.polyglot.companion.STOP_AGENT"
        private const val CHANNEL = "polyglot_agent"
        private const val NOTIFICATION_ID = 702
        private const val POLL_MS = 5_000L
    }
}

/** Narrow internal check; CredentialVault itself remains private to its source file. */
private object CredentialVaultAccess {
    fun hasCredential(context: android.content.Context): Boolean =
        context.getSharedPreferences("secure_pairing", 0).contains("data") &&
            context.getSharedPreferences("secure_pairing", 0).contains("iv")
}
