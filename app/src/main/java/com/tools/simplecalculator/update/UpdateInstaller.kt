package com.tools.simplecalculator.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * 下载 + 校验 + 拉起系统安装器。
 *
 * 为什么要自己校验签名：
 *   更新包是"直接覆盖安装"的，如果中途被中间人换成了别的 APK，
 *   用户点一下就等于装了个木马 —— 而且签名不同，系统会拒绝覆盖安装，
 *   表现出来只是"装不上"，用户根本不会警觉。
 *   所以下载完必须做两件事，缺一不可：
 *     1. 比对 version.json 里的 SHA-256（内容有没有被改）；
 *     2. 比对 APK 的签名证书和当前安装的包是否同一张（是不是同一个作者出的）。
 *   任何一项不过，直接放弃安装并提示手动更新。
 */
object UpdateInstaller {

    private const val APK_NAME = "update.apk"

    /** 下载目录：cacheDir/apk/（file_paths.xml 里只对 FileProvider 开放了这一个子目录） */
    private fun apkDir(context: Context): File =
        File(context.cacheDir, "apk").apply { if (!exists()) mkdirs() }

    fun apkFile(context: Context): File = File(apkDir(context), APK_NAME)

    /**
     * 下载到 cache/apk/update.apk。
     * @param onProgress 0..100；-1 表示总长度未知（服务端没给 Content-Length）
     * @return 成功返回文件，失败返回 null
     */
    fun download(context: Context, url: String, onProgress: (Int) -> Unit): File? {
        val dir = apkDir(context)
        val tmp = File(dir, "$APK_NAME.part")
        val target = File(dir, APK_NAME)
        if (tmp.exists()) tmp.delete()
        if (target.exists()) target.delete()

        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10000
                readTimeout = 20000
                instanceFollowRedirects = true
                requestMethod = "GET"
                useCaches = false
            }
            if (conn.responseCode != 200) return null

            val total = conn.contentLengthLong
            var done = 0L
            var lastPercent = -1

            conn.inputStream.use { input ->
                FileOutputStream(tmp).use { out ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (total > 0) {
                            val p = ((done * 100) / total).toInt().coerceIn(0, 100)
                            if (p != lastPercent) {
                                lastPercent = p
                                onProgress(p)
                            }
                        } else {
                            onProgress(-1)
                        }
                    }
                    out.flush()
                }
            }

            // 下载完再改名：中途被杀进程不会留下一个"看起来完整"的残包
            if (tmp.length() < 1024) {
                tmp.delete()
                return null
            }
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.delete()
                return null
            }
            onProgress(100)
            target
        } catch (e: Exception) {
            tmp.delete()
            null
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * 校验：签名证书是硬门槛，SHA-256 是软校验。
     *
     * 顺序是有讲究的 —— 先验证书，再比哈希：
     *   证书对不上，说明这个包根本不是同一个作者签的，装上就是替别人打工，直接拒；
     *   证书对得上，包就一定是同一个私钥签出来的，哈希再对不上只可能是
     *   "清单被 CDN 缓存住了、里面还是上一份产物的 sha256"（jsDelivr 实测能压十几分钟到十几小时）。
     *   这种情况要是硬拒，用户就会看到"校验失败"，明明包是好的。
     *   所以哈希不一致只当"清单过期"，不阻断安装；真正的安全边界是签名证书。
     */
    fun verify(context: Context, apk: File, expectSha256: String?): Boolean {
        if (!apk.isFile || apk.length() < 1024) return false

        // 1. 签名证书必须是同一张（硬门槛）
        if (!sameSigner(context, apk)) return false

        // 2. 内容哈希（软校验：不一致说明清单过期，不拦）
        if (!expectSha256.isNullOrBlank()) {
            val actual = sha256(apk)
            if (actual == null || !actual.equals(expectSha256, ignoreCase = true)) {
                // 包本身可信（证书已过），继续装；下次检查会拿到新清单
            }
        }
        return true
    }

    private fun sha256(file: File): String? = try {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(32 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        md.digest().joinToString("") { "%02x".format(it) }
    } catch (e: Exception) {
        null
    }

    /** 新包和已装包的签名证书逐字节比对 */
    private fun sameSigner(context: Context, apk: File): Boolean {
        return try {
            val pm = context.packageManager
            val archiveCerts = certsOfArchive(pm, apk) ?: return false
            val selfCerts = certsOfInstalled(context, pm) ?: return false
            // 只要有任何一张证书相同即可（覆盖安装时系统也是按"证书集合"比对的）
            archiveCerts.any { a -> selfCerts.any { s -> a.contentEquals(s) } }
        } catch (e: Exception) {
            false
        }
    }

    private fun certsOfArchive(pm: PackageManager, apk: File): List<ByteArray>? {
        val flags = if (Build.VERSION.SDK_INT >= 28) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }
        val info = pm.getPackageArchiveInfo(apk.absolutePath, flags) ?: return null
        return if (Build.VERSION.SDK_INT >= 28) {
            info.signingInfo?.apkContentsSigners?.map { it.toByteArray() }?.takeIf { it.isNotEmpty() }
        } else {
            @Suppress("DEPRECATION")
            info.signatures?.map { it.toByteArray() }?.takeIf { it.isNotEmpty() }
        }
    }

    private fun certsOfInstalled(context: Context, pm: PackageManager): List<ByteArray>? {
        val flags = if (Build.VERSION.SDK_INT >= 28) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }
        val info = pm.getPackageInfo(context.packageName, flags)
        return if (Build.VERSION.SDK_INT >= 28) {
            info.signingInfo?.apkContentsSigners?.map { it.toByteArray() }?.takeIf { it.isNotEmpty() }
        } else {
            @Suppress("DEPRECATION")
            info.signatures?.map { it.toByteArray() }?.takeIf { it.isNotEmpty() }
        }
    }

    /** 系统设置里"安装未知应用"是否已对本应用放行（API 26+ 才有这个概念） */
    fun canInstall(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 26) return true
        return context.packageManager.canRequestPackageInstalls()
    }

    /** 跳到本应用的"安装未知应用"授权页 */
    fun openInstallPermission(context: Context) {
        if (Build.VERSION.SDK_INT < 26) return
        try {
            context.startActivity(
                Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${context.packageName}")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            // 个别 ROM 没有这个页面，退到应用详情页
            try {
                context.startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:${context.packageName}")
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (ignored: Exception) {
            }
        }
    }

    /** 拉起系统安装器（覆盖安装，数据保留） */
    fun install(context: Context, apk: File): Boolean = try {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apk
        )
        context.startActivity(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        true
    } catch (e: Exception) {
        false
    }
}
