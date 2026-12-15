package com.example.tailscaleautoexit

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.MediaStore
import android.view.KeyEvent
import android.webkit.MimeTypeMap
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import java.io.InputStream
import java.net.URI
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class DeviceActions(private val context: Context) {

    data class BatteryTelemetry(
        val levelPercent: Int,
        val isCharging: Boolean,
        val chargeSource: String,
        val temperatureCelsius: Double,
        val voltageMv: Int,
        val health: String
    )

    data class ActionResult(
        val ok: Boolean,
        val statusCode: Int,
        val message: String,
        val extra: Map<String, Any?> = emptyMap()
    )

    private val notificationManager = context.getSystemService(NotificationManager::class.java)
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val clipboardManager = context.getSystemService(ClipboardManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val nextNotificationId = AtomicInteger(3000)

    private var mediaPlayer: MediaPlayer? = null
    private var vibrator: Vibrator? = null
    private var stopRingRunnable: Runnable? = null

    @Volatile
    var isRinging: Boolean = false
        private set

    init {
        createChannels()
    }

    private fun createChannels() {
        val channels = listOf(
            NotificationChannel(
                CHANNEL_RING,
                "Find Phone Alarm",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Alert shown while Find Phone alarm is ringing"
            },
            NotificationChannel(
                CHANNEL_CHARGE_ALERT,
                "Charge Target Alerts",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Notifies when battery reaches your target charge level"
            },
            NotificationChannel(
                CHANNEL_FILE_DROP,
                "Tailscale File Drop",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Notifies when files are dropped into Downloads via the web panel"
            },
            NotificationChannel(
                CHANNEL_PUSHED,
                "Pushed Notes & Links",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Notifications and links sent from the Tailscale web panel"
            }
        )
        for (channel in channels) {
            notificationManager.createNotificationChannel(channel)
        }
    }

    fun readBatteryTelemetry(stickyIntent: Intent? = null): BatteryTelemetry {
        val intent = stickyIntent ?: context.registerReceiver(
            null,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        )
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val percent = if (level >= 0 && scale > 0) {
            ((level * 100f) / scale).toInt().coerceIn(0, 100)
        } else {
            0
        }

        val plugged = intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val isCharging = plugged == BatteryManager.BATTERY_PLUGGED_AC ||
            plugged == BatteryManager.BATTERY_PLUGGED_USB ||
            plugged == BatteryManager.BATTERY_PLUGGED_WIRELESS ||
            plugged == BatteryManager.BATTERY_PLUGGED_DOCK

        val source = when (plugged) {
            BatteryManager.BATTERY_PLUGGED_AC -> "AC"
            BatteryManager.BATTERY_PLUGGED_USB -> "USB"
            BatteryManager.BATTERY_PLUGGED_WIRELESS -> "Wireless"
            BatteryManager.BATTERY_PLUGGED_DOCK -> "Dock"
            else -> "Battery"
        }

        val tempTenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
        val voltageMv = intent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0
        val healthCode = intent?.getIntExtra(
            BatteryManager.EXTRA_HEALTH,
            BatteryManager.BATTERY_HEALTH_UNKNOWN
        ) ?: BatteryManager.BATTERY_HEALTH_UNKNOWN

        val health = when (healthCode) {
            BatteryManager.BATTERY_HEALTH_GOOD -> "Good"
            BatteryManager.BATTERY_HEALTH_OVERHEAT -> "Overheat"
            BatteryManager.BATTERY_HEALTH_DEAD -> "Dead"
            BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "Over Voltage"
            BatteryManager.BATTERY_HEALTH_COLD -> "Cold"
            else -> "Unknown"
        }

        return BatteryTelemetry(
            levelPercent = percent,
            isCharging = isCharging,
            chargeSource = source,
            temperatureCelsius = tempTenths / 10.0,
            voltageMv = voltageMv,
            health = health
        )
    }

    @Synchronized
    fun startRinging(durationSeconds: Int = 15, onAutoStop: () -> Unit = {}): ActionResult {
        stopRingingInternal()
        val clampedSeconds = durationSeconds.coerceIn(3, 60)

        var audioStarted = false
        val alarmUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)

        if (alarmUri != null) {
            try {
                val player = MediaPlayer().apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ALARM)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    setDataSource(context, alarmUri)
                    isLooping = true
                    prepare()
                    start()
                }
                mediaPlayer = player
                audioStarted = true
            } catch (_: Exception) {
                mediaPlayer = null
            }
        }

        val activeVibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vm = context.getSystemService(VibratorManager::class.java)
            vm?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Vibrator::class.java)
        }
        vibrator = activeVibrator
        try {
            activeVibrator?.vibrate(
                VibrationEffect.createWaveform(longArrayOf(0, 500, 300), 0)
            )
        } catch (_: Exception) {
        }

        isRinging = true
        postRingingNotification(clampedSeconds)

        val autoStop = Runnable {
            stopRinging()
            onAutoStop()
        }
        stopRingRunnable = autoStop
        mainHandler.postDelayed(autoStop, clampedSeconds * 1000L)

        val detail = if (audioStarted) {
            "Ringing alarm and vibrating for ${clampedSeconds}s"
        } else {
            "Vibrating for ${clampedSeconds}s (no default alarm audio available)"
        }
        return ActionResult(
            ok = true,
            statusCode = 200,
            message = detail,
            extra = mapOf("ringing" to true, "durationSeconds" to clampedSeconds)
        )
    }

    @Synchronized
    fun stopRinging(): ActionResult {
        val wasRinging = isRinging
        stopRingingInternal()
        return ActionResult(
            ok = true,
            statusCode = 200,
            message = if (wasRinging) "Stopped Find Phone alarm" else "Alarm was not ringing",
            extra = mapOf("ringing" to false)
        )
    }

    private fun stopRingingInternal() {
        stopRingRunnable?.let { mainHandler.removeCallbacks(it) }
        stopRingRunnable = null

        try {
            mediaPlayer?.stop()
        } catch (_: Exception) {
        }
        try {
            mediaPlayer?.release()
        } catch (_: Exception) {
        }
        mediaPlayer = null

        try {
            vibrator?.cancel()
        } catch (_: Exception) {
        }
        vibrator = null
        isRinging = false
        notificationManager.cancel(NOTIFICATION_ID_RING)
    }

    private fun postRingingNotification(durationSeconds: Int) {
        val stopIntent = Intent(context, MonitorService::class.java).apply {
            action = MonitorService.ACTION_STOP_RING
        }
        val stopPendingIntent = PendingIntent.getForegroundService(
            context,
            NOTIFICATION_ID_RING,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val openAppIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_RING)
            .setContentTitle("Find Phone Alarm Active")
            .setContentText("Triggered from Tailscale panel (${durationSeconds}s)")
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setContentIntent(openAppIntent)
            .addAction(0, "Stop Ringing", stopPendingIntent)
            .setOngoing(true)
            .build()

        notificationManager.notify(NOTIFICATION_ID_RING, notification)
    }

    fun setClipboard(text: String): ActionResult {
        if (text.length > MAX_CLIPBOARD_CHARS) {
            return ActionResult(
                ok = false,
                statusCode = 400,
                message = "Clipboard text exceeds $MAX_CLIPBOARD_CHARS characters"
            )
        }
        if (clipboardManager == null) {
            return ActionResult(ok = false, statusCode = 500, message = "ClipboardManager unavailable")
        }

        val latch = CountDownLatch(1)
        var error: Exception? = null
        mainHandler.post {
            try {
                clipboardManager.setPrimaryClip(ClipData.newPlainText("Tailscale Panel", text))
            } catch (e: Exception) {
                error = e
            } finally {
                latch.countDown()
            }
        }

        val completed = latch.await(2, TimeUnit.SECONDS)
        if (!completed) {
            return ActionResult(ok = false, statusCode = 504, message = "Timed out writing clipboard")
        }
        error?.let {
            return ActionResult(
                ok = false,
                statusCode = 500,
                message = "Failed to set clipboard: ${it.message ?: it.javaClass.simpleName}"
            )
        }
        return ActionResult(
            ok = true,
            statusCode = 200,
            message = "Copied ${text.length} chars to phone clipboard"
        )
    }

    fun saveFileToDownloads(
        rawFilename: String?,
        contentType: String?,
        inputStream: InputStream,
        contentLength: Long
    ): ActionResult {
        if (contentLength <= 0L) {
            return ActionResult(ok = false, statusCode = 400, message = "Empty file upload")
        }
        if (contentLength > MAX_FILE_DROP_BYTES) {
            return ActionResult(
                ok = false,
                statusCode = 413,
                message = "File exceeds 200 MB limit"
            )
        }

        val safeName = sanitizeFilename(rawFilename)
        val mimeType = resolveMimeType(safeName, contentType)

        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, safeName)
            put(MediaStore.Downloads.MIME_TYPE, mimeType)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }

        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: return ActionResult(
                ok = false,
                statusCode = 500,
                message = "Could not create file in Downloads"
            )

        var bytesWritten = 0L
        try {
            val out = resolver.openOutputStream(uri)
                ?: throw IllegalStateException("ContentResolver returned null OutputStream")
            out.use { output ->
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val read = inputStream.read(buffer)
                    if (read == -1) break
                    output.write(buffer, 0, read)
                    bytesWritten += read
                }
                output.flush()
            }

            if (bytesWritten <= 0L || bytesWritten != contentLength) {
                resolver.delete(uri, null, null)
                return ActionResult(
                    ok = false,
                    statusCode = 400,
                    message = "Upload incomplete ($bytesWritten of $contentLength bytes)"
                )
            }

            val doneValues = ContentValues().apply {
                put(MediaStore.Downloads.IS_PENDING, 0)
            }
            resolver.update(uri, doneValues, null, null)
        } catch (e: Exception) {
            try {
                resolver.delete(uri, null, null)
            } catch (_: Exception) {
            }
            return ActionResult(
                ok = false,
                statusCode = 500,
                message = "Failed saving file: ${e.message ?: e.javaClass.simpleName}"
            )
        }

        postFileDropNotification(safeName, mimeType, uri, bytesWritten)
        return ActionResult(
            ok = true,
            statusCode = 200,
            message = "Saved $safeName ($bytesWritten bytes) to Downloads",
            extra = mapOf(
                "filename" to safeName,
                "bytes" to bytesWritten,
                "mimeType" to mimeType
            )
        )
    }

    private fun resolveMimeType(filename: String, rawContentType: String?): String {
        val cleaned = rawContentType?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
        if (!cleaned.isNullOrEmpty() &&
            cleaned != "application/octet-stream" &&
            cleaned.contains('/')
        ) {
            return cleaned
        }
        val ext = filename.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (ext.isNotEmpty()) {
            val guessed = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            if (!guessed.isNullOrBlank()) return guessed
        }
        return "application/octet-stream"
    }

    private fun postFileDropNotification(
        filename: String,
        mimeType: String,
        uri: Uri,
        bytes: Long
    ) {
        val id = nextNotificationId.incrementAndGet()
        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mimeType)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            id,
            viewIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val sizeLabel = formatBytes(bytes)
        val notification = NotificationCompat.Builder(context, CHANNEL_FILE_DROP)
            .setContentTitle("File received in Downloads")
            .setContentText("$filename ($sizeLabel)")
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()

        notificationManager.notify(id, notification)
    }

    fun postPushNotification(title: String, message: String, rawUrl: String?): ActionResult {
        val cleanTitle = title.trim()
        val cleanMessage = message.trim()
        if (cleanTitle.isEmpty() && cleanMessage.isEmpty()) {
            return ActionResult(
                ok = false,
                statusCode = 400,
                message = "Provide a title or message"
            )
        }

        val validUrl = if (!rawUrl.isNullOrBlank()) {
            validateHttpUrl(rawUrl)
                ?: return ActionResult(
                    ok = false,
                    statusCode = 400,
                    message = "Invalid URL: only http:// and https:// URLs are allowed"
                )
        } else {
            null
        }

        val tapIntent = if (validUrl != null) {
            Intent(Intent.ACTION_VIEW, Uri.parse(validUrl))
        } else {
            Intent(context, MainActivity::class.java)
        }

        val id = nextNotificationId.incrementAndGet()
        val pendingIntent = PendingIntent.getActivity(
            context,
            id,
            tapIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val displayTitle = cleanTitle.ifEmpty { "Tailscale Panel Note" }
        val displayBody = when {
            cleanMessage.isNotEmpty() && validUrl != null -> "$cleanMessage\n$validUrl"
            cleanMessage.isNotEmpty() -> cleanMessage
            else -> validUrl ?: ""
        }

        val notification = NotificationCompat.Builder(context, CHANNEL_PUSHED)
            .setContentTitle(displayTitle)
            .setContentText(displayBody)
            .setStyle(NotificationCompat.BigTextStyle().bigText(displayBody))
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()

        notificationManager.notify(id, notification)
        return ActionResult(
            ok = true,
            statusCode = 200,
            message = if (validUrl != null) "Sent link notification" else "Sent notification"
        )
    }

    fun postChargeTargetAlert(currentPercent: Int, targetPercent: Int) {
        val openAppIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_CHARGE_ALERT)
            .setContentTitle("Battery reached $currentPercent%")
            .setContentText("Target charge alert ($targetPercent%) triggered. You can unplug your charger.")
            .setSmallIcon(android.R.drawable.ic_lock_idle_charging)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(openAppIntent)
            .setAutoCancel(true)
            .build()

        notificationManager.notify(NOTIFICATION_ID_CHARGE_ALERT, notification)
    }

    fun getVolumeState(): JSONObject {
        val result = JSONObject()
        if (audioManager == null) return result
        for ((name, stream) in STREAM_MAP) {
            val current = audioManager.getStreamVolume(stream)
            val min = audioManager.getStreamMinVolume(stream)
            val max = audioManager.getStreamMaxVolume(stream)
            val muted = audioManager.isStreamMute(stream)
            result.put(
                name,
                JSONObject()
                    .put("current", current)
                    .put("min", min)
                    .put("max", max)
                    .put("muted", muted)
            )
        }
        return result
    }

    fun adjustVolume(
        streamName: String,
        value: Int?,
        delta: Int?,
        mute: Boolean?
    ): ActionResult {
        val stream = STREAM_MAP[streamName.trim().lowercase(Locale.ROOT)]
            ?: return ActionResult(
                ok = false,
                statusCode = 400,
                message = "Unknown stream '$streamName'. Expected music, ring, alarm, or notification."
            )

        if (audioManager == null) {
            return ActionResult(ok = false, statusCode = 500, message = "AudioManager unavailable")
        }

        return try {
            val min = audioManager.getStreamMinVolume(stream)
            val max = audioManager.getStreamMaxVolume(stream)
            if (mute != null) {
                val dir = if (mute) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE
                audioManager.adjustStreamVolume(stream, dir, 0)
            }
            if (value != null) {
                audioManager.setStreamVolume(stream, value.coerceIn(min, max), 0)
            } else if (delta != null) {
                val cur = audioManager.getStreamVolume(stream)
                audioManager.setStreamVolume(stream, (cur + delta).coerceIn(min, max), 0)
            }

            ActionResult(
                ok = true,
                statusCode = 200,
                message = "Updated $streamName volume",
                extra = mapOf("volume" to getVolumeState())
            )
        } catch (_: SecurityException) {
            ActionResult(
                ok = false,
                statusCode = 403,
                message = "Permission denied by Do Not Disturb policy. Grant DND Access in app settings."
            )
        }
    }

    fun dispatchMediaCommand(command: String): ActionResult {
        val keyCode = when (command.trim().lowercase(Locale.ROOT)) {
            "play_pause" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            "stop" -> KeyEvent.KEYCODE_MEDIA_STOP
            else -> return ActionResult(
                ok = false,
                statusCode = 400,
                message = "Unknown media command '$command'"
            )
        }

        if (audioManager == null) {
            return ActionResult(ok = false, statusCode = 500, message = "AudioManager unavailable")
        }

        audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        return ActionResult(ok = true, statusCode = 200, message = "Sent media key: $command")
    }

    fun getRingerModeString(): String {
        return when (audioManager?.ringerMode) {
            AudioManager.RINGER_MODE_NORMAL -> "normal"
            AudioManager.RINGER_MODE_VIBRATE -> "vibrate"
            AudioManager.RINGER_MODE_SILENT -> "silent"
            else -> "unknown"
        }
    }

    fun isDndPolicyAccessGranted(): Boolean {
        return notificationManager.isNotificationPolicyAccessGranted
    }

    fun setRingerMode(mode: String): ActionResult {
        if (audioManager == null) {
            return ActionResult(ok = false, statusCode = 500, message = "AudioManager unavailable")
        }
        val target = when (mode.trim().lowercase(Locale.ROOT)) {
            "normal" -> AudioManager.RINGER_MODE_NORMAL
            "vibrate" -> AudioManager.RINGER_MODE_VIBRATE
            "silent" -> AudioManager.RINGER_MODE_SILENT
            else -> return ActionResult(
                ok = false,
                statusCode = 400,
                message = "Invalid ringer mode '$mode'. Use normal, vibrate, or silent."
            )
        }

        if (target == AudioManager.RINGER_MODE_SILENT && !isDndPolicyAccessGranted()) {
            return ActionResult(
                ok = false,
                statusCode = 403,
                message = "DND Access required for Silent mode. Grant it in GrapheneOS via the app's 'DND Access' button."
            )
        }

        return try {
            audioManager.ringerMode = target
            ActionResult(
                ok = true,
                statusCode = 200,
                message = "Ringer mode set to ${getRingerModeString()}",
                extra = mapOf("ringerMode" to getRingerModeString())
            )
        } catch (_: SecurityException) {
            ActionResult(
                ok = false,
                statusCode = 403,
                message = "DND Access required to change ringer mode. Grant it in GrapheneOS app settings."
            )
        }
    }

    fun release() {
        stopRingingInternal()
    }

    companion object {
        private const val CHANNEL_RING = "find_phone_ring"
        private const val CHANNEL_CHARGE_ALERT = "charge_alert"
        private const val CHANNEL_FILE_DROP = "file_drop"
        private const val CHANNEL_PUSHED = "pushed_notifications"

        private const val NOTIFICATION_ID_RING = 2001
        private const val NOTIFICATION_ID_CHARGE_ALERT = 2002

        const val MAX_CLIPBOARD_CHARS = 65_536
        const val MAX_FILE_DROP_BYTES = 200L * 1024L * 1024L

        private val STREAM_MAP = mapOf(
            "music" to AudioManager.STREAM_MUSIC,
            "ring" to AudioManager.STREAM_RING,
            "alarm" to AudioManager.STREAM_ALARM,
            "notification" to AudioManager.STREAM_NOTIFICATION
        )

        private val UNSAFE_FILENAME_CHARS = setOf(':', '*', '?', '"', '<', '>', '|')

        fun sanitizeFilename(raw: String?, fallbackTimestamp: Long = System.currentTimeMillis()): String {
            var name = raw?.trim().orEmpty()
                .replace('\\', '/')
                .substringAfterLast('/')

            while (name.contains("..")) {
                name = name.replace("..", "")
            }

            val filtered = buildString(name.length) {
                for (ch in name) {
                    val code = ch.code
                    if (code < 32 || code == 127) continue
                    if (ch in UNSAFE_FILENAME_CHARS) {
                        append('_')
                    } else {
                        append(ch)
                    }
                }
            }

            var cleaned = filtered.trimStart('.', ' ', '\t').trim()
            if (cleaned.isEmpty()) {
                return "dropped_file_$fallbackTimestamp.bin"
            }

            if (cleaned.length > 180) {
                val lastDot = cleaned.lastIndexOf('.')
                cleaned = if (lastDot > 0 && cleaned.length - lastDot <= 16) {
                    val ext = cleaned.substring(lastDot)
                    val baseLen = (180 - ext.length).coerceAtLeast(1)
                    cleaned.substring(0, baseLen) + ext
                } else {
                    cleaned.take(180)
                }
            }

            return cleaned
        }

        fun validateHttpUrl(raw: String?): String? {
            val trimmed = raw?.trim().orEmpty()
            if (trimmed.isEmpty()) return null
            return try {
                val uri = URI(trimmed)
                val scheme = uri.scheme?.lowercase(Locale.ROOT)
                if ((scheme == "http" || scheme == "https") &&
                    !uri.isOpaque &&
                    !uri.host.isNullOrBlank()
                ) {
                    trimmed
                } else {
                    null
                }
            } catch (_: Exception) {
                null
            }
        }

        private fun formatBytes(bytes: Long): String {
            return when {
                bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
                bytes >= 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
                else -> "$bytes B"
            }
        }
    }
}
