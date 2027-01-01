// SPDX-License-Identifier: LGPL-3.0-or-later
package app.whisp.playback

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters.AudioOffloadPreferences
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.PlayerMessage
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import app.whisp.data.DlsiteLoginRequired
import app.whisp.system.SystemWhispClock
import app.whisp.system.WhispClock
import java.io.FileNotFoundException
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * DSP audio offload policy: enabled overnight, disabled only when precise AP deadlines or DSP
 * effects exist.
 */
@androidx.annotation.OptIn(UnstableApi::class)
object AudioOffload {
    fun supported(sdkInt: Int): Boolean = sdkInt >= 29

    fun preferences(
        enabled: Boolean = true,
        speedChangeRequired: Boolean = false,
        gaplessRequired: Boolean = false,
    ): AudioOffloadPreferences =
        if (enabled)
            AudioOffloadPreferences.Builder()
                .setAudioOffloadMode(AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_ENABLED)
                .setIsGaplessSupportRequired(gaplessRequired)
                .setIsSpeedChangeSupportRequired(speedChangeRequired)
                .build()
        else AudioOffloadPreferences.DEFAULT

    fun needsPreciseDeadline(
        loopStart: Long,
        loopEnd: Long,
        timerEnd: Long,
        dspEffectsActive: Boolean = false,
    ): Boolean = (loopStart >= 0 && loopEnd > loopStart) || timerEnd > 0 || dspEffectsActive
}

