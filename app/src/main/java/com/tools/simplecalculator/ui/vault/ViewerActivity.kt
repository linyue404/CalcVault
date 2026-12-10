package com.tools.simplecalculator.ui.vault

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.tools.simplecalculator.R
import com.tools.simplecalculator.crypto.CvFileReader
import com.tools.simplecalculator.data.ExportFlow
import com.tools.simplecalculator.data.PhotoImporter
import com.tools.simplecalculator.data.VaultEntry
import com.tools.simplecalculator.data.VaultIndex
import com.tools.simplecalculator.data.VaultPaths
import com.tools.simplecalculator.databinding.ActivityViewerBinding
import com.tools.simplecalculator.media.OpenCache
import com.tools.simplecalculator.media.SecureBitmapLoader
import com.tools.simplecalculator.media.VideoCache
import com.tools.simplecalculator.security.VaultSession
import com.tools.simplecalculator.ui.base.EdgeToEdge
import com.tools.simplecalculator.ui.base.SecureActivity
import com.tools.simplecalculator.ui.note.NoteEditorActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 大图 / 视频浏览。同样继承 SecureActivity —— 这里是最不该被截屏的界面。
 *
 * 图片只在内存里解密成 Bitmap，不落任何临时文件；退出即释放。
 * 视频必须落一个临时文件（MediaPlayer 不吃 InputStream），规则见 VideoCache。
 *
 * 画面比例与手势：
 *   图片 = ZoomImageView，视频 = ZoomTextureView，两者都是"原始比例 fit 为基准，
 *   双指缩放 / 单指拖动 / 双指旋转 90° 步进"。不再提供"适应/铺满"按钮：
 *   铺满靠手指放大就行，按钮那套是死的。
 */
class ViewerActivity : SecureActivity() {

    private lateinit var binding: ActivityViewerBinding
    private var entryId: String = ""
    private var entry: VaultEntry? = null
    private var busy = false

    /** 视频临时明文文件；退出/销毁必删 */
    private var tempVideo: File? = null
    /** 纹理还没就绪时先存着，等 onSurfaceTextureAvailable 再起播放器 */
    private var pendingVideo: File? = null
    /** 音频播放器 */
    private var player: MediaPlayer? = null
    private var playing = false
    private var audioPrepared = false
    private var audioDuration = 0

    /** 视频播放器（TextureView 方案，见 playVideo 注释） */
    private var vPlayer: MediaPlayer? = null
    private var videoDuration = 0
    private var videoPrepared = false
    private val uiHandler = Handler(Looper.getMainLooper())

    private val ticker = object : Runnable {
        override fun run() {
            syncVideoProgress()
            syncAudioProgress()
            if (videoPrepared || audioPrepared) uiHandler.postDelayed(this, 400)
        }
    }

    /** 播放中控制条自动收起；暂停时不动，否则用户找不到进度条 */
    private val autoHide = object : Runnable {
        override fun run() {
            if (vPlayer?.isPlaying == true) hideBars()
        }
    }

    /**
     * 兜底：个别机型/编码迟迟不给 videoWidth，画面会一直藏着（黑屏）。
     * 900ms 后无论如何都放出来 —— 比例可能不完美，但总比什么都没有强。
     */
    private val revealFallback = Runnable {
        if (::binding.isInitialized) binding.video.revealFirstFrame()
    }

    /** 临时打开的明文文件（交给外部 App 的那种） */
    private var tempOpen: File? = null

    /** 当前空间全部条目（与网格同序：importedAt 倒序），左右滑动靠它找上/下一张 */
    private var entries: List<VaultEntry> = emptyList()

