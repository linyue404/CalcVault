package com.tools.simplecalculator.ui.vault

import com.tools.simplecalculator.ui.base.SimpleDialog

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.tools.simplecalculator.R
import com.tools.simplecalculator.crypto.Keyring
import com.tools.simplecalculator.data.ExportFlow
import com.tools.simplecalculator.data.ImportFailure
import com.tools.simplecalculator.data.ImportFlow
import com.tools.simplecalculator.data.PhotoImporter
import com.tools.simplecalculator.data.VaultEntry
import com.tools.simplecalculator.data.VaultPaths
import com.tools.simplecalculator.databinding.ActivityVaultBinding
import com.tools.simplecalculator.ui.note.NoteEditorActivity
import com.tools.simplecalculator.media.OpenCache
import com.tools.simplecalculator.media.VideoCache
import com.tools.simplecalculator.security.BiometricUnlock
import com.tools.simplecalculator.security.SpacePrefs
import com.tools.simplecalculator.security.VaultSession
import com.tools.simplecalculator.ui.base.EdgeToEdge
import com.tools.simplecalculator.ui.base.SecureActivity
import com.tools.simplecalculator.ui.calculator.IconDisguise
import com.tools.simplecalculator.ui.lock.ChangePinDialog
import com.tools.simplecalculator.update.UpdateGate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Calendar

/**
 * 相册主界面。只负责"编排"，加密与删除都在 data 层。
 *
 * 会话策略：
 *  - onStart 检查会话是否过期，过期直接 finish（回到计算器，而不是弹"请重新登录"——
 *    后者等于告诉别人"这里有东西要登录"）；
 *  - 每次触摸刷新空闲计时，用户不动 60 秒后离开再回来就需要重输密码。
 *
 * 隐藏入口（都不出现在任何可见文案里）：
 *  - 长按标题 → 指纹解锁 / 伪装模式 / 切换外观；
 *  - 长按"添加" → 切换外观（快捷）；
 *  - 伪装模式下长按屏幕中央 → 关闭伪装（逃生口，没有它用户自己也会被关在外面）。
 */
class VaultActivity : SecureActivity() {

    private lateinit var binding: ActivityVaultBinding
    private lateinit var adapter: VaultAdapter
    private lateinit var deleter: SystemDeleter

    private var busy = false
    private var pendingExport: List<VaultEntry> = emptyList()
    /** 正在系统相册里选图：这段时间不算"用户离开"，否则 60 秒空闲锁会把导入打断 */
    private var awaitingPick = false
    private var filter: Filter = Filter.ALL
    /** 导入成功但原图没删掉的，留着给"重试删除"用 */
    private var pendingDelete: List<Uri> = emptyList()

