package io.github.gcbond.openhc.platform.media

/**
 * 解码器输入缓冲尺寸增长与「SPS 变化是否需要换解码器」的纯判定（从 [VideoDecoder] 抽出的独立职责，便于 JVM 单测）。
 */
internal object VideoSizingPolicy {

    /** 输入缓冲按至少多 1/4 的余量翻倍，上限 [maxCap]。 */
    fun grownInputSize(currentMax: Int, minSize: Int, maxCap: Int, length: Int): Int {
        var size = maxOf(currentMax, minSize)
        val needed = length.toLong() + length / 4L
        while (size.toLong() < needed && size < maxCap) size *= 2
        return size.coerceAtMost(maxCap)
    }

    /**
     * 这些字段变化必须换解码器；levelIdc、VUI 重排缓冲等字段沿用既有行为（不触发换解码器），特征测试固定该口径。
     */
    fun needsNewDecoder(old: H264Sps, new: H264Sps): Boolean =
        old.width != new.width || old.height != new.height ||
            old.codedWidth != new.codedWidth || old.codedHeight != new.codedHeight ||
            old.profileIdc != new.profileIdc || old.chromaFormatIdc != new.chromaFormatIdc ||
            old.bitDepthLuma != new.bitDepthLuma || old.bitDepthChroma != new.bitDepthChroma ||
            old.frameMbsOnly != new.frameMbsOnly || old.maxNumRefFrames != new.maxNumRefFrames
}
