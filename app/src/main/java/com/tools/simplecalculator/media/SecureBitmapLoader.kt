package com.tools.simplecalculator.media

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.tools.simplecalculator.crypto.CvFileReader
import java.io.IOException

/**
 * 内存解密渲染。
 *
 * 数据流：.cvf 文件 → 分块解密流（内存） → BitmapFactory → Bitmap → 交给 ImageView。
 * 全程没有"解密后写到临时文件"这一步，所以磁盘上永远只有密文。
 *
 * 注意：BitmapFactory 不支持 mark/reset，所以这里会 openStream() 两次
 * （第一次只读尺寸，第二次按 inSampleSize 解码）。多解一遍密比 OOM 便宜。
 */
object SecureBitmapLoader {

    fun decode(reader: CvFileReader, maxDim: Int): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        reader.openStream().use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IOException("not an image")

        val opts = BitmapFactory.Options().apply {
            inSampleSize = MetadataStripper.sampleSize(bounds.outWidth, bounds.outHeight, maxDim)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return reader.openStream().use { BitmapFactory.decodeStream(it, null, opts) }
            ?: throw IOException("decode failed")
    }
}