    private val consentLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result -> deleter.onResult(result.resultCode) }

    private val pickLauncher = registerForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(50)
    ) { uris ->
        awaitingPick = false
        VaultSession.touch()          // 从相册回来立刻续命，避免刚回来就被判超时
        if (uris.isNotEmpty()) import(uris, deleteOriginals = true)
    }

    /** 从文件管理器 / QQ / 网盘等任意来源导入，任意 mime 多选 */
    private val openDocLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        awaitingPick = false
        VaultSession.touch()
        if (uris.isNotEmpty()) import(uris, deleteOriginals = false)
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            export(pendingExport)
        } else {
            toast(R.string.vault_export_no_perm)
        }
        pendingExport = emptyList()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (!VaultSession.isUnlocked) {
            finish()
            return
        }

        // 上次播放留下的视频明文兜底清理（正常退出会自己删，进程被杀就靠这里）
        VideoCache.purge(this)
        OpenCache.purge(this)

        binding = ActivityVaultBinding.inflate(layoutInflater)
        setContentView(binding.root)
        EdgeToEdge.pad(binding.root)
        deleter = SystemDeleter(this, consentLauncher)

        adapter = VaultAdapter(
            context = this,
            onClick = { entry ->
                val target = if (entry.isNote) NoteEditorActivity::class.java else ViewerActivity::class.java
                startActivity(Intent(this, target).putExtra(EXTRA_ID, entry.id))
            },
            onLongClick = { entry ->
                adapter.enterSelection()
                adapter.toggle(entry.id)
                renderBars()
            },
            nameLoader = { entry -> loadName(entry) }
        )

        val layout = GridLayoutManager(this, VaultAdapter.SPAN)
        layout.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int = adapter.spanSize(position)
        }
        binding.list.layoutManager = layout
        binding.list.adapter = adapter
        attachPinchZoom(layout)
        binding.list.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val size = computeCellSize(adapter.span)
            if (size > 0 && size != adapter.cellSize) {
                // 布局回调里直接 notify 会抛 "computing a layout"，必须 post 到下一帧
                binding.list.post {
                    if (size != adapter.cellSize) {
                        adapter.cellSize = size
                        adapter.notifyDataSetChanged()
                    }
                }
            }
        }

        binding.btnAdd.setOnClickListener { showAddChooser() }
        binding.btnAdd.setOnLongClickListener {
            showSkinPicker()
            true
        }

        binding.btnSelect.setOnClickListener {
            if (adapter.isSelecting()) adapter.exitSelection() else adapter.enterSelection()
            renderBars()
        }

        binding.btnDelete.setOnClickListener { confirmDeleteSelected() }
        binding.btnExport.setOnClickListener { requestExport(adapter.selectedEntries()) }
        binding.btnPin.setOnClickListener { showChangePin() }
        binding.btnFilter.setOnClickListener { showFilterPicker() }

        // 长按标题：隐藏菜单（指纹 / 伪装 / 外观）
        binding.title.setOnLongClickListener {
            showMoreMenu()
            true
        }
        // 伪装模式下的逃生口
        binding.corrupt.setOnLongClickListener {
            SpacePrefs.setMasked(this, VaultSession.spaceId, false)
            applyMask()
            toast(R.string.vault_mask_off)
            true
        }

        applyMask()

        // 自动检查更新：只在"已经解锁、进到保险箱"之后才可能弹窗。
        // 放在计算器页弹等于当着别人的面说"这个计算器要更新了"，伪装当场破功。
        // 离线版里 UpdateGate 第一行就 return，一个请求都不发。
        UpdateGate.maybePrompt(this)
    }

    override fun onStart() {
        super.onStart()
        if (!::adapter.isInitialized) return

        if (!VaultSession.isUnlocked) {
            lockAndExit()
            return
        }
        if (awaitingPick) {
            // 用户在系统相册里挑照片，不能算空闲
            VaultSession.touch()
        } else if (VaultSession.isExpired()) {
            lockAndExit()
            return
        }
        reload()
    }

    override fun onStop() {
        super.onStop()
        if (isFinishing) {
            VaultSession.lock()
            ThumbLoader.clear()
            if (::adapter.isInitialized) adapter.shutdown()
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        VaultSession.touch()
        return super.dispatchTouchEvent(ev)
    }

    // ---- 导入 --------------------------------------------------------------

    private fun import(uris: List<Uri>, deleteOriginals: Boolean) {
        if (busy) return
        busy = true
        binding.status.text = getString(R.string.vault_importing, 0, uris.size)

        lifecycleScope.launch {
            val outcome = withContext(Dispatchers.IO) {
                runCatching {
                    val importer = PhotoImporter(
                        this@VaultActivity,
                        VaultSession.spaceId,
                        VaultSession.requireKey()
                    )
                    ImportFlow(importer, deleter).run(uris, deleteOriginals) { done, total ->
                        runOnUiThread {
                            if (!isFinishing) {
                                binding.status.text =
                                    getString(R.string.vault_importing, done, total)
                            }
                        }
                    }
                }
            }
            val report = outcome.getOrNull()
            val crash = outcome.exceptionOrNull()

            busy = false
            reload()

            binding.status.text = when {
                // 整批没跑起来（会话被锁、构造失败等）：把异常类名带出来，别再只说"失败"
                report == null -> getString(
                    R.string.vault_import_failed_reason,
                    crash?.javaClass?.simpleName ?: getString(R.string.reason_unknown)
                )
                // 一张都没进保险箱，这才是真的失败
                report.imported == 0 ->
                    getString(R.string.vault_import_failed_reason, reasonSummary(report.failures))
                // 进来了，但原图没删干净：先说清楚"已经导入成功"，再谈删原图
                report.leftoverOriginals.isNotEmpty() ->
                    getString(R.string.vault_leftover, report.imported, report.leftoverOriginals.size)
                report.failures.isNotEmpty() ->
                    getString(R.string.vault_skipped, report.failures.size)
                !deleteOriginals -> getString(R.string.vault_imported_keep, report.imported)
                else -> getString(R.string.vault_imported, report.imported)
            }

            if (report != null && report.leftoverOriginals.isNotEmpty()) {
                pendingDelete = report.leftoverOriginals
                showLeftoverDialog(report.imported, report.leftoverOriginals.size)
            }
        }
    }

    /**
     * 原图没删掉时的说明框。
     *
     * 这个框存在的唯一理由：不让用户以为"导入失败了"。照片已经在保险箱里，
     * 删原图只是收尾；如果用户误以为要先删原图再导入，就会把照片彻底删掉。
     */
    private fun showLeftoverDialog(imported: Int, leftover: Int) {
        if (isFinishing || isDestroyed) return
        SimpleDialog.create(this)
            .title(getString(R.string.vault_leftover_title))
            .message(getString(R.string.vault_leftover_msg, imported, leftover))
            .positive(getString(R.string.vault_leftover_retry)) { retryDelete() }
            .negative(getString(R.string.vault_leftover_ok))
            .show()
    }

    private fun retryDelete() {
        val uris = pendingDelete
        if (uris.isEmpty() || busy) return
        busy = true
        lifecycleScope.launch {
            val left = withContext(Dispatchers.IO) {
                runCatching { deleter.delete(uris) }.getOrNull()?.leftover ?: uris
            }
            busy = false
            pendingDelete = left
            if (left.isEmpty()) toast(R.string.vault_retry_ok)
            else toast(getString(R.string.vault_retry_fail, left.size))
        }
    }

    /** 把失败原因聚合成一句人话，最多列两种，避免状态栏被刷屏 */
    private fun reasonSummary(failures: List<ImportFailure>): String {
        if (failures.isEmpty()) return getString(R.string.reason_unknown)
        val grouped = failures.groupingBy { it.reason }.eachCount()
            .entries.sortedByDescending { it.value }
            .take(2)
            .map { (r, n) -> getString(reasonLabel(r)) + " " + n + " 张" }
            .joinToString(" / ")
        // 附上第一手异常信息，出问题时用户一眼能截图给我
        val detail = failures.firstNotNullOfOrNull { it.detail }
        return if (detail.isNullOrBlank()) grouped else "$grouped（$detail）"
    }

    private fun reasonLabel(r: PhotoImporter.Reason): Int = when (r) {
        PhotoImporter.Reason.NOT_MEDIA, PhotoImporter.Reason.NOT_IMAGE -> R.string.reason_not_media
        PhotoImporter.Reason.DECODE_FAILED -> R.string.reason_decode
        PhotoImporter.Reason.WRITE_FAILED -> R.string.reason_write
        PhotoImporter.Reason.VERIFY_FAILED -> R.string.reason_verify
        PhotoImporter.Reason.VIDEO_UNSUPPORTED -> R.string.reason_video
        PhotoImporter.Reason.OUT_OF_MEMORY -> R.string.reason_oom
        PhotoImporter.Reason.UNKNOWN -> R.string.reason_unknown
    }

    // ---- 添加：相册 / 文件 / 便签 --------------------------------------------

    /**
     * 一个 "+" 后面三种来源。
     *
     * 相册：走 Photo Picker，零权限，导入后自动删原图。
     * 文件：走 ACTION_OPEN_DOCUMENT，任意 mime 都能收（PDF、压缩包、音频、QQ 下载的…），
     *       但**不删源文件** —— 那些文件不归我们管，删掉属于越权。
     * 便签：直接开编辑器。
     */
    private fun showAddChooser() {
        val items = listOf(
            getString(R.string.add_from_gallery),
            getString(R.string.add_from_files),
            getString(R.string.add_note)
        )
        SimpleDialog.create(this)
            .items(items) { which ->
                when (which) {
                    0 -> {
                        awaitingPick = true
                        pickLauncher.launch(mediaRequest())
                    }
                    1 -> {
                        awaitingPick = true
                        // 传全通配 mime：图片视频音频文档压缩包全收
                        openDocLauncher.launch(arrayOf("*/*"))
                    }
                    else -> startActivity(Intent(this, NoteEditorActivity::class.java))
                }
            }
            .negative(getString(android.R.string.cancel))
            .show()
    }

    // ---- 双指缩放 ------------------------------------------------------------

    /**
     * 双指捏合改列数：捏合 → 更多列（图更小、一屏更多），张开 → 更少列（图更大）。
     * 只改 spanCount，不重建数据；adapter.span 负责让分组头继续占满整行。
     */
    private fun attachPinchZoom(layout: GridLayoutManager) {
        // 每次 onScale 的 scaleFactor 都接近 1（一帧只动一点点），必须累积，
        // 否则永远达不到阈值 —— 这就是"双指缩放没反应"的成因之一。
        var accum = 1f
        val detector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
                accum = 1f
                return true
            }

            override fun onScale(d: ScaleGestureDetector): Boolean {
                accum *= d.scaleFactor
                when {
                    accum >= STEP -> {          // 张开 → 列数减，格子变大
                        accum = 1f
                        setSpan(layout, adapter.span - 1)
                    }
                    accum <= 1f / STEP -> {     // 捏合 → 列数加，格子变小
                        accum = 1f
                        setSpan(layout, adapter.span + 1)
                    }
                }
                return true
            }
        })

        // 必须用 addOnItemTouchListener：setOnTouchListener 只在 RecyclerView 自己
        // 消费事件时才触发，手指落在格子上时会被 item 的点击吃掉，双指缩放直接失效。
        binding.list.addOnItemTouchListener(object : RecyclerView.SimpleOnItemTouchListener() {
            override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
                detector.onTouchEvent(e)
                return false
            }
        })
    }

    private fun setSpan(layout: GridLayoutManager, span: Int) {
        val next = span.coerceIn(VaultAdapter.MIN_SPAN, VaultAdapter.MAX_SPAN)
        if (next == adapter.span) return
        val oldSize = adapter.cellSize
        layout.spanCount = next
        // 先算格子尺寸再改 span：span 的 setter 会立刻 notifyDataSetChanged，
        // 顺序反了会先按旧尺寸绑一遍再按新尺寸绑一遍，滑动时能看到一次跳变。
        adapter.cellSize = computeCellSize(next)
        adapter.span = next
        layout.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int = adapter.spanSize(position)
        }
        animateReflow(oldSize, adapter.cellSize)
    }

    /**
     * 列数变化后的"接住"动画。
     *
     * 光靠 notifyDataSetChanged 是硬切：所有格子瞬间跳成新尺寸，肉眼就是"闪一下"。
     * 这里在布局完成后把每个格子先按"旧尺寸/新尺寸"的比例缩回去，再 180ms 缓动到 1.0，
     * 看起来就是格子平滑地长大/缩小到位。只动可见 child，不额外分配对象。
     */
    private fun animateReflow(oldSize: Int, newSize: Int) {
        if (oldSize <= 0 || newSize <= 0 || oldSize == newSize) return
        val ratio = oldSize.toFloat() / newSize.toFloat()
        // 必须等"新列数那一帧布局落定"再动手。
        // post 抢不到：它排在下一帧遍历之前执行，那时 child 还是旧尺寸，
        // 下面的尺寸判断会把它全部跳过，动画等于没做 —— 用户看到的就是"直接闪一下"。
        // onLayoutChange 也不可靠：列表自身边界没变时不会回调。
        // 全局布局回调在整棵树布局完成之后才派发，是唯一稳的时机。
        oneShotGlobalLayout(binding.list) {
            for (i in 0 until binding.list.childCount) {
                val child = binding.list.getChildAt(i) ?: continue
                // 长条（便签/音频）和分组头的高度不跟列数走，不参与这个动画
                if (child.layoutParams.height != newSize) continue
                child.animate().cancel()
                child.scaleX = ratio
                child.scaleY = ratio
                child.animate().scaleX(1f).scaleY(1f).setDuration(200L).start()
            }
        }
    }

    /** 下一次布局完成后执行一次（一次性，自动摘除） */
    private fun oneShotGlobalLayout(view: View, action: () -> Unit) {
        val observer = view.viewTreeObserver
        val listener = object : android.view.ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                val o = view.viewTreeObserver
                if (o.isAlive) o.removeOnGlobalLayoutListener(this)
                action()
            }
        }
        observer.addOnGlobalLayoutListener(listener)
    }

    /** 正方形格子的边长：列表可用宽度 ÷ 列数，再扣掉 item 自己的 margin */
    private fun computeCellSize(span: Int): Int {
        val w = binding.list.width - binding.list.paddingStart - binding.list.paddingEnd
        if (w <= 0 || span <= 0) return 0
        val margin = (4 * resources.displayMetrics.density).toInt()
        return (w / span.toFloat()).toInt() - margin
    }

    /** 音频/文件/便签的显示名（在 IO 线程解密） */
    private suspend fun loadName(entry: VaultEntry): String? = withContext(Dispatchers.IO) {
        runCatching {
            PhotoImporter(this@VaultActivity, VaultSession.spaceId, VaultSession.requireKey())
                .readName(entry)
        }.getOrNull()
    }

    // ---- 列表 --------------------------------------------------------------

    private fun reload() {
        lifecycleScope.launch {
            val entries = withContext(Dispatchers.IO) {
                runCatching {
                    if (!VaultSession.isUnlocked) {
                        emptyList<VaultEntry>()
                    } else {
                        PhotoImporter(
                            this@VaultActivity,
                            VaultSession.spaceId,
                            VaultSession.requireKey()
                        ).entries()
                    }
                }.getOrDefault(emptyList())
            }
            if (isFinishing) return@launch

            val shown = entries.filter { filter.accept(it) }
            adapter.submit(shown)
            binding.empty.visibility =
                if (shown.isEmpty() && !SpacePrefs.isMasked(this@VaultActivity, VaultSession.spaceId)) {
                    View.VISIBLE
                } else {
                    View.GONE
                }
            renderBars()
        }
    }

    private fun renderBars() {
        val masked = SpacePrefs.isMasked(this, VaultSession.spaceId)
        if (masked) return

        val selecting = adapter.isSelecting()
        val count = adapter.selectedCount()

        binding.btnSelect.setText(if (selecting) R.string.vault_cancel else R.string.vault_select)
        binding.btnAdd.visibility = if (selecting) View.GONE else View.VISIBLE
        binding.btnExport.visibility = if (selecting) View.VISIBLE else View.GONE
        binding.btnDelete.visibility = if (selecting) View.VISIBLE else View.GONE
        binding.btnExport.isEnabled = count > 0
        binding.btnDelete.isEnabled = count > 0
        binding.title.text =
            if (selecting) getString(R.string.vault_selected, count)
            else getString(R.string.vault_title)
        binding.btnFilter.setText(filter.labelRes)
    }

    /** 伪装模式：把列表整个盖住，看起来像"数据损坏"，同时收掉所有可操作按钮 */
    private fun applyMask() {
        val masked = SpacePrefs.isMasked(this, VaultSession.spaceId)

        binding.corrupt.visibility = if (masked) View.VISIBLE else View.GONE
        binding.list.visibility = if (masked) View.INVISIBLE else View.VISIBLE
        binding.empty.visibility = View.GONE

        val barVisibility = if (masked) View.GONE else View.VISIBLE
        binding.btnAdd.visibility = barVisibility
        binding.btnSelect.visibility = barVisibility
        binding.btnFilter.visibility = barVisibility
        binding.btnPin.visibility = barVisibility
        binding.bottomBar.visibility = barVisibility
        binding.title.text = getString(R.string.vault_title)

        if (!masked) {
            renderBars()
            reload()
        }
    }

    // ---- 筛选 --------------------------------------------------------------

    private fun showFilterPicker() {
        val filters = Filter.values()
        val labels = filters.map { getString(it.labelRes) }
        SimpleDialog.create(this)
            .title(getString(R.string.vault_filter_title))
            .items(labels, selected = filters.indexOf(filter)) { which ->
                filter = filters[which]
                binding.btnFilter.setText(filter.labelRes)
                reload()
            }
            .show()
    }

    enum class Filter(val labelRes: Int) {
        ALL(R.string.vault_filter_all),
        IMAGE(R.string.vault_filter_image),
        VIDEO(R.string.vault_filter_video),
        AUDIO(R.string.vault_filter_audio),
        FILE(R.string.vault_filter_file),
        NOTE(R.string.vault_filter_note),
        TODAY(R.string.vault_filter_today),
        WEEK(R.string.vault_filter_week),
        MONTH(R.string.vault_filter_month);

        fun accept(e: VaultEntry): Boolean {
            when (this) {
                ALL -> return true
                IMAGE -> return e.isImage
                VIDEO -> return e.isVideo
                AUDIO -> return e.isAudio
                FILE -> return e.kind == VaultEntry.KIND_FILE
                NOTE -> return e.isNote
                else -> Unit
            }
            val cal = Calendar.getInstance()
            cal.set(Calendar.HOUR_OF_DAY, 0)
            cal.set(Calendar.MINUTE, 0)
            cal.set(Calendar.SECOND, 0)
            cal.set(Calendar.MILLISECOND, 0)
            when (this) {
                TODAY -> Unit
                WEEK -> cal.add(Calendar.DAY_OF_YEAR, -6)
                MONTH -> cal.add(Calendar.DAY_OF_MONTH, -29)
                else -> Unit
            }
            return e.importedAt >= cal.timeInMillis
        }
    }

    // ---- 删除 --------------------------------------------------------------

    private fun confirmDeleteSelected() {
        val picked = adapter.selectedEntries()
        if (picked.isEmpty()) return

        SimpleDialog.create(this)
            .message(getString(R.string.vault_delete_confirm, picked.size))
            .positive(getString(R.string.vault_delete)) { deleteEntries(picked) }
            .negative(getString(android.R.string.cancel))
            .show()
    }

    private fun deleteEntries(entries: List<VaultEntry>) {
        if (busy) return
        busy = true

        lifecycleScope.launch {
            val done = withContext(Dispatchers.IO) {
                runCatching {
                    val importer = PhotoImporter(
                        this@VaultActivity,
                        VaultSession.spaceId,
                        VaultSession.requireKey()
                    )
                    var n = 0
                    entries.forEach { if (importer.deleteEntry(it)) n++ }
                    n
                }.getOrDefault(0)
            }
            busy = false

            entries.forEach { ThumbLoader.evict(it.id) }
            adapter.exitSelection()
            reload()
            binding.status.text = getString(R.string.vault_deleted, done)
        }
    }

    // ---- 导出 --------------------------------------------------------------

    private fun requestExport(entries: List<VaultEntry>) {
        if (entries.isEmpty()) return
        if (ExportFlow.needsLegacyPermission() &&
            ContextCompat.checkSelfPermission(
                this, Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingExport = entries
            permissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            return
        }
        export(entries)
    }

    private fun export(entries: List<VaultEntry>) {
        if (entries.isEmpty() || busy) return
        busy = true

        lifecycleScope.launch {
            val report = withContext(Dispatchers.IO) {
                runCatching {
                    val spaceId = VaultSession.spaceId
                    val key = VaultSession.requireKey()
                    val dir = VaultPaths.spaceDir(this@VaultActivity, spaceId)
                    val items = entries.map {
                        ExportFlow.Item(
                            file = File(dir, it.id + ".c"),
                            spaceId = spaceId,
                            vaultKey = key,
                            mime = it.mime
                        )
                    }
                    ExportFlow.export(this@VaultActivity, items)
                }.getOrNull()
            }
            busy = false

            binding.status.text = when {
                report == null || report.exported == 0 -> getString(R.string.vault_export_failed)
                else -> getString(R.string.vault_export_done, report.exported)
            }
        }
    }

    // ---- 密码 / 指纹 -------------------------------------------------------

    private fun showChangePin() {
        val dialog = ChangePinDialog()
        dialog.onChanged = { binding.status.setText(R.string.pin_changed) }
        dialog.show(supportFragmentManager, "change_pin")
    }

    private fun showMoreMenu() {
        val spaceId = VaultSession.spaceId
        val labels = ArrayList<String>()
        val actions = ArrayList<() -> Unit>()

        // 指纹只给主空间：副密码本来就是为了"交出去"，再给它加指纹等于白送
        if (spaceId == Keyring.SPACE_REAL && BiometricUnlock.isSupported()) {
            val on = SpacePrefs.isBioEnabled(this, spaceId)
            labels += getString(if (on) R.string.vault_bio_off else R.string.vault_bio_on)
            actions += { if (on) disableBio() else enableBio() }
        }

        val masked = SpacePrefs.isMasked(this, spaceId)
        labels += getString(if (masked) R.string.vault_mask_disable else R.string.vault_mask_enable)
        actions += {
            SpacePrefs.setMasked(this, spaceId, !masked)
            applyMask()
        }

        labels += getString(R.string.vault_skin)
        actions += { showSkinPicker() }

        // 排障用：临时允许截屏，反馈完再关回来。默认永远是防截屏。
        val shot = SpacePrefs.isShotAllowed(this)
        labels += getString(if (shot) R.string.vault_shot_disable else R.string.vault_shot_enable)
        actions += { toggleShot() }

        SimpleDialog.create(this)
            .title(getString(R.string.vault_more))
            .items(labels) { which -> actions[which].invoke() }
            .negative(getString(android.R.string.cancel))
            .show()
    }

    /**
     * 防截屏开关。
     * 打开"允许截屏"前必须过一道风险确认 —— 这不是普通设置，
     * 一旦开着，保险箱里的一切都能被系统录走。关回去则直接生效，不啰嗦。
     */
    private fun toggleShot() {
        if (SpacePrefs.isShotAllowed(this)) {
            SpacePrefs.setShotAllowed(this, false)
            applySecureFlag()
            toast(R.string.vault_shot_off)
            return
        }
        SimpleDialog.create(this)
            .title(getString(R.string.vault_shot_warn_title))
            .message(getString(R.string.vault_shot_warn_msg))
            .negative(getString(android.R.string.cancel))
            .positive(getString(R.string.vault_shot_warn_ok)) {
                SpacePrefs.setShotAllowed(this, true)
                applySecureFlag()
                toast(R.string.vault_shot_on)
            }
            .show()
    }

    private fun enableBio() {
        val spaceId = VaultSession.spaceId
        BiometricUnlock(this).enable(spaceId, VaultSession.requireKey()) { ok, _, _, _ ->
            if (isFinishing) return@enable
            if (ok) {
                // 指纹入口刻意做成"没有任何视觉提示"的长按手势，所以必须在这里教一次，
                // 否则用户开了也用不上（第一版就吃了这个亏）。
                SimpleDialog.create(this)
                    .title(getString(R.string.vault_bio_enabled))
                    .message(getString(R.string.vault_bio_howto))
                    .positive(getString(android.R.string.ok))
                    .show()
            } else {
                toast(R.string.vault_bio_failed)
            }
        }
    }

    private fun disableBio() {
        BiometricUnlock.disable(this)
        toast(R.string.vault_bio_disabled)
    }

    // ---- 外观 --------------------------------------------------------------

    private fun showSkinPicker() {
        val skins = IconDisguise.Skin.values()
        val labels = skins.map { getString(it.labelRes) }
        val current = skins.indexOf(IconDisguise.current(this))

        SimpleDialog.create(this)
            .title(getString(R.string.vault_skin))
            .items(labels, selected = current) { which ->
                if (IconDisguise.apply(this, skins[which])) {
                    toast(getString(R.string.vault_skin_done, getString(skins[which].labelRes)))
                } else {
                    toast(R.string.vault_skin_failed)
                }
            }
            .show()
    }

    // ---- 会话 --------------------------------------------------------------

    private fun lockAndExit() {
        VaultSession.lock()
        ThumbLoader.clear()
        if (::adapter.isInitialized) adapter.shutdown()
        finish()
    }

    private fun toast(resId: Int) = toast(getString(resId))

    private fun toast(text: CharSequence) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    /** 图片 + 视频都收。Photo Picker 不需要任何读权限 */
    private fun mediaRequest() =
        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)

    companion object {
        const val EXTRA_ID = "id"

        /** 双指累计张开/捏合到这个倍数就变一档列数 */
        private const val STEP = 1.12f
    }
}
