package io.github.gcbond.openhc.platform.media

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VideoSizingPolicyTest {
    private fun sps(
        width: Int = 1280, height: Int = 720, profile: Int = 100, level: Int = 31, refFrames: Int = 4,
    ) = H264Sps(
        profileIdc = profile, constraintFlags = 0, levelIdc = level, spsId = 0,
        chromaFormatIdc = 1, bitDepthLuma = 8, bitDepthChroma = 8, picOrderCntType = 2,
        maxNumRefFrames = refFrames, frameMbsOnly = true,
        codedWidth = width, codedHeight = height, width = width, height = height,
        maxNumReorderFrames = 2, maxDecFrameBuffering = 4,
    )

    @Test
    fun grownInputSizeStartsAtBaseAndDoublesWithQuarterMarginUpToCap() {
        val min = 512 * 1024
        val cap = 16 * 1024 * 1024
        assertEquals(min, VideoSizingPolicy.grownInputSize(0, min, cap, 100_000))
        assertEquals(4 * 1024 * 1024, VideoSizingPolicy.grownInputSize(2 * 1024 * 1024, min, cap, 3 * 1024 * 1024))
        assertEquals(cap, VideoSizingPolicy.grownInputSize(cap, min, cap, 32 * 1024 * 1024))
        assertEquals(cap, VideoSizingPolicy.grownInputSize(cap, min, cap, Int.MAX_VALUE))
    }

    @Test
    fun needsNewDecoderTriggersOnlyOnConfiguredSpsFields() {
        val base = sps()
        assertFalse(VideoSizingPolicy.needsNewDecoder(base, base.copy()))
        assertTrue(VideoSizingPolicy.needsNewDecoder(base, sps(width = 1920)))
        assertTrue(VideoSizingPolicy.needsNewDecoder(base, base.copy(height = 1080)))
        assertTrue(VideoSizingPolicy.needsNewDecoder(base, base.copy(codedWidth = 1920)))
        assertTrue(VideoSizingPolicy.needsNewDecoder(base, base.copy(codedHeight = 1088)))
        assertTrue(VideoSizingPolicy.needsNewDecoder(base, sps(profile = 77)))
        assertTrue(VideoSizingPolicy.needsNewDecoder(base, base.copy(chromaFormatIdc = 2)))
        assertTrue(VideoSizingPolicy.needsNewDecoder(base, base.copy(bitDepthLuma = 10)))
        assertTrue(VideoSizingPolicy.needsNewDecoder(base, base.copy(bitDepthChroma = 10)))
        assertTrue(VideoSizingPolicy.needsNewDecoder(base, base.copy(frameMbsOnly = false)))
        assertTrue(VideoSizingPolicy.needsNewDecoder(base, sps(refFrames = 8)))

        // 固定现有口径：levelIdc / VUI 缓冲字段变化本身不触发换解码器。
        assertFalse(VideoSizingPolicy.needsNewDecoder(base, sps(level = 40)))
        assertFalse(VideoSizingPolicy.needsNewDecoder(base, base.copy(maxNumReorderFrames = 4, maxDecFrameBuffering = 8)))
    }
}
