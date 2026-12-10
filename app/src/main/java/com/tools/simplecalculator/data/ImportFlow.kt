package com.tools.simplecalculator.data

import android.net.Uri

/**
 * 删除结果。
 *
 * 为什么不是 Boolean：需要知道"哪几张还在"，才能做到逐张决定去留。
 * 如果只返回 true/false，一旦出现"删了 3 张、2 张失败"，
 * 无论整批提交还是整批回滚，都会丢照片：
 *   - 整批提交：2 张原图还在相册，密文也在，用户以为安全了；
 *   - 整批回滚：那 3 张已经被删的原图没了，密文又被撤掉，照片彻底消失。
 */
data class DeleteOutcome(val leftover: List<Uri>) {
    val allDeleted: Boolean get() = leftover.isEmpty()
}

/** 删除原图的抽象：业务逻辑不关心"系统弹框"还是"直接删"，由 UI 层注入具体实现 */
interface OriginalDeleter {
    /** 返回之后必须已经回查过——leftover 里是"确实还在"的原图 */
    suspend fun delete(uris: List<Uri>): DeleteOutcome
}

enum class DeleteStatus { NOT_ATTEMPTED, ALL_DELETED, PARTIAL, DENIED }

data class ImportFailure(
    val uri: Uri,
    val reason: PhotoImporter.Reason,
    /** 第一手异常信息，用于界面上直接告诉用户"卡在哪一步"，最多保留 120 字 */
    val detail: String? = null
)

data class ImportReport(
    val imported: Int,
    val failures: List<ImportFailure>,
    val deleteStatus: DeleteStatus,
    /** 声称删了但回查还在的（某些 ROM 只把 IS_TRASHED 置 1） */
    val leftoverOriginals: List<Uri>
)

/**
 * 批量导入编排。
 *
 * 不变量：**绝不允许"两边都没有"**。
 *   每一张照片，至少存在于一处：相册原处，或保险箱里。
 *
 * v1.0.3 之前这里写反了：原图删不掉就回滚密文，于是"导入成功但删不掉"变成了
 * "一张也没进来 + 提示你手动删原图"——用户照做就等于把照片彻底删了，而保险箱里
 * 什么都没有。这是个能把用户照片搞丢的坑，必须改。
 *
 * 现在的顺序：
 *   1) stage（加密落盘 + 回读校验）——这一段的失败才是"真的没导入"；
 *   2) **全部 commit**：只要密文校验通过就留在保险箱里；
 *   3) 再尽力删原图。删不掉的（系统权限/云相册/ROM 限制）如实上报，
 *      由 UI 明确告诉用户"照片已经在保险箱里了，这几张原图请手动删"。
 *
 * 也就是说：删原图是"收尾"，不是"入场券"。删不掉不影响导入结果。
 */
class ImportFlow(
    private val importer: PhotoImporter,
    private val deleter: OriginalDeleter
) {

    /**
     * @param deleteOriginals 是否尝试删除源文件。
     *   相册导入：true（这正是隐私 App 该做的）。
     *   从文件管理器导入：false —— 用户可能是从 Downloads/QQ 里拿文件，
     *   那些地方的文件不归我们管，删掉属于越权；只提示用户自己去删。
     */
    suspend fun run(
        uris: List<Uri>,
        deleteOriginals: Boolean = true,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }
    ): ImportReport {
        if (uris.isEmpty()) {
            return ImportReport(0, emptyList(), DeleteStatus.NOT_ATTEMPTED, emptyList())
        }

        val staged = ArrayList<PhotoImporter.Stage.Ok>(uris.size)
        val failures = ArrayList<ImportFailure>()

        uris.forEachIndexed { index, uri ->
            // 单张出任何 Throwable 都只算"这张没进来"，不能把整批拖垮
            val outcome = runCatching { importer.stage(uri) }
            when (val r = outcome.getOrNull()) {
                is PhotoImporter.Stage.Ok -> staged += r
                is PhotoImporter.Stage.Fail -> failures += ImportFailure(
                    r.original,
                    r.reason,
                    r.cause?.let { c -> (c.javaClass.simpleName + ": " + (c.message ?: "")).take(120) }
                )
                null -> failures += ImportFailure(
                    uri,
                    if (outcome.exceptionOrNull() is OutOfMemoryError) PhotoImporter.Reason.OUT_OF_MEMORY
                    else PhotoImporter.Reason.UNKNOWN
                )
            }
            onProgress(index + 1, uris.size)
        }

        if (staged.isEmpty()) {
            return ImportReport(0, failures, DeleteStatus.NOT_ATTEMPTED, emptyList())
        }

        val originals = if (deleteOriginals) staged.map { it.original } else emptyList()

        // 删除流程整体异常时，保守地把所有原图都当成"还在"（如实上报，不回滚密文）
        val outcome = if (originals.isEmpty()) {
            DeleteOutcome(emptyList())
        } else {
            runCatching { deleter.delete(originals) }.getOrDefault(DeleteOutcome(originals))
        }

        val leftover = originals.filter { it in outcome.leftover }

        // 校验通过的一律提交：密文已经在保险箱里了，没有理由因为"删不掉原图"把它撤掉
        var imported = 0
        for (s in staged) {
            importer.commit(s)
            imported++
        }

        val status = when {
            !deleteOriginals -> DeleteStatus.NOT_ATTEMPTED
            leftover.isEmpty() -> DeleteStatus.ALL_DELETED
            leftover.size >= staged.size -> DeleteStatus.DENIED
            else -> DeleteStatus.PARTIAL
        }

        return ImportReport(imported, failures, status, leftover)
    }
}