/**
 * Network-resilient retry policy: allows 5 retries with smooth backoff for transient Wi-Fi/cellular
 * handoffs while failing fast on unrecoverable auth/404 errors.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class WhispLoadErrorHandlingPolicy : DefaultLoadErrorHandlingPolicy(5) {
    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        val cause = loadErrorInfo.exception
        val unrecoverable =
            generateSequence<Throwable>(cause) { it.cause }
                .any { err ->
                    err is DlsiteLoginRequired ||
                        err is FileNotFoundException ||
                        (err is HttpDataSource.InvalidResponseCodeException &&
                            err.responseCode in setOf(401, 403, 404, 410))
                }
        if (unrecoverable) return androidx.media3.common.C.TIME_UNSET
        return super.getRetryDelayMsFor(loadErrorInfo)
    }
}

data class PlaybackErrorInfo(
    val message: String,
    val canRetry: Boolean = true,
    val canRefreshSource: Boolean = false,
    val requiresDlsiteLogin: Boolean = false,
)

internal object PlaybackErrorFormatter {
    fun describe(error: PlaybackException, uriScheme: String? = null): PlaybackErrorInfo {
        val chain = generateSequence<Throwable>(error) { it.cause }.toList()
        if (chain.any { it is DlsiteLoginRequired }) {
            return PlaybackErrorInfo(
                message = "DLsite 登录已过期，请在来源页重新登录",
                canRetry = false,
                requiresDlsiteLogin = true,
            )
        }
        val httpError =
            chain.filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()
        if (httpError != null) {
            val code = httpError.responseCode
            val isAsmr = uriScheme == "whisp-asmr"
            return when (code) {
                401,
                403,
                410 ->
                    PlaybackErrorInfo(
                        message =
                            if (isAsmr) "在线音频链接已失效（HTTP $code），可尝试刷新作品地址"
                            else "资源访问被拒绝（HTTP $code），请检查来源凭据",
                        canRetry = true,
                        canRefreshSource = isAsmr,
                    )
                404 ->
                    PlaybackErrorInfo(
                        message = "音频文件不存在（HTTP 404），请重新扫描来源",
                        canRetry = true,
                        canRefreshSource = isAsmr,
                    )
                in 500..599 ->
                    PlaybackErrorInfo(
                        message = "服务器暂时不可用（HTTP $code），请稍后重试",
                        canRetry = true,
                    )
                else ->
                    PlaybackErrorInfo(
                        message = "网络请求失败（HTTP $code），请检查连接后重试",
                        canRetry = true,
                    )
            }
        }
        if (
            error.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED ||
                error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
                error.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED
        ) {
            return PlaybackErrorInfo(
                message = "当前设备不支持此音频或视频编码格式",
                canRetry = false,
            )
        }
        if (
            error.errorCode == PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND ||
                chain.any { it is FileNotFoundException }
        ) {
            return PlaybackErrorInfo(
                message = "音轨文件已移动或删除，请检查文件授权或重新扫描",
                canRetry = true,
            )
        }
        val specificMessage =
            chain.filterIsInstance<IOException>().firstNotNullOfOrNull { io ->
                io.message?.takeIf {
                    it.startsWith("SMB：") || it.startsWith("NFS：") || it.startsWith("DLsite")
                }
            }
        if (specificMessage != null) {
            return PlaybackErrorInfo(message = specificMessage, canRetry = true)
        }
        if (
            error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
                chain.any { it is java.net.SocketTimeoutException }
        ) {
            return PlaybackErrorInfo(message = "连接超时，请检查网络或 NAS 状态后重试", canRetry = true)
        }
        if (error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED) {
            return PlaybackErrorInfo(message = "网络连接中断，请检查网络后点击重试", canRetry = true)
        }
        return PlaybackErrorInfo(message = "播放失败，请检查文件授权或网络连接", canRetry = true)
    }
}

/**
 * Burst-friendly LoadControl with wide hysteresis (25s..180s streaming, 15s..60s local) and a 32
 * MiB memory cap so audio streams fetch in long bursts and let Wi-Fi/cellular radios sleep, while
 * keeping video memory bounded.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal object WhispLoadControl {
    const val STREAMING_MIN_BUFFER_MS = 25_000
    const val STREAMING_MAX_BUFFER_MS = 180_000
    const val STREAMING_PLAYBACK_MS = 1_500
    const val STREAMING_REBUFFER_MS = 2_500
    const val LOCAL_MIN_BUFFER_MS = 15_000
    const val LOCAL_MAX_BUFFER_MS = 60_000
    const val LOCAL_PLAYBACK_MS = 1_000
    const val LOCAL_REBUFFER_MS = 1_500
    const val TARGET_BUFFER_BYTES = 32 * 1024 * 1024

    fun create(): LoadControl =
        DefaultLoadControl.Builder()
            .setBufferDurationsMsForStreaming(
                STREAMING_MIN_BUFFER_MS,
                STREAMING_MAX_BUFFER_MS,
                STREAMING_PLAYBACK_MS,
                STREAMING_REBUFFER_MS,
            )
            .setBufferDurationsMsForLocalPlayback(
                LOCAL_MIN_BUFFER_MS,
                LOCAL_MAX_BUFFER_MS,
                LOCAL_PLAYBACK_MS,
                LOCAL_REBUFFER_MS,
            )
            .setTargetBufferBytes(TARGET_BUFFER_BYTES)
            .setPrioritizeTimeOverSizeThresholdsForStreaming(false)
            .setPrioritizeTimeOverSizeThresholdsForLocalPlayback(true)
            .build()
}

object SleepTimer {
    fun deadlineMs(nowMs: Long, minutes: Int): Long =
        if (minutes <= 0) 0 else nowMs + minutes.coerceAtMost(180) * 60_000L

    fun remainingMinutes(
        deadlineMs: Long,
        nowElapsedMs: Long = SystemClock.elapsedRealtime(),
    ): Int =
        if (deadlineMs > nowElapsedMs)
            kotlin.math.ceil((deadlineMs - nowElapsedMs) / 60_000.0).toInt()
        else 0
}

data class LoopState(val startMs: Long, val endMs: Long) {
    companion object {
        fun validate(
            startMs: Long,
            endMs: Long,
            durationMs: Long?,
            hasTrack: Boolean,
        ): LoopState? {
            if (!hasTrack || startMs < 0) return null
            val clampedEnd = durationMs?.let { endMs.coerceAtMost(it) } ?: endMs
            if (durationMs != null && startMs >= durationMs) return null
            if (clampedEnd - startMs < 500L) return null
            return LoopState(startMs, clampedEnd)
        }
    }
}

data class TimerStartAnchor(
    val trackId: String,
    val positionMs: Long,
    val workId: String = "",
)

internal interface SleepAlarmScheduler {
    fun register(onWake: () -> Unit)

    fun scheduleWake(triggerAtElapsedMs: Long): Boolean

    fun scheduleWake(triggerAtElapsedMs: Long, deadlineMs: Long): Boolean =
        scheduleWake(triggerAtElapsedMs)

    /**
     * Permission-free inexact Doze-safe alarm (`setAndAllowWhileIdle`) used for Stage 1 offload
     * cruise when `SCHEDULE_EXACT_ALARM` is not granted on Android 14+.
     */
    fun scheduleInexactWake(triggerAtElapsedMs: Long, deadlineMs: Long): Boolean = false

    fun cancel()

    fun unregister()
}

