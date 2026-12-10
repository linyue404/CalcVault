package com.tools.simplecalculator.ui.vault

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.tools.simplecalculator.R
import com.tools.simplecalculator.data.VaultEntry
import com.tools.simplecalculator.databinding.ItemHeaderBinding
import com.tools.simplecalculator.databinding.ItemPhotoBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Calendar
import java.util.Locale

/**
 * 网格列表，带日期分组头。
 *
 * 三个必须注意的点：
 *  1. 每个 Holder 持有自己的解密 Job，复用时先 cancel —— 否则快速滑动会出现
 *     "缩略图串位"（A 的图渲染到 B 的格子里）。这在隐私 App 里不是观感问题，是内容错乱。
 *  2. 缩略图走内存 LRU（ThumbLoader），不做磁盘缓存：磁盘缓存意味着"解密后的明文落盘"，
 *     整个加密方案就被自己拆了。
 *  3. 分组头占满整行，靠 [spanSize] 交给 GridLayoutManager 的 SpanSizeLookup；
 *     ViewHolder 位置与 items 下标不再一一对应，所有取数据的地方都必须走 rows。
 */
class VaultAdapter(
    private val context: Context,
    private val onClick: (VaultEntry) -> Unit,
    private val onLongClick: (VaultEntry) -> Unit,
    /** 音频/文件/便签的显示名解密器（在 IO 线程调用） */
    private val nameLoader: suspend (VaultEntry) -> String? = { null }
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    /** 网格列数：双指缩放改这个值，3~10 列 */
    var span: Int = SPAN
        set(value) {
            val v = value.coerceIn(MIN_SPAN, MAX_SPAN)
            if (v == field) return
            field = v
            notifyDataSetChanged()
        }

    /**
     * 正方形单元格边长（px），由 Activity 按"列表可用宽度 ÷ 列数"算好塞进来。
     * 图片/视频用它做正方形，便签/音频用固定长条高度 —— 后者由 spanSize 占满整行。
     * 这里不主动 notify：调用方（setSpan / 布局回调）负责在同一次刷新里一起生效。
     */
    var cellSize: Int = 0

    sealed class Row {
        data class Header(val label: String, val count: Int) : Row()
        data class Cell(val entry: VaultEntry) : Row()
    }

    private val rows = ArrayList<Row>()
    private val selected = LinkedHashSet<String>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var selecting = false
    private val nameCache = HashMap<String, String>()

    fun isSelecting(): Boolean = selecting

    fun selectedCount(): Int = selected.size

    fun selectedEntries(): List<VaultEntry> =
        rows.mapNotNull { (it as? Row.Cell)?.entry }.filter { it.id in selected }

    fun allEntries(): List<VaultEntry> = rows.mapNotNull { (it as? Row.Cell)?.entry }

    fun enterSelection() {
        selecting = true
        selected.clear()
        notifyDataSetChanged()
    }

    fun exitSelection() {
        selecting = false
        selected.clear()
        notifyDataSetChanged()
    }

    fun toggle(id: String) {
        if (!selected.remove(id)) selected += id
        if (selected.isEmpty()) selecting = false
        val pos = rows.indexOfFirst { it is Row.Cell && it.entry.id == id }
        if (pos >= 0) notifyItemChanged(pos) else notifyDataSetChanged()
    }

    fun submit(list: List<VaultEntry>) {
        rows.clear()
        rows.addAll(groupByDay(list))
        val alive = rows.mapNotNullTo(HashSet()) { (it as? Row.Cell)?.entry?.id }
        selected.retainAll(alive)
        if (selected.isEmpty() && selecting) selecting = false
        notifyDataSetChanged()
    }

    /**
     * GridLayoutManager.SpanSizeLookup 用：
     *   · 分组头占满整行
     *   · 便签 / 音频 / 文档也占满整行 —— 它们要的是"细长条"，塞进正方形格子里
     *     只剩一个符号和两行截断的字，认不出是哪个
     *   · 图片 / 视频保持 1 格
     */
    fun spanSize(position: Int): Int {
        val row = rows.getOrNull(position) ?: return 1
        return when (row) {
            is Row.Header -> span
            is Row.Cell -> if (row.entry.isPlain) span else 1
        }
    }

    fun isHeader(position: Int): Boolean =
        position in rows.indices && rows[position] is Row.Header

    /** Activity 结束时调用，避免解密协程在后台继续跑 */
    fun shutdown() {
        scope.cancel()
    }

    // ---- 分组 --------------------------------------------------------------

    private fun groupByDay(list: List<VaultEntry>): List<Row> {
        if (list.isEmpty()) return emptyList()
        val sorted = list.sortedByDescending { it.importedAt }
        val out = ArrayList<Row>(sorted.size + 8)
        var currentKey = Long.MIN_VALUE
        var bucket = ArrayList<VaultEntry>()

        fun flush() {
            if (bucket.isEmpty()) return
            out.add(Row.Header(labelFor(bucket[0].importedAt), bucket.size))
            bucket.forEach { out.add(Row.Cell(it)) }
            bucket = ArrayList()
        }

        sorted.forEach { e ->
            val key = dayStart(e.importedAt)
            if (key != currentKey) {
                flush()
                currentKey = key
            }
            bucket.add(e)
        }
        flush()
        return out
    }

    private fun dayStart(ts: Long): Long = Calendar.getInstance().apply {
        timeInMillis = ts
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    private fun labelFor(ts: Long): String {
        val today = dayStart(System.currentTimeMillis())
        val day = dayStart(ts)
        val diff = ((today - day) / 86_400_000L).toInt()
        return when {
            diff <= 0 -> "今天"
            diff == 1 -> "昨天"
            diff < 7 -> "本周"
            else -> {
                val c = Calendar.getInstance().apply { timeInMillis = ts }
                String.format(
                    Locale.getDefault(),
                    "%d年%d月%d日",
                    c.get(Calendar.YEAR),
                    c.get(Calendar.MONTH) + 1,
                    c.get(Calendar.DAY_OF_MONTH)
                )
            }
        }
    }

    // ---- ViewHolder --------------------------------------------------------

    inner class Holder(val binding: ItemPhotoBinding) : RecyclerView.ViewHolder(binding.root) {
        var job: Job? = null
        /** 当前绑定的条目 id：同一条目重新 bind 时不要清空再重载，否则列数一变就闪白 */
        var boundId: String? = null

        init {
            binding.root.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION) return@setOnClickListener
                val cell = rows.getOrNull(pos) as? Row.Cell ?: return@setOnClickListener
                if (selecting) toggle(cell.entry.id) else onClick(cell.entry)
            }
            binding.root.setOnLongClickListener {
                val pos = bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION) return@setOnLongClickListener false
                val cell = rows.getOrNull(pos) as? Row.Cell ?: return@setOnLongClickListener false
                if (selecting) toggle(cell.entry.id) else onLongClick(cell.entry)
                true
            }
        }
    }

    class HeaderHolder(val binding: ItemHeaderBinding) : RecyclerView.ViewHolder(binding.root)

    override fun getItemViewType(position: Int): Int =
        if (isHeader(position)) TYPE_HEADER else TYPE_CELL

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == TYPE_HEADER) {
            HeaderHolder(ItemHeaderBinding.inflate(inflater, parent, false))
        } else {
            Holder(ItemPhotoBinding.inflate(inflater, parent, false))
        }
    }

    override fun getItemCount(): Int = rows.size

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = rows[position]) {
            is Row.Header -> {
                val h = holder as HeaderHolder
                h.binding.headerTitle.text = row.label
                h.binding.headerCount.text = row.count.toString()
            }
            is Row.Cell -> bindCell(holder as Holder, row.entry)
        }
    }

    private fun bindCell(holder: Holder, entry: VaultEntry) {
        val isPicked = entry.id in selected
        val plain = entry.isPlain

        holder.binding.mask.visibility = if (isPicked) View.VISIBLE else View.GONE
        holder.binding.check.visibility = if (isPicked) View.VISIBLE else View.GONE

        // 高度：图片/视频 = 列宽（正方形），便签/音频/文档 = 固定长条
        val target = if (plain) plainHeightPx else if (cellSize > 0) cellSize else fallbackSquarePx
        val lp = holder.itemView.layoutParams
        if (lp != null && target > 0 && lp.height != target) {
            lp.height = target
            holder.itemView.layoutParams = lp
        }
        holder.binding.plainRow.visibility = if (plain) View.VISIBLE else View.GONE

        if (plain) {
            // 音频 / 文档 / 便签：不缩略图，符号 + 名字
            holder.binding.play.visibility = View.GONE
            holder.binding.badge.visibility = View.GONE
            if (holder.boundId != entry.id) {
                holder.boundId = entry.id
                holder.job?.cancel()
                holder.binding.image.setImageDrawable(null)
            }
            holder.binding.glyph.text = glyphFor(entry)
            holder.binding.label.text = cachedName(entry)

            holder.job?.cancel()
            if (nameCache.containsKey(entry.id)) return
            holder.job = scope.launch {
                val name = nameLoader(entry) ?: return@launch
                if (nameCache[entry.id] == name) return@launch
                nameCache[entry.id] = name
                val pos = bindingPositionOf(entry.id)
                if (pos >= 0) notifyItemChanged(pos)
            }
            return
        }

        if (entry.isVideo) {
            holder.binding.play.visibility = View.VISIBLE
            holder.binding.badge.visibility = View.VISIBLE
            holder.binding.badge.text = formatDuration(entry.durationMs)
        } else {
            holder.binding.play.visibility = View.GONE
            holder.binding.badge.visibility = View.GONE
        }

        // 关键：同一条目重复 bind（改列数、选中态刷新）时保持已解出的位图，
        // 否则每捏一下列数就把所有格子清空再异步重载，肉眼看到的就是"闪一下"。
        if (holder.boundId == entry.id && holder.binding.image.drawable != null) return
        holder.job?.cancel()
        holder.boundId = entry.id
        holder.binding.image.setImageDrawable(null)

        holder.job = scope.launch {
            val bmp = ThumbLoader.load(context, entry, THUMB_DIM) ?: return@launch
            holder.binding.image.setImageBitmap(bmp)
        }
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        if (holder is Holder) {
            holder.job?.cancel()
            holder.boundId = null
            holder.binding.image.setImageDrawable(null)
        }
    }

    private fun cachedName(entry: VaultEntry): String =
        nameCache[entry.id] ?: when {
            entry.isNote -> "便签"
            entry.isAudio -> "音频"
            else -> "文件"
        }

    private fun glyphFor(entry: VaultEntry): String = when {
        entry.isNote -> "✎"
        entry.isAudio -> "♪"
        else -> "▤"
    }

    private fun bindingPositionOf(id: String): Int =
        rows.indexOfFirst { it is Row.Cell && it.entry.id == id }

    private fun formatDuration(ms: Long): String {
        if (ms <= 0) return ""
        val total = ms / 1000
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) {
            String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        } else {
            String.format(Locale.US, "%d:%02d", m, s)
        }
    }

    companion object {
        const val SPAN = 3
        const val MIN_SPAN = 3
        const val MAX_SPAN = 10
        private const val TYPE_HEADER = 0
        private const val TYPE_CELL = 1
        private const val THUMB_DIM = 512

        /** 便签/音频/文档长条的高度：一行字 + 上下留白，比 56dp 的列表项略高一点 */
        private const val PLAIN_HEIGHT_DP = 64
        private const val FALLBACK_SQUARE_DP = 118
    }

    /** 长条高度（px） */
    private val plainHeightPx: Int =
        (PLAIN_HEIGHT_DP * context.resources.displayMetrics.density).toInt()

    /** 列表还没量出宽度时的兜底正方形边长，避免首帧全是 0 高度的空白格 */
    private val fallbackSquarePx: Int =
        (FALLBACK_SQUARE_DP * context.resources.displayMetrics.density).toInt()
}
