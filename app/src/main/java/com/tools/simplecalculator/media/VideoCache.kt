package com.tools.simplecalculator.media

import android.content.Context
import java.io.File
import java.util.UUID

/**
 * 视频播放用的临时明文目录。
 *
 * 这是整个 App 里唯一"明文落盘"的地方，所以规则写死在这里，别处不要自己 new File：
 *  1. 只在 cacheDir 下（应用私有、不被 MediaStore 索引、相册扫不到）；
 *  2. 文件名随机，不含任何业务含义；
 *  3. 播放结束立刻删，App 每次进入保险箱再扫一遍兜底。
 *
 * 为什么不边解密边喂给 MediaPlayer：
 *  MediaPlayer/VideoView 只吃文件路径或 content uri，不吃自定义 InputStream。
 *  要做真流式得自己实现 MediaDataSource（API 23+），那需要把整个 CVF 分块解密
 *  随机寻址实现一遍，出错概率远大于收益 —— 一个视频文件的生命周期只有几十秒，
 *  而它落在的地方是别的 App 根本读不到的目录。
 */
object VideoCache {

    private const val DIR = "play"

    private fun dir(context: Context): File = File(context.cacheDir, DIR).apply { mkdirs() }

    /**
     * 扩展名必须跟真实容器一致。
     * 系统播放器虽然多数时候靠嗅探识别，但部分 OEM 的 MediaPlayer 会先看后缀，
     * 把 .mov/.3gp 命名成 .mp4 就是"文件在、打不开"的来源之一。
     */
    fun newFile(context: Context, ext: String = "mp4"): File =
        File(dir(context), "p_" + UUID.randomUUID().toString().replace("-", "") + "." + ext)

    fun purge(context: Context) {
        runCatching { dir(context).listFiles()?.forEach { it.delete() } }
    }
}