    // 横滑翻页的手势跟踪：只在"原始比例 + 单指 + 够快够远"时切图
    private var swipeDownX = 0f
    private var swipeDownY = 0f
    private var swipeDownAt = 0L
    private var swipeMulti = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) exportCurrent() else toast(R.string.vault_export_no_perm)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (!VaultSession.isUnlocked) {
            finish()
            return
        }

        binding = ActivityViewerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        EdgeToEdge.pad(binding.root)

        entryId = intent.getStringExtra(VaultActivity.EXTRA_ID).orEmpty()

        binding.image.setOnClickListener { toggleBars() }
        binding.video.onTap = { toggleBars() }
        // 手势挂在 stage 上：stage 是全屏且不参与变换的，
        // 这样 contain 缩放留出的黑边区域也能接住捏合与点按。
        binding.videoStage.setOnTouchListener { _, ev ->
            binding.video.handleTouch(ev)
            true
        }

        // 纹理回调只挂一次。onSurfaceTextureUpdated 是唯一"新帧真的画上去了"的信号，
        // 用它把画面放出来，才不会在切视频时先闪一下旧视频的拉伸残帧。
        binding.video.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                pendingVideo?.let { startPlayer(it) }
            }

            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) = Unit

            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                releasePlayer()
                return true
            }

            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {
                if (binding.video.hasVideoSize()) binding.video.revealFirstFrame()
            }
        }
        binding.btnRemove.setOnClickListener { remove() }
        binding.btnExport.setOnClickListener { requestExport() }
        binding.btnPlay.setOnClickListener { toggleAudio() }
        binding.btnOpen.setOnClickListener { openWith() }
        binding.btnPlayPause.setOnClickListener { toggleVideoPlay() }

        binding.seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser || !videoPrepared) return
                val mp = vPlayer ?: return
                val ms = videoDuration.toLong() * progress / sb.max
                runCatching { mp.seekTo(ms.toInt()) }
            }

            override fun onStartTrackingTouch(sb: SeekBar) {
                uiHandler.removeCallbacks(autoHide)
            }

            override fun onStopTrackingTouch(sb: SeekBar) {
                scheduleAutoHide()
            }
        })

        binding.seekAudio.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser || !audioPrepared) return
                val mp = player ?: return
                val ms = audioDuration.toLong() * progress / sb.max
                runCatching { mp.seekTo(ms.toInt()) }
            }

            override fun onStartTrackingTouch(sb: SeekBar) = Unit
            override fun onStopTrackingTouch(sb: SeekBar) = Unit
        })

        load()
    }

    override fun onStart() {
        super.onStart()
        if (VaultSession.isExpired()) {
            VaultSession.lock()
            finish()
        }
    }

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        VaultSession.touch()
        // 只旁听，不拦截：图片/视频自己的缩放拖动照常收到事件，
        // 这里仅在"未放大 + 单指横向快划"时切上/下一张
        if (::binding.isInitialized) trackSwipe(ev)
        return super.dispatchTouchEvent(ev)
    }

    private fun trackSwipe(ev: android.view.MotionEvent) {
        when (ev.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> {
                swipeDownX = ev.x
                swipeDownY = ev.y
                swipeDownAt = ev.eventTime
                swipeMulti = false
            }

            android.view.MotionEvent.ACTION_POINTER_DOWN -> swipeMulti = true

            android.view.MotionEvent.ACTION_UP -> {
                if (swipeMulti) return
                if (!atFitScale()) return
                val dx = ev.x - swipeDownX
                val dy = ev.y - swipeDownY
                val dt = (ev.eventTime - swipeDownAt).coerceAtLeast(1L)
                val w = resources.displayMetrics.widthPixels
                // 距离够（>18% 屏宽）或甩得够快（>900dp/s），且明显是横向
                val fast = kotlin.math.abs(dx) / dt > 0.9f
                if (kotlin.math.abs(dx) < w * 0.18f && !fast) return
                if (kotlin.math.abs(dx) < w * 0.10f) return
                if (kotlin.math.abs(dx) < kotlin.math.abs(dy) * 1.4f) return
                // 手势是在 dispatch 过程中判出来的，切页要等这一轮事件走完再动视图
                val delta = if (dx < 0f) 1 else -1
                binding.root.post { switchTo(delta) }
            }
        }
    }

    /** 当前画面是否处于原始比例（没被放大）——放大后横滑应该是拖图，不是翻页 */
    private fun atFitScale(): Boolean = when {
        binding.image.visibility == View.VISIBLE -> binding.image.currentScale() <= 1.02f
        binding.videoStage.visibility == View.VISIBLE -> binding.video.currentScale() <= 1.02f
        else -> false
    }

    /** delta = +1 下一张，-1 上一张（按网格顺序，最新在前） */
    private fun switchTo(delta: Int) {
        if (entries.isEmpty()) return
        val idx = entries.indexOfFirst { it.id == entryId }
        if (idx < 0) return
        val next = idx + delta
        if (next !in entries.indices) {
            // 到头了给个轻提示，不要静默无反应让人以为卡了
            toast(if (delta > 0) R.string.vault_last_one else R.string.vault_first_one)
            return
        }
        open(entries[next].id)
    }

    /** 切到指定条目：先把上一个的播放器/临时文件/缩放状态全清掉，再走一遍 load 流程 */
    private fun open(id: String) {
        entryId = id
        entry = null
        releaseVideo()
        releaseAudio()
        binding.image.reset()
        // 上一屏就是图：旧图继续垫底，新位图贴上才算换页（不黑一下再亮）。
        // 上一屏是视频/便签：那张图早就过期了，留着反而会闪一张不相干的画面，必须清掉。
        if (binding.image.visibility != View.VISIBLE) {
            binding.image.setImageDrawable(null)
            binding.image.visibility = View.GONE
        }
        binding.videoStage.visibility = View.GONE
        binding.video.resetView()
        binding.panel.visibility = View.GONE
        binding.btnOpen.visibility = View.GONE
        binding.videoCtl.visibility = View.GONE
        binding.audioCtl.visibility = View.GONE
        binding.bar.visibility = View.GONE
        binding.progress.visibility = View.GONE
        load()
    }

    private fun load() {
        if (entryId.isEmpty()) {
            finish()
            return
        }

        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                runCatching {
                    val spaceId = VaultSession.spaceId
                    val index = VaultIndex(VaultPaths.indexFile(this@ViewerActivity, spaceId))
                    val e = index.find(entryId)
                    // 翻页只在图片/视频之间走：便签和音频点开是另一个面板，混进来很怪
                    val all = index.all().filter { it.isImage || it.isVideo }
                    val f = File(VaultPaths.spaceDir(this@ViewerActivity, spaceId), "$entryId.c")
                    val file: File? = if (f.isFile) f else null
                    Triple<VaultEntry?, File?, List<VaultEntry>>(e, file, all)
                }.getOrNull()
            }

            val e = loaded?.first
            val file = loaded?.second
            loaded?.third?.let { entries = it }
            if (e == null || file == null) {
                finish()
                return@launch
            }
            entry = e

            when {
                e.isVideo -> playVideo(file)
                e.isImage -> showImage(file)
                else -> showPlain(e, file)
            }
        }
    }

    private fun showImage(file: File) {
        lifecycleScope.launch {
            val bmp = withContext(Dispatchers.IO) {
                runCatching {
                    val spaceId = VaultSession.spaceId
                    CvFileReader.open(file, spaceId, VaultSession.requireKey()).use { reader ->
                        SecureBitmapLoader.decode(reader, MAX_DIM)
                    }
                }.getOrNull()
            }
            if (bmp == null) {
                finish()
                return@launch
            }
            binding.image.visibility = View.VISIBLE
            // 新位图直接贴上：上一步没有清空旧图，所以这里是"换纸"而不是"先黑一下再亮"
            binding.image.setImageBitmap(bmp)
            showBars()
        }
    }

    /**
     * 视频：解密到 cacheDir 临时文件 → TextureView 播放 → 退出删除。
     * 解密期间显示转圈（视频几百 MB，不可能瞬间完成，必须给用户反馈）。
     */
    private fun playVideo(file: File) {
        binding.progress.visibility = View.VISIBLE
        val e = entry

        lifecycleScope.launch {
            val tmp = withContext(Dispatchers.IO) {
                runCatching {
                    val target = VideoCache.newFile(this@ViewerActivity, videoExt(e))
                    CvFileReader.open(file, VaultSession.spaceId, VaultSession.requireKey())
                        .use { reader ->
                            reader.openStream().use { input ->
                                target.outputStream().use { out -> input.copyTo(out, 256 * 1024) }
                            }
                        }
                    target
                }.getOrNull()
            }

            if (isFinishing) {
                tmp?.delete()
                return@launch
            }
            if (tmp == null) {
                binding.progress.visibility = View.GONE
                toast(R.string.vault_video_failed)
                finish()
                return@launch
            }

            tempVideo = tmp
            binding.image.visibility = View.GONE
            binding.videoStage.visibility = View.VISIBLE

            // TextureView 必须先有 SurfaceTexture 才能挂 Surface。
            // 页面刚起来时纹理往往还没就绪，所以两条路都要覆盖。
            val tv = binding.video
            if (tv.isAvailable) {
                startPlayer(tmp)
            } else {
                // 纹理还没就绪：先记下来，等 onSurfaceTextureAvailable 再起播放器
                pendingVideo = tmp
            }
        }
    }

    /**
     * 真正的播放器。
     *
     * 为什么不用 VideoView：它内部是 SurfaceView，而本页是 FLAG_SECURE 窗口。
     * 带安全标记的窗口会禁用 SurfaceView 的硬件叠加层，解码器明明在出帧，
     * 屏幕上却只有黑色 —— 声音正常、进度正常、就是没画面，正是这个症状。
     * TextureView 是普通 View，画面经 GPU 合成进窗口，既受 FLAG_SECURE 保护又能显示。
     */
    private fun startPlayer(file: File) {
        pendingVideo = null
        releasePlayer()
        val st = binding.video.surfaceTexture ?: return

        val mp = MediaPlayer()
        vPlayer = mp
        try {
            mp.setDataSource(file.absolutePath)
            mp.setSurface(Surface(st))
            mp.setOnPreparedListener { player ->
                videoPrepared = true
                videoDuration = player.duration.coerceAtLeast(0)
                val vw = player.videoWidth
                val vh = player.videoHeight
                // 视频原始尺寸交给 ZoomTextureView，它自己算 contain 基准
                binding.video.setVideoSize(vw, vh)
                binding.progress.visibility = View.GONE
                binding.videoCtl.visibility = View.VISIBLE
                binding.audioCtl.visibility = View.GONE
                binding.bar.visibility = View.VISIBLE
                player.start()
                binding.btnPlayPause.text = "⏸"
                uiHandler.removeCallbacks(revealFallback)
                uiHandler.postDelayed(revealFallback, 900L)
                uiHandler.removeCallbacks(ticker)
                uiHandler.post(ticker)
                // 必须在 start() 之后再 showBars：自动收起是按 isPlaying 判断的，
                // 顺序反了会排不上定时器，控制条就永远不收
                showBars()
            }
            mp.setOnVideoSizeChangedListener { _, w, h -> binding.video.setVideoSize(w, h) }
            mp.setOnCompletionListener {
                binding.btnPlayPause.text = "▶"
                syncVideoProgress()
                showBars()
            }
            mp.setOnErrorListener { _, what, extra ->
                binding.progress.visibility = View.GONE
                showVideoFallback(entry, what, extra)
                true
            }
            mp.prepareAsync()
        } catch (t: Throwable) {
            showVideoFallback(entry, -1, -1)
        }
    }

    private fun toggleVideoPlay() {
        val mp = vPlayer ?: return
        if (!videoPrepared) return
        runCatching {
            if (mp.isPlaying) {
                mp.pause()
                binding.btnPlayPause.text = "▶"
                showBars()
            } else {
                mp.start()
                binding.btnPlayPause.text = "⏸"
                scheduleAutoHide()
            }
        }
    }

    private fun syncVideoProgress() {
        val mp = vPlayer ?: return
        if (!videoPrepared) return
        val pos = runCatching { mp.currentPosition }.getOrDefault(0)
        val dur = if (videoDuration > 0) videoDuration else 1
        binding.seek.progress = (pos.toLong() * binding.seek.max / dur).toInt()
            .coerceIn(0, binding.seek.max)
        binding.tvTime.text = clock(pos) + " / " + clock(videoDuration)
    }

    private fun syncAudioProgress() {
        val mp = player ?: return
        if (!audioPrepared) return
        val pos = runCatching { mp.currentPosition }.getOrDefault(0)
        val dur = if (audioDuration > 0) audioDuration else 1
        binding.seekAudio.progress = (pos.toLong() * binding.seekAudio.max / dur).toInt()
            .coerceIn(0, binding.seekAudio.max)
        binding.tvAudioTime.text = clock(pos) + " / " + clock(audioDuration)
    }

    private fun clock(ms: Int): String {
        val total = (ms / 1000).coerceAtLeast(0)
        val m = total / 60
        val sec = total % 60
        return String.format(java.util.Locale.US, "%02d:%02d", m, sec)
    }

    private fun releasePlayer() {
        uiHandler.removeCallbacks(ticker)
        uiHandler.removeCallbacks(autoHide)
        uiHandler.removeCallbacks(revealFallback)
        videoPrepared = false
        runCatching { vPlayer?.stop() }
        runCatching { vPlayer?.release() }
        vPlayer = null
        videoDuration = 0
        if (::binding.isInitialized) {
            binding.videoCtl.visibility = View.GONE
            binding.video.resetView()
        }
    }

    /** 视频播不了时的兜底：复用面板，给出错误码和"用其他应用打开" */
    private fun showVideoFallback(e: VaultEntry?, what: Int, extra: Int) {
        if (e == null) return
        binding.videoStage.visibility = View.GONE
        binding.image.visibility = View.GONE
        binding.panel.visibility = View.VISIBLE
        binding.panelGlyph.text = "▶"
        binding.panelTitle.text = runCatching { getString(R.string.vault_video_unplayable) }
            .getOrDefault("视频")
        binding.panelInfo.text = getString(R.string.vault_video_failed_code, what, extra)
        binding.bottomPanel.visibility = View.VISIBLE
        binding.audioCtl.visibility = View.GONE
        binding.bar.visibility = View.VISIBLE
        binding.btnOpen.visibility = View.VISIBLE
        releasePlayer()
    }

    /** 视频容器扩展名：按 mime 定，猜不到就给 mp4 */
    private fun videoExt(e: VaultEntry?): String = when {
        e == null -> "mp4"
        e.mime.startsWith("video/quicktime") -> "mov"
        e.mime.startsWith("video/3gpp") -> "3gp"
        e.mime.startsWith("video/webm") -> "webm"
        e.mime.startsWith("video/x-matroska") -> "mkv"
        else -> "mp4"
    }

    // ---- 音频 / 普通文件 ---------------------------------------------------

    /** 音频和文档不解码、不预览：给符号、名字、大小，再给"播放"/"用其他应用打开" */
    private fun showPlain(e: VaultEntry, file: File) {
        binding.image.visibility = View.GONE
        binding.videoStage.visibility = View.GONE
        binding.panel.visibility = View.VISIBLE
        binding.panelGlyph.text = if (e.isAudio) "♪" else "▤"

        binding.panelInfo.text = formatSize(e.size)
        binding.bottomPanel.visibility = View.VISIBLE
        binding.bar.visibility = View.VISIBLE

        if (e.isAudio) {
            binding.audioCtl.visibility = View.VISIBLE
            binding.videoCtl.visibility = View.GONE
            binding.btnOpen.visibility = View.GONE
        } else {
            binding.audioCtl.visibility = View.GONE
            binding.btnOpen.visibility = View.VISIBLE
        }

        lifecycleScope.launch {
            val name = withContext(Dispatchers.IO) {
                runCatching {
                    PhotoImporter(this@ViewerActivity, VaultSession.spaceId, VaultSession.requireKey())
                        .readName(e)
                }.getOrNull()
            }
            binding.panelTitle.text = name ?: if (e.isAudio) "音频" else "文件"
        }
    }

    private fun toggleAudio() {
        val e = entry ?: return
        if (player == null) {
            prepareAudio(e) { mp -> mp.start(); playing = true; renderPlayButton() }
            return
        }
        val mp = player ?: return
        if (mp.isPlaying) {
            mp.pause()
            playing = false
        } else {
            mp.start()
            playing = true
        }
        renderPlayButton()
    }

    private fun renderPlayButton() {
        binding.btnPlay.text = if (playing) "⏸" else "▶"
        binding.btnPlay.contentDescription =
            getString(if (playing) R.string.vault_audio_pause else R.string.vault_audio_play)
        if (playing) {
            uiHandler.removeCallbacks(ticker)
            uiHandler.post(ticker)
        }
    }

    private fun prepareAudio(e: VaultEntry, onReady: (MediaPlayer) -> Unit) {
        binding.progress.visibility = View.VISIBLE
        lifecycleScope.launch {
            val tmp = decryptTo(OpenCache.newFile(this@ViewerActivity, extensionOf(e)))
            binding.progress.visibility = View.GONE
            if (tmp == null) {
                toast(R.string.vault_open_failed)
                return@launch
            }
            tempOpen?.delete()
            tempOpen = tmp
            runCatching {
                MediaPlayer().apply {
                    setDataSource(tmp.absolutePath)
                    setOnCompletionListener {
                        playing = false
                        renderPlayButton()
                        syncAudioProgress()
                    }
                    prepare()
                }
            }.onSuccess { mp ->
                player = mp
                audioPrepared = true
                audioDuration = runCatching { mp.duration }.getOrDefault(0)
                binding.seekAudio.max = 1000
                onReady(mp)
                renderPlayButton()
                syncAudioProgress()
            }.onFailure { toast(R.string.vault_open_failed) }
        }
    }

    /** 解密成临时明文文件（扩展名保留，外部 App 靠它认类型） */
    private suspend fun decryptTo(target: File): File? = withContext(Dispatchers.IO) {
        runCatching {
            val e = entry ?: return@runCatching null
            val spaceId = VaultSession.spaceId
            val src = File(VaultPaths.spaceDir(this@ViewerActivity, spaceId), "${e.id}.c")
            CvFileReader.open(src, spaceId, VaultSession.requireKey()).use { reader ->
                reader.openStream().use { input ->
                    target.outputStream().use { out -> input.copyTo(out, 256 * 1024) }
                }
            }
            target
        }.getOrNull()
    }

    private fun openWith() {
        val e = entry ?: return
        lifecycleScope.launch {
            val tmp = decryptTo(OpenCache.newFile(this@ViewerActivity, extensionOf(e))) ?: run {
                toast(R.string.vault_open_failed)
                return@launch
            }
            tempOpen?.delete()
            tempOpen = tmp
            val uri: Uri = runCatching {
                FileProvider.getUriForFile(this@ViewerActivity, "$packageName.fileprovider", tmp)
            }.getOrNull() ?: run {
                toast(R.string.vault_open_failed)
                return@launch
            }
            // mime 是按容器 ftyp 嗅探出来的，个别文件跟真实编码对不上。视频统一交
            // video/* 让系统自己嗅探，比拿一个可能不准的 mime 去匹配 Activity 稳得多，
            // 也避免"有视频播放器却提示没有应用可打开"。
            val viewType = if (e.mime.startsWith("video/")) "video/*" else e.mime
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, viewType)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            runCatching { startActivity(intent) }
                .onFailure { toast(R.string.vault_open_failed) }
        }
    }

    private fun extensionOf(e: VaultEntry): String = when {
        e.mime.startsWith("audio/mpeg") -> "mp3"
        e.mime.startsWith("audio/mp4") || e.mime.startsWith("audio/aac") -> "m4a"
        e.mime.startsWith("audio/") -> "audio"
        e.mime.contains("pdf") -> "pdf"
        e.mime.contains("zip") -> "zip"
        e.mime.contains("text/plain") -> "txt"
        e.mime.startsWith("video/") -> "mp4"
        else -> "bin"
    }

    private fun formatSize(bytes: Long): String = when {
        bytes >= 1024L * 1024L -> String.format(java.util.Locale.US, "%.1f MB", bytes / 1048576.0)
        bytes >= 1024L -> String.format(java.util.Locale.US, "%.0f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

    private fun remove() {
        val e = entry ?: return
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    PhotoImporter(this@ViewerActivity, VaultSession.spaceId, VaultSession.requireKey())
                        .deleteEntry(e)
                }.getOrDefault(false)
            }
            if (ok) {
                ThumbLoader.evict(entryId)
                finish()
            }
        }
    }

    // ---- 导出 --------------------------------------------------------------

    private fun requestExport() {
        if (ExportFlow.needsLegacyPermission() &&
            ContextCompat.checkSelfPermission(
                this, Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            permissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            return
        }
        exportCurrent()
    }

    private fun exportCurrent() {
        val e = entry ?: return
        if (busy) return
        busy = true

        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    val spaceId = VaultSession.spaceId
                    val file = File(VaultPaths.spaceDir(this@ViewerActivity, spaceId), "${e.id}.c")
                    val report = ExportFlow.export(
                        this@ViewerActivity,
                        listOf(
                            ExportFlow.Item(
                                file = file,
                                spaceId = spaceId,
                                vaultKey = VaultSession.requireKey(),
                                mime = e.mime
                            )
                        )
                    )
                    report.exported > 0
                }.getOrDefault(false)
            }
            busy = false
            toast(if (ok) R.string.vault_export_done_one else R.string.vault_export_failed)
        }
    }

    // ---- 控制条显隐 --------------------------------------------------------

    /**
     * 点一下画面：控制条显示 ↔ 隐藏。
     *
     * 之前的 bug 是这里只切了 bar（导出/移除），没切 videoCtl（播放/进度），
     * 于是进度条一旦出现就再也不消失。
     */
    private fun toggleBars() {
        if (binding.bottomPanel.visibility == View.VISIBLE) hideBars() else showBars()
    }

    private fun showBars() {
        binding.bottomPanel.visibility = View.VISIBLE
        scheduleAutoHide()
    }

    private fun hideBars() {
        binding.bottomPanel.visibility = View.GONE
        uiHandler.removeCallbacks(autoHide)
    }

    private fun scheduleAutoHide() {
        uiHandler.removeCallbacks(autoHide)
        if (vPlayer?.isPlaying == true) uiHandler.postDelayed(autoHide, AUTO_HIDE_MS)
    }

    private fun toast(resId: Int) = toast(getString(resId))

    private fun toast(text: CharSequence) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    override fun onStop() {
        super.onStop()
        // 切后台立刻停播：避免锁屏后还在出声
        if (::binding.isInitialized) {
            runCatching { if (vPlayer?.isPlaying == true) vPlayer?.pause() }
        }
        if (isFinishing) {
            ThumbLoader.evict(entryId)
            if (::binding.isInitialized) binding.image.setImageDrawable(null)
            releaseVideo()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        releaseVideo()
        releaseAudio()
    }

    private fun releaseAudio() {
        uiHandler.removeCallbacks(ticker)
        runCatching { player?.stop() }
        runCatching { player?.release() }
        player = null
        playing = false
        audioPrepared = false
        audioDuration = 0
        tempOpen?.delete()
        tempOpen = null
    }

    private fun releaseVideo() {
        pendingVideo = null
        releasePlayer()
        tempVideo?.delete()
        tempVideo = null
    }

    private companion object {
        const val MAX_DIM = 2048
        const val AUTO_HIDE_MS = 3500L
    }
}
