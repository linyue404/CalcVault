package com.tools.simplecalculator.data

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore

/**
 * 把"用户选中的那个 uri"换成"能拿去删的 MediaStore uri"。
 *
 * 这是整个导入流程里最容易写错、而且错了还"看起来能跑"的地方。真实设备上，
 * 相册挑图返回的 uri 至少有三种，只有第三种能直接删：
 *
 *   1) Photo Picker（Android 13+）
 *      content://media/picker/0/com.android.providers.media.photopicker/media/1000000033
 *   2) 老系统的 ACTION_OPEN_DOCUMENT 兜底（Android 12 及以下，或没有 picker 的 ROM）
 *      content://com.android.providers.media.documents/document/image%3A1234
 *   3) 真正的 MediaStore
 *      content://media/external/images/media/1234
 *
 * 把 1) 或 2) 直接喂给 MediaStore.createDeleteRequest() 会抛 IllegalArgumentException，
 * 结果就是"照片进了保险箱，但相册里那张还在"——最危险的假安全。所以必须换。
 *
 * 换的优先级：
 *   a) 已经是 MediaStore uri → 原样用；
 *   b) API 29+ 调 MediaStore.getMediaUri()（系统专门为这件事提供的 API，1) 2) 都吃）；
 *   c) 手工解析 documents id（"image:1234"）拼成 MediaStore uri；
 *   d) 都不行 → 返回 null，调用方必须当成"删不掉"，绝不假装删掉了。
 */
object MediaUriResolver {

    private const val AUTHORITY_MEDIA = "media"

    /** 已经是 content://media/external/images/media/1234 这种真 MediaStore uri */
    fun isMediaStoreUri(uri: Uri): Boolean {
        if (uri.authority != AUTHORITY_MEDIA) return false
        val seg = uri.pathSegments
        // 排除 picker：content://media/picker/...
        if (seg.firstOrNull() == "picker") return false
        if (seg.size < 4) return false
        return seg[1] == "images" || seg[1] == "video"
    }

    fun isPickerUri(uri: Uri): Boolean = uri.pathSegments.firstOrNull() == "picker"

    /**
     * 换成可删除的 MediaStore uri。
     * 返回 null 表示"换不出来"，调用方必须把它当成删除失败，不能当成功。
     */
    fun toMediaUri(context: Context, uri: Uri): Uri? {
        if (isMediaStoreUri(uri)) return uri

        // b) 系统 API：API 29 起就有，picker uri 和 documents uri 都能换
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { MediaStore.getMediaUri(context, uri) }
                .getOrNull()
                ?.let { mapped -> if (isMediaStoreUri(mapped)) return mapped }
        }

        // c) documents uri 手工解析
        documentsId(uri)?.let { return fromDocumentId(it) }

        return null
    }

    /** content://...documents/document/image%3A1234 → "image:1234" */
    private fun documentsId(uri: Uri): String? = runCatching {
        if (!DocumentsContract.isDocumentUri(null, uri)) return null
        val seg = uri.pathSegments
        if (seg.size >= 2 && seg[0] == "document") Uri.decode(seg[1]) else null
    }.getOrNull()

    /** "image:1234" / "video:5678" → MediaStore uri */
    private fun fromDocumentId(id: String): Uri? {
        val cut = id.indexOf(':')
        if (cut <= 0) return null
        val type = id.substring(0, cut)
        val num = id.substring(cut + 1).toLongOrNull() ?: return null
        val base = when (type) {
            "image" -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            "video" -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            else -> return null
        }
        return ContentUris.withAppendedId(base, num)
    }
}
