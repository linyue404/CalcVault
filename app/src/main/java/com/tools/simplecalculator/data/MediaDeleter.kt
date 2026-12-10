package com.tools.simplecalculator.data

import android.content.ContentResolver
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.provider.BaseColumns
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import android.app.RecoverableSecurityException
import android.content.IntentSender

/**
 * 删除公共相册里的原图。
 *
 * 平台差异（这是本步骤最容易被写成"在 Android 11 上根本不删"的地方）：
 *
 *  API ≤ 28：有 WRITE_EXTERNAL_STORAGE，ContentResolver.delete() 直接生效。
 *  API 29   ：作用域存储生效，删别人的媒体抛 RecoverableSecurityException，
 *             必须用它的 userAction.intentSender 让用户点一次"允许"。
 *  API ≥ 30 ：只能用 MediaStore.createDeleteRequest() 批量申请，系统弹一个总确认框。
 *             注意它是"永久删除"，不是移入回收站；要进回收站才用 createTrashRequest。
 *             ——对隐私场景来说，createTrashRequest 是错的：文件还在系统里躺 30 天。
 *
 * 我们永远不用 createTrashRequest。用户要的是"彻底没有"，不是"挪个地方"。
 */
object MediaDeleter {

    sealed interface Immediate {
        object Deleted : Immediate
        data class NeedConsent(val sender: IntentSender) : Immediate
        object Failed : Immediate
    }

    /** API 30+ 必须走系统批量确认框 */
    fun needsSystemDialog(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    @RequiresApi(Build.VERSION_CODES.R)
    fun buildDeleteRequest(resolver: ContentResolver, uris: List<Uri>): IntentSender =
        MediaStore.createDeleteRequest(resolver, uris).intentSender

    /** 不需要弹框时的直接删除（API ≤ 29，或已经拿到授权的重试） */
    fun deleteNow(resolver: ContentResolver, uri: Uri): Immediate =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) deleteQ(resolver, uri)
        else deleteLegacy(resolver, uri)

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun deleteQ(resolver: ContentResolver, uri: Uri): Immediate = try {
        if (resolver.delete(uri, null, null) > 0) Immediate.Deleted else Immediate.Failed
    } catch (e: RecoverableSecurityException) {
        Immediate.NeedConsent(e.userAction.actionIntent.intentSender)
    } catch (e: SecurityException) {
        Immediate.Failed
    }

    @Suppress("DEPRECATION")
    private fun deleteLegacy(resolver: ContentResolver, uri: Uri): Immediate = try {
        if (resolver.delete(uri, null, null) > 0) Immediate.Deleted else Immediate.Failed
    } catch (e: SecurityException) {
        Immediate.Failed
    }

    /**
     * 删除后回查：这条 uri 在 MediaStore 里是否还活着。
     * 必须查——某些 ROM 的"删除"只是把 IS_TRASHED 置 1，行还在。
     */
    fun stillExists(resolver: ContentResolver, uri: Uri): Boolean = runCatching {
        resolver.query(uri, arrayOf(BaseColumns._ID), null, null, null)?.use { it.count > 0 } ?: false
    }.getOrDefault(false)

    /**
     * 触发媒体库重新扫描。
     * 用途：文件被移动/替换（不是删除）时，让 MediaStore 丢掉旧的尺寸/缩略图缓存。
     * 注意：它清不掉第三方相册 App 自己维护的缓存目录，这是系统外的东西，App 无权访问。
     */
    fun rescan(context: Context, paths: List<String>) {
        if (paths.isEmpty()) return
        runCatching {
            MediaScannerConnection.scanFile(context, paths.toTypedArray(), null, null)
        }
    }
}
