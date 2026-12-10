package com.tools.simplecalculator.data

import android.content.Context
import java.io.File
import java.util.UUID

/**
 * 私有目录布局。
 *
 * filesDir 只有本 App 的 UID 能读（未 root 的设备上），所以这里只解决两件事：
 *  1. 目录/文件名不出现 vault / photo / secret / lock 这类词（被文件管理器或取证工具
 *     扫到 /data/data/<pkg>/files 时，名字本身就是线索）；
 *  2. 结构稳定，方便后续做"整空间删除"。
 *
 * .s/
 *  ├── k/            密钥环（kr_0.bin / kr_1.bin）
 *  ├── v0/           真空间：<uuid>.c + i.db
 *  └── v1/           假空间：<uuid>.c + i.db
 */
object VaultPaths {

    private const val ROOT = ".s"

    fun root(ctx: Context): File = File(ctx.filesDir, ROOT).also { it.mkdirs() }

    fun keyringDir(ctx: Context): File = File(root(ctx), "k").also { it.mkdirs() }

    fun spaceDir(ctx: Context, spaceId: Int): File =
        File(root(ctx), "v$spaceId").also { it.mkdirs() }

    fun indexFile(ctx: Context, spaceId: Int): File = File(spaceDir(ctx, spaceId), "i.db")

    /** 新条目文件。用 UUID 做名字：不泄露时间、数量、顺序 */
    fun newEntry(ctx: Context, spaceId: Int): File =
        File(spaceDir(ctx, spaceId), UUID.randomUUID().toString() + ".c")
}
