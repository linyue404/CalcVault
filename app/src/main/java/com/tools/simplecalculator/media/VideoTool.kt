package com.tools.simplecalculator.media

import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer

/**
 * 视频处理：只做三件必须做的事，全部用平台 API，不引任何三方库。
 *
 *  1. remux()  —— 用 MediaExtractor + MediaMuxer 重新封装。
 *     这一步不是为了转码（不重新编码，画质无损、速度快），而是为了**丢掉容器级元数据**：
 *     MP4 里的 udta / ©xyz（GPS 坐标）/ 拍摄设备型号 / 创建软件，都在容器层，
 *     重封装时不会被带过去。视频的 EXIF 问题比照片更隐蔽 —— 没人会想到视频里带 GPS。
 *
 *  2. meta()   —— 取宽高和时长，用于列表展示。
 *
 *  3. frame()  —— 抽第一帧做缩略图。
 *     缩略图在导入时生成并单独加密存一份，浏览时就不用为了一个 120dp 的格子
 *     去解密整个几百 MB 的视频。
 *
 * 失败一律返回 null / false，由调用方决定"拒收"，绝不静默放行。
 */
object VideoTool {

    data class Meta(val width: Int, val height: Int, val durationMs: Long)

    /** 重封装成干净的 MP4。返回是否成功。 */
    fun remux(input: File, output: File): Boolean {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var started = false
        return try {
            extractor.setDataSource(input.absolutePath)
            val trackCount = extractor.trackCount
            if (trackCount <= 0) return false

            muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            // 重封装会把"拍摄方向"丢掉：竖着拍的视频重新封装后变成横躺的。
            // MediaMuxer 支持把这个提示写回新容器，必须写，否则播放器会转错方向。
            runCatching {
                val r = MediaMetadataRetriever().let { mmr ->
                    try {
                        mmr.setDataSource(input.absolutePath)
                        mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                            ?.toIntOrNull() ?: 0
                    } finally {
                        runCatching { mmr.release() }
                    }
                }
                if (r == 90 || r == 180 || r == 270) muxer.setOrientationHint(r)
            }
            val indexMap = IntArray(trackCount) { -1 }
            var hasVideo = false

            for (i in 0 until trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/")) hasVideo = true
                // 只搬音频和视频轨，字幕/时间码/元数据轨一律不要
                if (!mime.startsWith("video/") && !mime.startsWith("audio/")) continue
                indexMap[i] = muxer.addTrack(format)
            }
            if (!hasVideo) return false

            muxer.start()
            started = true

            val buffer = ByteBuffer.allocateDirect(1 shl 20)   // 1MB 足够覆盖绝大多数关键帧
            val info = MediaCodec.BufferInfo()
            while (true) {
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break
                val srcTrack = extractor.sampleTrackIndex
                val dstTrack = if (srcTrack in indexMap.indices) indexMap[srcTrack] else -1
                if (dstTrack >= 0) {
                    info.offset = 0
                    info.size = size
                    info.presentationTimeUs = extractor.sampleTime
                    info.flags = extractor.sampleFlags
                    muxer.writeSampleData(dstTrack, buffer, info)
                }
                if (!extractor.advance()) break
            }
            true
        } catch (e: Exception) {
            false
        } finally {
            if (started) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { extractor.release() }
        }
    }

    fun meta(file: File): Meta? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            val w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull() ?: 0
            // 旋转 90/270 的视频，元数据里的宽高是"编码尺寸"，展示要按旋转后的来
            val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                ?.toIntOrNull() ?: 0
            val h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull() ?: 0
            val d = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            if (rotation == 90 || rotation == 270) Meta(h, w, d) else Meta(w, h, d)
        } catch (e: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    /** 抽首帧，压成 JPEG 字节。抽不到返回 null（不阻断导入，只是没有缩略图）。 */
    fun frame(file: File, maxDim: Int): ByteArray? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            val raw = retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: return null
            val bmp = scaleDown(raw, maxDim)
            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 82, out)
            if (bmp !== raw) bmp.recycle()
            raw.recycle()
            out.toByteArray()
        } catch (e: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun scaleDown(src: Bitmap, maxDim: Int): Bitmap {
        val longSide = maxOf(src.width, src.height)
        if (longSide <= maxDim) return src
        val ratio = maxDim.toFloat() / longSide
        return Bitmap.createScaledBitmap(
            src,
            (src.width * ratio).toInt().coerceAtLeast(1),
            (src.height * ratio).toInt().coerceAtLeast(1),
            true
        )
    }
}
