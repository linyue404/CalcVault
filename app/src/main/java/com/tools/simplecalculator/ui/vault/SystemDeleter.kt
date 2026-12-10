package com.tools.simplecalculator.ui.vault

import android.app.Activity
import android.app.RecoverableSecurityException
import android.content.Context
import android.content.IntentSender
import android.net.Uri
import android.os.Build
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import com.tools.simplecalculator.data.DeleteOutcome
import com.tools.simplecalculator.data.MediaDeleter
import com.tools.simplecalculator.data.MediaUriResolver
import com.tools.simplecalculator.data.OriginalDeleter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 真正的"删原图"实现。
 *
 * 接线（Activity 里，必须在 onCreate 中注册，不能塞进点击回调）：
 *
 *   private val launcher = registerForActivityResult(
 *       ActivityResultContracts.StartIntentSenderForResult()
 *   ) { r -> deleter.onResult(r.resultCode) }
 *
 *   deleter = SystemDeleter(this, launcher)
 *
 * 三个平台分支：
 *   API ≥ 30：MediaStore.createDeleteRequest() 一个批量确认框，系统代删（永久删除，不是回收站）
 *   API = 29：逐条删，遇到 RecoverableSecurityException 用它的 IntentSender 申请授权，授权后必须重试
 *   API ≤ 28：有 WRITE_EXTERNAL_STORAGE，直接 ContentResolver.delete()
 *
 * 删完一定回查（stillExists），因为某些 ROM 的"删除"只是把 IS_TRASHED 置 1，行还在。
 */
class SystemDeleter(
    private val context: Context,
    private val launcher: ActivityResultLauncher<IntentSenderRequest>
) : OriginalDeleter {

    private var pending: CompletableDeferred<Boolean>? = null

    override suspend fun delete(uris: List<Uri>): DeleteOutcome {
        if (uris.isEmpty()) return DeleteOutcome(emptyList())

        val resolver = context.contentResolver
        // 挑图 uri → 可删除的 MediaStore uri。换不出来的保留 null，后面单独兜底
        val mapped = uris.map { runCatching { MediaUriResolver.toMediaUri(context, it) }.getOrNull() }
        val targets = mapped.filterNotNull().distinct()

        var bulkHandled = false
        if (targets.isNotEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val sender = runCatching {
                MediaDeleter.buildDeleteRequest(resolver, targets)
            }.getOrNull()
            if (sender != null) {
                // 系统总确认框：用户点"允许"就由系统代删（永久删除，不进回收站）
                bulkHandled = awaitConsent(sender)
            }
        }

        // 逐条兜底：
        //  - API ≤ 29：本来就得一条条删
        //  - 换不出 MediaStore uri 的（云相册、其他 App 的 provider）
        //  - 批量框没成功/被系统拒绝的，再试一次直接删，能删一张是一张
        for (i in uris.indices) {
            val probe = mapped[i]
            if (bulkHandled && probe != null) continue
            val target = probe ?: uris[i]
            when (val r = MediaDeleter.deleteNow(resolver, target)) {
                is MediaDeleter.Immediate.Deleted -> Unit
                is MediaDeleter.Immediate.NeedConsent -> {
                    // 授权只给权限，不代劳删除：必须自己重试一次
                    if (awaitConsent(r.sender)) {
                        runCatching { MediaDeleter.deleteNow(resolver, target) }
                    }
                }
                is MediaDeleter.Immediate.Failed -> Unit
            }
        }

        // 回查：以真实 media uri 为准，绝不相信"delete() 没报错"就等于删掉了
        val leftover = ArrayList<Uri>()
        uris.forEachIndexed { i, original ->
            val probe = mapped[i] ?: original
            if (MediaDeleter.stillExists(resolver, probe)) leftover += original
        }
        return DeleteOutcome(leftover)
    }

    /** Activity 的 ActivityResult 回调里调用 */
    fun onResult(resultCode: Int) {
        pending?.complete(resultCode == Activity.RESULT_OK)
        pending = null
    }

    private suspend fun awaitConsent(sender: IntentSender): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        pending = deferred
        return try {
            // launch() 必须在主线程：这里整个删除流程跑在 Dispatchers.IO 上，
            // 直接调会在部分 ROM 上抛 IllegalStateException（"Calling startActivity() from outside of an Activity context"）
            withContext(Dispatchers.Main) {
                launcher.launch(IntentSenderRequest.Builder(sender).build())
            }
            // 用户把系统弹框挂着不管时不要卡死整个导入流程
            withTimeoutOrNull(120_000) { deferred.await() } ?: false
        } catch (e: Exception) {
            false
        } finally {
            pending = null
        }
    }
}