internal class AndroidSleepAlarmScheduler(private val context: Context) : SleepAlarmScheduler {
    companion object {
        private const val SLEEP_ALARM_REQUEST_CODE = 1702
        private const val EXTRA_DEADLINE_MS = "deadline_ms"
    }

    private val action = "${context.packageName}.ACTION_SLEEP_TIMER"
    private var receiverRegistered = false
    private var onWakeCallback: (() -> Unit)? = null
    private var expectedDeadlineMs: Long = 0L

    private val receiver =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != action) return
                val expected = expectedDeadlineMs
                val token = intent.getLongExtra(EXTRA_DEADLINE_MS, 0L)
                if (expected <= 0L || token <= 0L || token != expected) return
                onWakeCallback?.invoke()
            }
        }

    override fun register(onWake: () -> Unit) {
        onWakeCallback = onWake
        if (receiverRegistered) return
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(action),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        receiverRegistered = true
    }

    override fun scheduleWake(triggerAtElapsedMs: Long): Boolean =
        scheduleWake(triggerAtElapsedMs, triggerAtElapsedMs.coerceAtLeast(1L))

    @android.annotation.SuppressLint("MissingPermission")
    override fun scheduleWake(triggerAtElapsedMs: Long, deadlineMs: Long): Boolean {
        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return false
        val canExact = Build.VERSION.SDK_INT < 31 || alarmManager.canScheduleExactAlarms()
        if (!canExact) {
            // Inexact alarms can be deferred by 9-15 min in Doze, breaking bedtime fade-out.
            // Fall back to coroutine scheduling and keep AP wakeable during the sleep timer.
            expectedDeadlineMs = 0L
            return false
        }
        val token = deadlineMs.takeIf { it > 0L } ?: triggerAtElapsedMs.coerceAtLeast(1L)
        expectedDeadlineMs = token
        val pi = pendingIntent(token)
        val ok = runCatching {
            alarmManager.setExactAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                triggerAtElapsedMs,
                pi,
            )
        }
            .isSuccess
        if (!ok) expectedDeadlineMs = 0L
        return ok
    }

    override fun scheduleInexactWake(triggerAtElapsedMs: Long, deadlineMs: Long): Boolean {
        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return false
        val token = deadlineMs.takeIf { it > 0L } ?: triggerAtElapsedMs.coerceAtLeast(1L)
        expectedDeadlineMs = token
        val pi = pendingIntent(token)
        val ok = runCatching {
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                triggerAtElapsedMs,
                pi,
            )
        }
            .isSuccess
        if (!ok) expectedDeadlineMs = 0L
        return ok
    }

    override fun cancel() {
        expectedDeadlineMs = 0L
        val existing =
            PendingIntent.getBroadcast(
                context,
                SLEEP_ALARM_REQUEST_CODE,
                Intent(action).setPackage(context.packageName),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE,
            )
        if (existing != null) {
            context.getSystemService(AlarmManager::class.java)?.cancel(existing)
            existing.cancel()
        }
    }

    override fun unregister() {
        onWakeCallback = null
        expectedDeadlineMs = 0L
        if (receiverRegistered) {
            try {
                context.unregisterReceiver(receiver)
            } catch (_: Exception) {}
            receiverRegistered = false
        }
    }

    private fun pendingIntent(deadlineMs: Long): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            SLEEP_ALARM_REQUEST_CODE,
            Intent(action).setPackage(context.packageName).putExtra(EXTRA_DEADLINE_MS, deadlineMs),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
}

