package io.github.gcbond.openhc.audio

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class AudioDuckMonitorTest {

    private fun AudioDuckMonitor.warmBaseline(nowStart: Long = 0L): Long {
        var now = nowStart
        repeat(5) {
            onMediaRms(now, 0.4f, 1f, 1f)
            now += 100L
        }
        return now
    }

    private fun List<AudioDuckMonitor.Event>.observations(): List<AudioDuckMonitor.Event.Observed> =
        filterIsInstance<AudioDuckMonitor.Event.Observed>()

    @Test
    fun phoneDuckIsDetectedFromPcmDropWhileTrackVolumeStaysNormal() {
        val monitor = AudioDuckMonitor()
        val start = monitor.warmBaseline()
        val opened = monitor.onFocusRequest(true, start, "测试焦点")
        assertIs<AudioDuckMonitor.Event.Started>(opened.single())

        val first = monitor.onMediaRms(start + 100, 0.1f, 1f, 1f)
        assertEquals(AudioDuckMonitor.Evidence.WARMUP, first.observations().single().sample.evidence)
        val second = monitor.onMediaRms(start + 200, 0.1f, 1f, 1f)
        val sample = second.observations().single().sample
        assertEquals(AudioDuckMonitor.Evidence.PHONE_DATA_REDUCED, sample.evidence)
        assertEquals(0.25f, sample.ratio)

        monitor.onFocusAbandon(true, false, start + 1_000)
        val ended = monitor.onTick(start + 3_500).filterIsInstance<AudioDuckMonitor.Event.Ended>().single()
        assertTrue(ended.sawPhoneDataReduced)
        assertFalse(ended.sawLocalVolumeChange)
        assertFalse(monitor.observing)
    }

    @Test
    fun localTrackVolumeChangeIsNotReportedAsPhoneDataDuck() {
        val monitor = AudioDuckMonitor()
        val start = monitor.warmBaseline()
        monitor.onFocusRequest(true, start, "测试")
        val observed = monitor.onMediaRms(start + 100, 0.1f, 0.3f, 1f)
        assertEquals(AudioDuckMonitor.Evidence.LOCAL_VOLUME_CHANGED, observed.observations().single().sample.evidence)

        monitor.onFocusAbandon(true, false, start + 500)
        val ended = monitor.onTick(start + 3_000).filterIsInstance<AudioDuckMonitor.Event.Ended>().single()
        assertFalse(ended.sawPhoneDataReduced)
        assertTrue(ended.sawLocalVolumeChange)
        assertEquals(0.3f, ended.minTrackVolume)
    }

    @Test
    fun unchangedMusicDuringNavigationIsReportedAsNoDuck() {
        val monitor = AudioDuckMonitor()
        val start = monitor.warmBaseline()
        monitor.onFocusRequest(true, start, "测试")

        val samples = listOf(0.38f, 0.4f, 0.41f).flatMapIndexed { index, amp ->
            monitor.onMediaRms(start + 100L * (index + 1), amp, 1f, 1f).observations()
        }
        assertEquals(AudioDuckMonitor.Evidence.PHONE_DATA_NORMAL, samples.last().sample.evidence)

        monitor.onFocusAbandon(true, false, start + 500)
        val ended = monitor.onTick(start + 2_600).filterIsInstance<AudioDuckMonitor.Event.Ended>().single()
        assertFalse(ended.sawPhoneDataReduced)
        assertFalse(ended.sawLocalVolumeChange)
    }

    @Test
    fun navigationStreamAudioAloneOpensObservationWithoutFocusMessage() {
        val monitor = AudioDuckMonitor()
        monitor.warmBaseline()
        val opened = monitor.onNavSounding(true, 1_000)
        assertTrue(opened.isNotEmpty() && monitor.observing)

        monitor.onMediaRms(1_100, 0.08f, 1f, 1f)
        val reduced = monitor.onMediaRms(1_200, 0.08f, 1f, 1f)
        assertEquals(AudioDuckMonitor.Evidence.PHONE_DATA_REDUCED, reduced.observations().single().sample.evidence)

        monitor.onNavSounding(false, 2_000)
        assertTrue(monitor.onTick(3_999).isEmpty(), "收尾窗口内还没结束")
        assertTrue(monitor.onTick(4_001).isNotEmpty())
    }

    @Test
    fun nearSilentBaselineIsNotUsedToGuessDuck() {
        val monitor = AudioDuckMonitor()
        monitor.onMediaRms(0, 0.002f, 1f, 1f)
        monitor.onFocusRequest(true, 10, "太轻的基线")
        val observed = monitor.onMediaRms(20, 0.0005f, 1f, 1f).observations().single().sample
        assertEquals(AudioDuckMonitor.Evidence.BASELINE_UNCLEAR, observed.evidence)
        assertEquals(null, observed.ratio)
    }
}
