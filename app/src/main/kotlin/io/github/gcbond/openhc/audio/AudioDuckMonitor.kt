package io.github.gcbond.openhc.audio

/**
 * 「导航播报时音乐被压低」的来源观察（纯逻辑，不碰安卓类）：
 * 对比播报前的媒体 PCM 幅度基线、播报期间的原始 PCM 幅度（未乘补偿增益）和车机媒体音轨音量。
 *
 * - 原始 PCM 幅度明显下降、而车机媒体音轨音量仍是 1：支持手机端在发送前压低了音乐（或把音乐静音/暂停）。
 * - 车机媒体音轨音量本身被调低：说明存在车机侧本地压低。
 * - 两者都没变：若实车听感仍变小，更可能是车机系统混音/焦点层在播放器之外压低，或音乐本身自然变小。
 */
internal class AudioDuckMonitor {

    enum class Evidence {
        WARMUP,
        PHONE_DATA_REDUCED,
        LOCAL_VOLUME_CHANGED,
        PHONE_DATA_NORMAL,
        BASELINE_UNCLEAR,
    }

    class Sample(
        val nowMillis: Long,
        val baseline: Float,
        val amplitude: Float,
        val ratio: Float?,
        val trackVolume: Float,
        val compensation: Float,
        val evidence: Evidence,
        val phoneFocusWants: Boolean,
        val navSounding: Boolean,
    )

    sealed class Event {
        class Started(val baseline: Float, val reason: String) : Event()
        class Observed(val sample: Sample) : Event()
        class Ended(
            val durationMillis: Long,
            val baseline: Float,
            val minRatio: Float?,
            val minAmplitude: Float,
            val minTrackVolume: Float,
            val maxTrackVolume: Float,
            val sawPhoneDataReduced: Boolean,
            val sawLocalVolumeChange: Boolean,
        ) : Event()
    }

    private var baselineEma = 0f

    private var episodeOpen = false
    private var episodeStartedAt = 0L
    private var episodeBaseline = 0f
    private var lastActiveAt = 0L
    private var lastSampleAt = 0L
    private var lastReportedEvidence: Evidence? = null

    private var phoneFocusWants = false
    private var navSounding = false

    private var lowSamples = 0
    private var normalSamples = 0
    private var minRatio: Float? = null
    private var minAmplitude = Float.MAX_VALUE
    private var minTrackVolume = 1f
    private var maxTrackVolume = 1f
    private var sawPhoneDataReduced = false
    private var sawLocalVolumeChange = false

    val observing: Boolean get() = episodeOpen
    val phoneFocusActive: Boolean get() = phoneFocusWants
    val navPlayerSounding: Boolean get() = navSounding

    fun onFocusRequest(navOrDuck: Boolean, nowMillis: Long, reason: String): List<Event> {
        if (!navOrDuck) return emptyList()
        phoneFocusWants = true
        if (episodeOpen) lastActiveAt = nowMillis
        return openIfNeeded(nowMillis, reason)
    }

    fun onFocusAbandon(navOrDuck: Boolean, all: Boolean, nowMillis: Long): List<Event> {
        if (!all && !navOrDuck) return emptyList()
        phoneFocusWants = false
        if (episodeOpen) lastActiveAt = nowMillis
        return onTick(nowMillis)
    }

    fun onNavSounding(sounding: Boolean, nowMillis: Long): List<Event> {
        navSounding = sounding
        if (sounding) {
            return openIfNeeded(nowMillis, "导航播放器开始出声").ifEmpty {
                lastActiveAt = nowMillis
                emptyList()
            }
        }
        if (episodeOpen) lastActiveAt = nowMillis
        return onTick(nowMillis)
    }

    fun onMediaRms(nowMillis: Long, amplitude: Float, trackVolume: Float, compensation: Float): List<Event> {
        if (!episodeOpen) {
            if (amplitude > 0f) {
                baselineEma = if (baselineEma == 0f) amplitude else baselineEma * 0.7f + amplitude * 0.3f
            }
            return emptyList()
        }
        val out = ArrayList<Event>(1)
        val ended = closeIfIdle(nowMillis)
        if (ended != null) {
            out += ended
            if (amplitude > 0f) baselineEma = baselineEma * 0.7f + amplitude * 0.3f
            return out
        }
        out += listOfNotNull(observe(nowMillis, amplitude, trackVolume, compensation))
        return out
    }

    fun onTick(nowMillis: Long): List<Event> = listOfNotNull(closeIfIdle(nowMillis))