/**
 * AlarmManager-backed sleep timer with coroutine fallback, perceptual quadratic fade-out curve,
 * deferred volume restoration (preventing post-pause burst and honoring latest volume gain), and
 * persisted sleep-start anchor.
 */
internal class SleepTimerController(
    private val context: Context?,
    private val scope: CoroutineScope,
    private val onExpired: () -> Unit,
    private val onChanged: () -> Unit,
    private val getVolume: () -> Float = { 1f },
    private val setVolume: (Float) -> Unit = {},
    private val captureStartAnchor: () -> TimerStartAnchor? = { null },
    initialStartAnchor: TimerStartAnchor? = null,
    private val onStartAnchorChanged: (TimerStartAnchor?) -> Unit = {},
    private val getBaseVolume: () -> Float = getVolume,
    private val onFadeStarting: () -> Unit = {},
    private val clock: WhispClock = SystemWhispClock,
    private val alarmScheduler: SleepAlarmScheduler? = context?.let(::AndroidSleepAlarmScheduler),
) {
    companion object {
        private const val DOZE_WAKE_MARGIN_MS = 3_000L
        // Safely exceeds Android Doze's ~9-minute deferral ceiling for setAndAllowWhileIdle so
        // Stage 1 keeps hardware Audio Offload active for 80–90% of long sleep timers on Android
        // 14+ without SCHEDULE_EXACT_ALARM, then hands off to precision timing before fade-out.
        internal const val INEXACT_DOZE_MARGIN_MS = 12 * 60_000L
        private const val INEXACT_REARM_GUARD_MS = 30_000L

        internal fun canScheduleExactAlarms(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < 31) return true
            val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return false
            return alarmManager.canScheduleExactAlarms()
        }

        internal fun perceptualFadeFactor(linearFraction: Float): Float {
            val clamped = linearFraction.coerceIn(0f, 1f)
            return clamped * clamped
        }
    }

    var fadeDurationMs: Long = 15_000L

    var deadlineMs: Long = 0L
        private set

    var stopAfterTrack: Boolean = false
        private set

    var handledByAlarm: Boolean = false
        private set

    internal var inexactCruiseActive: Boolean = false
        private set

    var fading: Boolean = false
        private set

    var lastStartAnchor: TimerStartAnchor? = initialStartAnchor
        private set

    private fun updateStartAnchor(next: TimerStartAnchor?) {
        if (lastStartAnchor != next) {
            lastStartAnchor = next
            onStartAnchorChanged(next)
        }
    }

    val handlerDeadlineMs: Long
        get() = if (handledByAlarm && !fading) 0L else deadlineMs

    private var timerJob: Job? = null
    private var fadeJob: Job? = null
    private var fadeWakeLock: PowerManager.WakeLock? = null
    private var fadeExternallyMuted: Boolean = false
    private var fadeHadActiveVolume: Boolean = false
    private var pendingVolumeRestore: Boolean = false

    fun register() {
        alarmScheduler?.register { if (deadlineMs > 0L) onWakeForDeadline() }
    }

    fun clearPendingVolumeRestore() {
        pendingVolumeRestore = false
    }

    fun restorePendingVolumeIfNeeded() {
        if (!pendingVolumeRestore) return
        pendingVolumeRestore = false
        if (!fading) setVolume(getBaseVolume().coerceIn(0f, 1f))
    }

    fun clearStartAnchor() {
        if (lastStartAnchor != null) {
            updateStartAnchor(null)
            onChanged()
        }
    }

    private fun resetSchedule() {
        cancelFade(restoreVolume = true)
        restorePendingVolumeIfNeeded()
        timerJob?.cancel()
        timerJob = null
        cancelAlarm()
        stopAfterTrack = false
    }

    fun setMinutes(minutes: Int) {
        resetSchedule()
        deadlineMs = SleepTimer.deadlineMs(clock.elapsedRealtimeMs(), minutes)
        if (deadlineMs > 0L) {
            updateStartAnchor(captureStartAnchor() ?: lastStartAnchor)
            scheduleCurrentDeadline()
        }
        onChanged()
    }

    fun extendMinutes(deltaMinutes: Int) {
        if (deltaMinutes <= 0) return
        val now = clock.elapsedRealtimeMs()
        val base = if (deadlineMs > now) deadlineMs else now
        resetSchedule()
        if (lastStartAnchor == null) updateStartAnchor(captureStartAnchor())
        deadlineMs = (base + deltaMinutes * 60_000L).coerceAtMost(now + 180 * 60_000L)
        scheduleCurrentDeadline()
        onChanged()
    }

    fun setStopAfterTrack(enabled: Boolean) {
        resetSchedule()
        deadlineMs = 0L
        stopAfterTrack = enabled
        if (enabled) updateStartAnchor(captureStartAnchor() ?: lastStartAnchor)
        onChanged()
    }

    fun consumeStopAfterTrack(): Boolean {
        if (!stopAfterTrack) return false
        stopAfterTrack = false
        onChanged()
        return true
    }

    fun updateFadeDurationMs(ms: Long) {
        val clamped = ms.coerceIn(5_000L, 45_000L)
        if (fadeDurationMs == clamped) return
        fadeDurationMs = clamped
        if (deadlineMs > 0L && !fading) {
            timerJob?.cancel()
            timerJob = null
            alarmScheduler?.cancel()
            scheduleCurrentDeadline()
            onChanged()
        }
    }

    fun discardIfExpiredWhilePaused(graceMs: Long = 250L): Boolean {
        val target = deadlineMs
        if (target <= 0L || fading) return false
        if (clock.elapsedRealtimeMs() < target - graceMs) return false
        timerJob?.cancel()
        timerJob = null
        cancelAlarm()
        deadlineMs = 0L
        stopAfterTrack = false
        onChanged()
        return true
    }

    fun hasActiveTimer(): Boolean {
        if (stopAfterTrack) return true
        val target = deadlineMs
        if (target <= 0L) return false
        if (!fading && clock.elapsedRealtimeMs() >= target) {
            discardIfExpiredWhilePaused(graceMs = 0L)
            return false
        }
        return true
    }

    fun reconcileOnResume() {
        val target = deadlineMs
        if (target <= 0L || fading) return
        val now = clock.elapsedRealtimeMs()
        val fadeLead = fadeDurationMs.coerceIn(5_000L, 45_000L)
        val wakeLead = fadeLead + DOZE_WAKE_MARGIN_MS
        if (handledByAlarm) {
            if (target - now <= wakeLead + 2_000L) {
                cancelAlarm()
                onWakeForDeadline()
            } else if (
                inexactCruiseActive &&
                    target - now <= wakeLead + INEXACT_DOZE_MARGIN_MS + INEXACT_REARM_GUARD_MS
            ) {
                cancelAlarm()
                scheduleCurrentDeadline()
                onChanged()
            }
            return
        }
        if (target - now <= wakeLead + 2_000L) {
            timerJob?.cancel()
            timerJob = null
            onWakeForDeadline()
        } else {
            timerJob?.cancel()
            scheduleCurrentDeadline()
        }
    }

    private fun scheduleCurrentDeadline() {
        timerJob?.cancel()
        timerJob = null
        val targetDeadline = deadlineMs
        if (targetDeadline <= 0L) return
        val now = clock.elapsedRealtimeMs()
        val remaining = targetDeadline - now
        val fadeLead = fadeDurationMs.coerceIn(5_000L, 45_000L)
        val wakeLead = fadeLead + DOZE_WAKE_MARGIN_MS
        val wakeAt =
            if (remaining > wakeLead + 2_000L) targetDeadline - wakeLead
            else targetDeadline - fadeLead.coerceAtMost(remaining / 2)
        val exactScheduled = alarmScheduler?.scheduleWake(wakeAt, targetDeadline) == true
        if (exactScheduled) {
            handledByAlarm = true
            inexactCruiseActive = false
            return
        }
        if (remaining > wakeLead + INEXACT_DOZE_MARGIN_MS + INEXACT_REARM_GUARD_MS) {
            val cruiseWakeAt = targetDeadline - wakeLead - INEXACT_DOZE_MARGIN_MS
            if (alarmScheduler?.scheduleInexactWake(cruiseWakeAt, targetDeadline) == true) {
                handledByAlarm = true
                inexactCruiseActive = true
                return
            }
        }
        handledByAlarm = false
        inexactCruiseActive = false
        timerJob = scope.launch {
            val wait = wakeAt - clock.elapsedRealtimeMs()
            if (wait > 0L) delay(wait)
            if (isActive && deadlineMs == targetDeadline) onWakeForDeadline()
        }
    }

    internal fun onWakeForDeadline() {
        val target = deadlineMs
        if (target <= 0L || fading) return
        val now = clock.elapsedRealtimeMs()
        val remaining = target - now
        val fadeLead = fadeDurationMs.coerceIn(5_000L, 45_000L)
        val wakeLead = fadeLead + DOZE_WAKE_MARGIN_MS
        // Guard against stale/early alarm deliveries or Stage 1 -> Stage 2 precision handoff.
        if (remaining > wakeLead + 2_000L) {
            alarmScheduler?.cancel()
            inexactCruiseActive = false
            scheduleCurrentDeadline()
            onChanged()
            return
        }
        if (remaining <= 250L) {
            onFadeStarting()
            fadeExternallyMuted = getVolume().coerceIn(0f, 1f) <= 0.01f
            fadeHadActiveVolume = !fadeExternallyMuted
            expire()
            return
        }
        cancelFade(restoreVolume = true)
        onFadeStarting()
        val initialVolume = getVolume().coerceIn(0f, 1f)
        fadeExternallyMuted = initialVolume <= 0.01f
        fadeHadActiveVolume = !fadeExternallyMuted
        fading = true
        acquireFadeWakeLock(remaining + 2_000L)
        onChanged()
        fadeJob = scope.launch {
            try {
                // If Doze woke early due to safety margin, wait until the fade window starts.
                val preFadeWait = remaining - fadeLead
                if (preFadeWait > 200L) delay(preFadeWait)
                val fadeSpan = (target - clock.elapsedRealtimeMs()).coerceAtLeast(1L).toFloat()
                while (isActive) {
                    val left = target - clock.elapsedRealtimeMs()
                    if (left <= 0L) break
                    if (!fadeExternallyMuted) {
                        val base = getBaseVolume().coerceIn(0f, 1f)
                        val factor = perceptualFadeFactor(left / fadeSpan)
                        setVolume(base * factor)
                    }
                    delay(minOf(150L, left))
                }
                if (isActive && deadlineMs == target) expire()
            } finally {
                if (fadeJob === kotlin.coroutines.coroutineContext[Job]) {
                    fading = false
                    releaseFadeWakeLock()
                }
            }
        }
    }

    private fun acquireFadeWakeLock(timeoutMs: Long) {
        releaseFadeWakeLock()
        val ctx = context ?: return
        val pm = ctx.getSystemService(PowerManager::class.java) ?: return
        try {
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "${ctx.packageName}:sleep-fade")
                .apply {
                    setReferenceCounted(false)
                    acquire(timeoutMs.coerceIn(1_000L, 60_000L))
                }
                .also { fadeWakeLock = it }
        } catch (_: Exception) {}
    }

    private fun releaseFadeWakeLock() {
        val lock = fadeWakeLock
        fadeWakeLock = null
        if (lock != null) {
            try {
                if (lock.isHeld) lock.release()
            } catch (_: Exception) {}
        }
    }

    private fun cancelFade(restoreVolume: Boolean) {
        fadeJob?.cancel()
        fadeJob = null
        fading = false
        releaseFadeWakeLock()
        val shouldRestore = restoreVolume && fadeHadActiveVolume && !fadeExternallyMuted
        fadeHadActiveVolume = false
        fadeExternallyMuted = false
        if (shouldRestore) setVolume(getBaseVolume().coerceIn(0f, 1f))
    }

    private fun expire() {
        val shouldMuteAndRestore = fadeHadActiveVolume && !fadeExternallyMuted
        cancelFade(restoreVolume = false)
        timerJob?.cancel()
        timerJob = null
        cancelAlarm()
        deadlineMs = 0L
        stopAfterTrack = false
        if (shouldMuteAndRestore) setVolume(0f)
        onExpired()
        // Defer volume restoration until AudioTrack fully drains / next playback starts to avoid
        // tail clicks, restoring the LATEST configured gain rather than a stale pre-sleep snapshot.
        if (shouldMuteAndRestore) pendingVolumeRestore = true
        onChanged()
    }

    private fun cancelAlarm() {
        alarmScheduler?.cancel()
        handledByAlarm = false
        inexactCruiseActive = false
    }

    fun release() {
        resetSchedule()
        alarmScheduler?.unregister()
    }
}

