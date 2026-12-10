package com.tools.simplecalculator.update

import com.tools.simplecalculator.BuildConfig
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * 版本清单。
 *
 * 设计前提：清单必须是一个**纯文本小文件**，几十毫秒就能拉完，且不携带任何用户信息。
 * 仓库里的 version.json 就是它。
 */
data class UpdateInfo(
    val versionCode: Int,
    val versionName: String,
    val notes: String,
    val apkUrl: String?,
    val sha256: String?,
    val pageUrl: String
)

/**
 * 检查更新。
 *
 * 为什么不走 GitHub API：
 *   1. api.github.com 在国内经常抽风，而且匿名调用有 60 次/小时的限流；
 *   2. 我们只需要一个静态文件，走 jsDelivr 这类带国内节点的 CDN 最快最稳。
 *
 * 为什么不加 OkHttp：
 *   项目白名单里没有三方网络库（见 build.gradle.kts 的注释）。
 *   这里就是 HttpURLConnection + 6 秒超时 + 最多读 64KB，够用且没有额外攻击面。
 */
object UpdateChecker {

    const val REPO = "linyue404/CalcVault"

    /** 仓库主页，帮助菜单里点"开源仓库"跳这里 */
    const val REPO_URL = "https://github.com/$REPO"

    /** 下载页（永远指向最新 release） */
    const val PAGE_URL = "https://github.com/$REPO/releases/latest"

    /**
     * 按顺序试。第一个是 jsDelivr（有国内节点，通常最快），
     * 后面是 GitHub 自己的几种写法，作为兜底。
     * 只要有一个能通就返回，全都不通才报失败。
     */
    private val MANIFEST_URLS = listOf(
        "https://cdn.jsdelivr.net/gh/$REPO@main/version.json",
        "https://fastly.jsdelivr.net/gh/$REPO@main/version.json",
        "https://raw.githubusercontent.com/$REPO/main/version.json",
        "https://github.com/$REPO/raw/main/version.json"
    )

    private const val MAX_BYTES = 64 * 1024

    /** 有没有比当前安装的版本更新 */
    fun isNewer(info: UpdateInfo): Boolean = info.versionCode > BuildConfig.VERSION_CODE

    /**
     * 同步检查（调用方自己放到 IO 线程）。
     * 全部地址都失败时返回 null —— 调用方据此显示"检查失败"，不要瞎猜。
     */
    fun check(): UpdateInfo? {
        // CDN 会按路径缓存（jsDelivr 的 gh 通道最长能压 12 小时），光靠请求头
        // Cache-Control: no-cache 是拦不住边缘节点的。缓存住旧清单的后果很具体：
        // 里面还是上一次的 sha256，配上刚发的新 APK，校验必然失败，更新直接卡死。
        // 所以每次带一个时间戳查询参数 —— jsDelivr 和 GitHub 都把它算进缓存键。
        val bust = System.currentTimeMillis().toString()
        for (base in MANIFEST_URLS) {
            val url = if (base.contains("?")) "$base&t=$bust" else "$base?t=$bust"
            val text = httpGet(url) ?: continue
            val info = parse(text) ?: continue
            return info
        }
        return null
    }

    private fun parse(text: String): UpdateInfo? = try {
        val o = JSONObject(text)
        val code = o.optInt("versionCode", 0)
        val name = o.optString("versionName", "")
        if (code <= 0 || name.isBlank()) {
            null
        } else {
            UpdateInfo(
                versionCode = code,
                versionName = name,
                notes = o.optString("notes", "").trim(),
                apkUrl = o.optString("apk", "").trim().ifBlank { null },
                sha256 = o.optString("sha256", "").trim().ifBlank { null },
                pageUrl = o.optString("page", PAGE_URL).trim().ifBlank { PAGE_URL }
            )
        }
    } catch (e: Exception) {
        null
    }

    private fun httpGet(url: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 6000
                readTimeout = 8000
                instanceFollowRedirects = true
                requestMethod = "GET"
                setRequestProperty("Accept", "application/json")
                // 清单必须每次都是新的，别被中间层缓存住
                setRequestProperty("Cache-Control", "no-cache")
                useCaches = false
            }
            if (conn.responseCode != 200) return null

            conn.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(4096)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    // 上限保护：万一对面给了一坨东西，不要读爆内存
                    if (total > MAX_BYTES) break
                    out.write(buf, 0, n)
                }
                String(out.toByteArray(), Charsets.UTF_8)
            }
        } catch (e: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }
}
