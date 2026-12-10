package com.tools.simplecalculator.ui.note

import android.os.Bundle
import android.view.MotionEvent
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import com.tools.simplecalculator.R
import com.tools.simplecalculator.data.PhotoImporter
import com.tools.simplecalculator.data.VaultEntry
import com.tools.simplecalculator.data.VaultIndex
import com.tools.simplecalculator.data.VaultPaths
import com.tools.simplecalculator.databinding.ActivityNoteBinding
import com.tools.simplecalculator.security.VaultSession
import com.tools.simplecalculator.ui.base.EdgeToEdge
import com.tools.simplecalculator.ui.base.SecureActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 便签编辑器。
 *
 * 便签和照片走完全相同的存储：CVF1 容器 + AES-256-GCM 分块加密，落在 filesDir 私有目录。
 * 没有任何"明文草稿"、没有自动保存到临时文件 —— 中途退出就什么都没写。
 * 名字（标题）单独加密存 <id>.n.c，索引里不留正文也不留标题。
 *
 * 这也是这个 App 里唯一会用到输入法的地方。需要提醒的是：输入法本身能看到你打进去的字，
 * 密码这类东西建议用纯数字/符号，或者干脆别用便签记密码（README 里写了）。
 */
class NoteEditorActivity : SecureActivity() {

    private lateinit var binding: ActivityNoteBinding
    private var entry: VaultEntry? = null
    private var saving = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!VaultSession.isUnlocked) {
            finish()
            return
        }

        binding = ActivityNoteBinding.inflate(layoutInflater)
        setContentView(binding.root)
        EdgeToEdge.pad(binding.root)

        binding.btnBack.setOnClickListener { finish() }
        binding.btnSave.setOnClickListener { save() }
        binding.btnDelete.setOnClickListener { delete() }

        val id = intent.getStringExtra(EXTRA_ID).orEmpty()
        if (id.isEmpty()) {
            binding.btnDelete.visibility = android.view.View.GONE
            binding.edit.requestFocus()
        } else {
            load(id)
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        VaultSession.touch()
        return super.dispatchTouchEvent(ev)
    }

    private fun load(id: String) {
        lifecycleScope.launch {
            val pair = withContext(Dispatchers.IO) {
                runCatching {
                    val spaceId = VaultSession.spaceId
                    val index = VaultIndex(VaultPaths.indexFile(this@NoteEditorActivity, spaceId))
                    val e = index.find(id) ?: return@runCatching null
                    val importer = PhotoImporter(
                        this@NoteEditorActivity, spaceId, VaultSession.requireKey()
                    )
                    e to importer.readText(e)
                }.getOrNull()
            }
            if (pair == null) {
                finish()
                return@launch
            }
            entry = pair.first
            binding.edit.setText(pair.second.orEmpty())
            binding.edit.setSelection(binding.edit.text?.length ?: 0)
        }
    }

    private fun save() {
        if (saving) return
        val text = binding.edit.text?.toString().orEmpty()
        if (text.isBlank()) {
            toast(R.string.note_empty)
            return
        }
        saving = true

        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    val spaceId = VaultSession.spaceId
                    val importer = PhotoImporter(
                        this@NoteEditorActivity, spaceId, VaultSession.requireKey()
                    )
                    val title = titleOf(text)
                    val existing = entry
                    if (existing == null) {
                        importer.addText(text, title, VaultEntry.KIND_NOTE) != null
                    } else {
                        importer.rewriteText(existing, text, title)
                    }
                }.getOrDefault(false)
            }
            saving = false
            if (ok) {
                toast(R.string.note_saved)
                finish()
            } else {
                toast(R.string.note_save_failed)
            }
        }
    }

    private fun delete() {
        val e = entry ?: return
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    val spaceId = VaultSession.spaceId
                    PhotoImporter(this@NoteEditorActivity, spaceId, VaultSession.requireKey())
                        .deleteEntry(e)
                }.getOrDefault(false)
            }
            if (ok) {
                toast(R.string.note_deleted)
                finish()
            }
        }
    }

    /** 标题 = 第一行有效内容，最多 40 字 */
    private fun titleOf(text: String): String =
        text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }
            ?.take(40) ?: getString(R.string.note_untitled)

    private fun toast(resId: Int) {
        Toast.makeText(this, resId, Toast.LENGTH_SHORT).show()
    }

    companion object {
        const val EXTRA_ID = "id"
    }
}