internal interface LoopMessageScheduler {
    fun scheduleAt(windowIndex: Int, positionMs: Long, onReached: () -> Unit): () -> Unit
}

@androidx.annotation.OptIn(UnstableApi::class)
internal class ExoLoopMessageScheduler(private val player: ExoPlayer) : LoopMessageScheduler {
    override fun scheduleAt(windowIndex: Int, positionMs: Long, onReached: () -> Unit): () -> Unit {
        val message: PlayerMessage =
            player
                .createMessage { _, _ -> onReached() }
                .setLooper(player.applicationLooper)
                .setPosition(windowIndex, positionMs)
                .setDeleteAfterDelivery(false)
                .send()
        return { message.cancel() }
    }
}

/**
 * ExoPlayer native [PlayerMessage]-driven A-B loop controller. Replaces background polling
 * coroutines while keeping exact EOF handling and automatic-seek progress write suppression.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class AbLoopController(
    private val player: Player,
    private val messageScheduler: LoopMessageScheduler,
    private val onChanged: () -> Unit,
) {
    constructor(
        player: ExoPlayer,
        onChanged: () -> Unit,
    ) : this(player, ExoLoopMessageScheduler(player), onChanged)

    var startMs: Long = -1L
        private set

    var endMs: Long = -1L
        private set

    val active: Boolean
        get() = startMs >= 0L && endMs > startMs

    var suppressAutoProgress: Boolean = false
        private set

    var lastClearedBySeek: LoopState? = null
        private set

    private var cancelEndMessage: (() -> Unit)? = null
    private var scheduledWindowIndex: Int = C.INDEX_UNSET
    private var scheduledWindowUid: Any? = null
    private val timelineWindow = androidx.media3.common.Timeline.Window()
    private var pendingLoopSeekTo: Triple<String?, Int, Long>? = null

    private fun resetTracking() {
        cancelMessage()
        pendingLoopSeekTo = null
        suppressAutoProgress = false
    }

    fun set(start: Long, end: Long) {
        val segment =
            LoopState.validate(
                start,
                end,
                player.duration.takeIf { it > 0 },
                player.currentMediaItem != null,
            )
        resetTracking()
        lastClearedBySeek = null
        startMs = segment?.startMs ?: -1L
        endMs = segment?.endMs ?: -1L
        if (active) {
            scheduleMessage()
            if (player.isPlaying && player.currentPosition >= endMs) seekToLoopStart()
        }
        onChanged()
    }

    fun clear(recordAsSeekClear: Boolean = false) {
        val hadCleared = lastClearedBySeek != null
        if (!active && cancelEndMessage == null) {
            if (!recordAsSeekClear && hadCleared) {
                lastClearedBySeek = null
                onChanged()
            }
            return
        }
        val previous = if (recordAsSeekClear && active) LoopState(startMs, endMs) else null
        resetTracking()
        startMs = -1L
        endMs = -1L
        lastClearedBySeek = previous
        onChanged()
    }

    fun dismissClearedHistory() {
        if (lastClearedBySeek != null) {
            lastClearedBySeek = null
            onChanged()
        }
    }

    fun onTrackTransition() {
        val hadState = active || lastClearedBySeek != null
        resetTracking()
        lastClearedBySeek = null
        startMs = -1L
        endMs = -1L
        if (hadState) onChanged()
    }

    fun onTimelineChanged(reason: Int = Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) {
        if (!active) return
        val currentIdx = player.currentMediaItemIndex
        val currentUid = currentWindowUid(currentIdx)
        if (
            cancelEndMessage == null ||
                currentIdx != scheduledWindowIndex ||
                currentUid != scheduledWindowUid ||
                reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED
        ) {
            cancelMessage()
            scheduleMessage()
        }
    }

    fun onReady() {
        if (!active) return
        val duration = player.duration.takeIf { it > 0 }
        if (duration != null) {
            val validated = LoopState.validate(startMs, endMs, duration, hasTrack = true)
            if (validated == null) {
                clear()
                return
            }
            if (validated.startMs != startMs || validated.endMs != endMs) {
                startMs = validated.startMs
                endMs = validated.endMs
                cancelMessage()
                onChanged()
            }
        }
        if (cancelEndMessage == null) scheduleMessage()
        if (player.isPlaying && player.currentPosition >= endMs) seekToLoopStart()
    }

    fun onEndOfMediaItem(): Boolean {
        if (!active) return false
        seekToLoopStart()
        player.play()
        return true
    }

    fun onPauseRequested() {
        suppressAutoProgress = false
    }

    fun onEvents() {
        if (player.isPlaying && pendingLoopSeekTo == null) suppressAutoProgress = false
    }

    /** Returns true if this discontinuity was triggered by an automatic A-B wrap seek. */
    fun onPositionDiscontinuity(
        oldPosition: Player.PositionInfo,
        newPosition: Player.PositionInfo,
        reason: Int,
    ): Boolean {
        val loopSeek =
            reason == Player.DISCONTINUITY_REASON_SEEK &&
                pendingLoopSeekTo ==
                    Triple(
                        newPosition.mediaItem?.mediaId,
                        newPosition.mediaItemIndex,
                        newPosition.positionMs,
                    )
        pendingLoopSeekTo = null
        if (!loopSeek) suppressAutoProgress = false
        val sameTrack =
            reason != Player.DISCONTINUITY_REASON_REMOVE &&
                oldPosition.mediaItem?.mediaId == newPosition.mediaItem?.mediaId &&
                oldPosition.mediaItemIndex == newPosition.mediaItemIndex
        // Seeking compressed audio/video often snaps backward to the nearest keyframe/frame
        // boundary via SEEK_ADJUSTMENT; keep the active loop intact while playback enters [A, B].
        val keyframeSnapBeforeStart =
            reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT &&
                sameTrack &&
                newPosition.positionMs <= endMs
        if (
            active &&
                !keyframeSnapBeforeStart &&
                (!sameTrack || newPosition.positionMs !in startMs..endMs)
        ) {
            clear(recordAsSeekClear = sameTrack)
        }
        return loopSeek
    }

    fun release() = resetTracking()

    private fun currentWindowUid(index: Int): Any? {
        val timeline = player.currentTimeline
        if (timeline.isEmpty || index < 0 || index >= timeline.windowCount) return null
        return runCatching { timeline.getWindow(index, timelineWindow).uid }.getOrNull()
    }

    private fun scheduleMessage() {
        if (!active || player.currentTimeline.isEmpty) return
        val index = player.currentMediaItemIndex
        if (index < 0 || index >= player.currentTimeline.windowCount) return
        val targetEnd = endMs
        scheduledWindowIndex = index
        scheduledWindowUid = currentWindowUid(index)
        cancelEndMessage = messageScheduler.scheduleAt(index, targetEnd) { onBoundaryReached() }
    }

    private fun onBoundaryReached() {
        if (!active || !player.playWhenReady || pendingLoopSeekTo != null) return
        seekToLoopStart()
    }

    private fun seekToLoopStart() {
        suppressAutoProgress = true
        pendingLoopSeekTo =
            Triple(player.currentMediaItem?.mediaId, player.currentMediaItemIndex, startMs)
        player.seekTo(startMs)
    }

    private fun cancelMessage() {
        cancelEndMessage?.invoke()
        cancelEndMessage = null
        scheduledWindowIndex = C.INDEX_UNSET
        scheduledWindowUid = null
    }
}