    fun close(nowMillis: Long): List<Event> = listOfNotNull(closeEpisode(nowMillis))

    private fun openIfNeeded(nowMillis: Long, reason: String): List<Event> {
        if (episodeOpen) return emptyList()
        episodeOpen = true
        episodeStartedAt = nowMillis
        lastActiveAt = nowMillis
        lastSampleAt = 0L
        episodeBaseline = baselineEma
        lastReportedEvidence = null
        lowSamples = 0
        normalSamples = 0
        minRatio = null
        minAmplitude = Float.MAX_VALUE
        minTrackVolume = 1f
        maxTrackVolume = 1f
        sawPhoneDataReduced = false
        sawLocalVolumeChange = false
        return listOf(Event.Started(episodeBaseline, reason))
    }

    private fun closeIfIdle(nowMillis: Long): Event.Ended? {
        if (!episodeOpen || phoneFocusWants || navSounding) return null
        if (nowMillis - lastActiveAt <= CLOSE_HOLD_MILLIS) return null
        return closeEpisode(nowMillis)
    }

    private fun closeEpisode(nowMillis: Long): Event.Ended? {
        if (!episodeOpen) return null
        episodeOpen = false
        phoneFocusWants = false
        return Event.Ended(
            durationMillis = nowMillis - episodeStartedAt,
            baseline = episodeBaseline,
            minRatio = minRatio,
            minAmplitude = if (minAmplitude == Float.MAX_VALUE) 0f else minAmplitude,
            minTrackVolume = minTrackVolume,
            maxTrackVolume = maxTrackVolume,
            sawPhoneDataReduced = sawPhoneDataReduced,
            sawLocalVolumeChange = sawLocalVolumeChange,
        )
    }

    private fun observe(nowMillis: Long, amplitude: Float, trackVolume: Float, compensation: Float): Event.Observed? {
        val baselineUsable = episodeBaseline >= BASELINE_NOISE_FLOOR
        val ratio = if (baselineUsable) amplitude / episodeBaseline else null
        if (ratio != null) {
            minRatio = minRatio?.let { minOf(it, ratio) } ?: ratio
        }
        minAmplitude = minOf(minAmplitude, amplitude)
        minTrackVolume = minOf(minTrackVolume, trackVolume)
        maxTrackVolume = maxOf(maxTrackVolume, trackVolume)
        if (trackVolume < LOCAL_VOLUME_CHANGED) sawLocalVolumeChange = true

        if (ratio == null) {
            lowSamples = 0
            normalSamples = 0
        } else if (ratio <= DUCK_RATIO) {
            lowSamples++
            normalSamples = 0
        } else if (ratio >= NORMAL_RATIO) {
            normalSamples++
            lowSamples = 0
        } else {
            lowSamples = 0
            normalSamples = 0
        }

        val evidence = when {
            trackVolume < LOCAL_VOLUME_CHANGED -> Evidence.LOCAL_VOLUME_CHANGED
            !baselineUsable -> Evidence.BASELINE_UNCLEAR
            lowSamples >= PHONE_CONFIRM_SAMPLES -> Evidence.PHONE_DATA_REDUCED
            normalSamples >= NORMAL_CONFIRM_SAMPLES -> Evidence.PHONE_DATA_NORMAL
            else -> Evidence.WARMUP
        }
        if (evidence == Evidence.PHONE_DATA_REDUCED) sawPhoneDataReduced = true

        val due = lastSampleAt == 0L || nowMillis - lastSampleAt >= SAMPLE_LOG_INTERVAL_MS
        if (!due && evidence == lastReportedEvidence) return null
        lastSampleAt = nowMillis
        lastReportedEvidence = evidence
        return Event.Observed(
            Sample(
                nowMillis = nowMillis,
                baseline = episodeBaseline,
                amplitude = amplitude,
                ratio = ratio,
                trackVolume = trackVolume,
                compensation = compensation,
                evidence = evidence,
                phoneFocusWants = phoneFocusWants,
                navSounding = navSounding,
            ),
        )
    }

    private companion object {
        const val BASELINE_NOISE_FLOOR = 0.006f
        const val DUCK_RATIO = 0.7f
        const val NORMAL_RATIO = 0.85f
        const val LOCAL_VOLUME_CHANGED = 0.99f
        const val PHONE_CONFIRM_SAMPLES = 2
        const val NORMAL_CONFIRM_SAMPLES = 3
        const val SAMPLE_LOG_INTERVAL_MS = 1_000L
        const val CLOSE_HOLD_MILLIS = 2_000L
    }
}
