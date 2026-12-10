package com.tools.simplecalculator.data

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 索引条目。注意这里不存任何"原图路径 / 原文件名"，
 * 因为那些信息一旦落到索引里，加密照片的努力就白费了。
 */
data class VaultEntry(
    val id: String,          // 文件名（不含 .c 后缀）
    val mime: String,
    val width: Int,
    val height: Int,
    val size: Long,          // 明文字节数
    val importedAt: Long,
    val kind: String = KIND_IMAGE,   // image / video
    val hasThumb: Boolean = false,   // 视频有单独加密的缩略图文件 <id>.t.c
    val durationMs: Long = 0L,
    /** 是否有加密的显示名文件 <id>.n.c（音频/文件/便签用；图片视频不存名字，避免泄露） */
    val hasName: Boolean = false
) {
    val isVideo: Boolean get() = kind == KIND_VIDEO
    val isImage: Boolean get() = kind == KIND_IMAGE
    val isAudio: Boolean get() = kind == KIND_AUDIO
    val isNote: Boolean get() = kind == KIND_NOTE
    /** 图片/视频之外的东西：列表里不显示缩略图，显示图标 + 名称 */
    val isPlain: Boolean get() = !isVideo && !isImage

    companion object {
        const val KIND_IMAGE = "image"
        const val KIND_VIDEO = "video"
        const val KIND_AUDIO = "audio"
        const val KIND_FILE = "file"
        const val KIND_NOTE = "note"
    }
}

/**
 * 索引库（明文 JSON，位于 filesDir 私有目录）。
 *
 * 为什么不做加密：它只包含 uuid / 尺寸 / 时间，不含图片内容，也不含原图任何信息。
 * 攻击者能从中读到的只有"这个空间里有多少张、大概什么时候导入的"——
 * 而这个信息本来就能通过文件数量直接看出来（目录里数一下 .c 文件即可）。
 * 与其假装藏住，不如把这一点写进威胁模型（Step 4 的假空间设计会用到它）。
 */
class VaultIndex(private val file: File) {

    private val lock = Any()
    private val items = LinkedHashMap<String, VaultEntry>()
    private var loaded = false

    fun all(): List<VaultEntry> = synchronized(lock) {
        loadIfNeeded()
        items.values.sortedByDescending { it.importedAt }
    }

    fun find(id: String): VaultEntry? = synchronized(lock) {
        loadIfNeeded()
        items[id]
    }

    fun count(): Int = synchronized(lock) { loadIfNeeded(); items.size }

    fun add(entry: VaultEntry) = synchronized(lock) {
        loadIfNeeded()
        items[entry.id] = entry
        persist()
    }

    fun remove(id: String) = synchronized(lock) {
        loadIfNeeded()
        items.remove(id)
        persist()
    }

    private fun loadIfNeeded() {
        if (loaded) return
        loaded = true
        if (!file.isFile) return
        runCatching {
            val root = JSONObject(file.readText())
            val arr = root.optJSONArray("items") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val e = VaultEntry(
                    id = o.getString("id"),
                    mime = o.optString("mime", "image/jpeg"),
                    width = o.optInt("w", 0),
                    height = o.optInt("h", 0),
                    size = o.optLong("size", 0),
                    importedAt = o.optLong("at", 0),
                    kind = o.optString("kind", VaultEntry.KIND_IMAGE),
                    hasThumb = o.optBoolean("thumb", false),
                    durationMs = o.optLong("dur", 0),
                    hasName = o.optBoolean("nm", false)
                )
                items[e.id] = e
            }
        }   // 索引损坏就当空的：照片文件还在，只是列表暂时看不到，可重建
    }

    private fun persist() {
        val arr = JSONArray()
        items.values.forEach { e ->
            arr.put(JSONObject().apply {
                put("id", e.id)
                put("mime", e.mime)
                put("w", e.width)
                put("h", e.height)
                put("size", e.size)
                put("at", e.importedAt)
                put("kind", e.kind)
                put("thumb", e.hasThumb)
                put("dur", e.durationMs)
                put("nm", e.hasName)
            })
        }
        val text = JSONObject().put("v", 2).put("items", arr).toString()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(file)) {
            tmp.copyTo(file, overwrite = true)
            tmp.delete()
        }
    }
}
