package com.tools.simplecalculator.update

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.tools.simplecalculator.BuildConfig
import com.tools.simplecalculator.R
import com.tools.simplecalculator.ui.base.SimpleDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 更新相关的全部界面。
 *
 * 放在一个对象里，是因为它要在两个地方被调用：
 *   1. 计算器页的"?" → 检查更新（手动）；
 *   2. 保险箱页 onStart → 自动检查（后台静默查，有新版才弹）。
 *
 * 刻意不在计算器界面弹"发现新版本"：
 *   那等于当着任何拿起手机的人的面说"这个计算器有更新" —— 伪装当场破功。
 *   所以自动弹窗只在用户已经解锁、进到保险箱之后才出现。
 */
object UpdateUi {

    /** "发现新版本"弹窗。onLater 用于记住"这个版本先跳过"。 */
    fun showAvailable(activity: Activity, info: UpdateInfo, onLater: (() -> Unit)? = null) {
        if (activity.isFinishing || activity.isDestroyed) return
        val notes = info.notes.ifBlank { activity.getString(R.string.update_notes_empty) }
        SimpleDialog.create(activity)
            .title(activity.getString(R.string.update_title))
            .message(
                activity.getString(
                    R.string.update_found,
                    info.versionName,
                    BuildConfig.VERSION_NAME,
                    notes
                )
            )
            .positive(activity.getString(R.string.update_go)) { start(activity, info) }
            .negative(activity.getString(R.string.update_later), onLater)
            .show()
    }

    /** "已是最新"弹窗（手动检查时才提示，自动检查不打扰） */
    fun showLatest(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        SimpleDialog.create(activity)
            .title(activity.getString(R.string.update_title))
            .message(activity.getString(R.string.update_latest, BuildConfig.VERSION_NAME))
            .positive(activity.getString(android.R.string.ok))
            .show()
    }

    /** 检查失败（网络不通 / 镜像没同步） */
    fun showFailed(activity: Activity, info: UpdateInfo?) {
        if (activity.isFinishing || activity.isDestroyed) return
        val page = info?.pageUrl ?: UpdateChecker.PAGE_URL
        SimpleDialog.create(activity)
            .title(activity.getString(R.string.update_title))
            .message(activity.getString(R.string.update_failed))
            .positive(activity.getString(R.string.update_open_page)) { openPage(activity, page) }
            .negative(activity.getString(android.R.string.cancel))
            .show()
    }

    private fun start(activity: Activity, info: UpdateInfo) {
        val url = info.apkUrl
        if (url.isNullOrBlank()) {
            // 清单里没给直链（比如 Release 还没上传附件）→ 退到浏览器
            openPage(activity, info.pageUrl)
            return
        }
        if (!UpdateInstaller.canInstall(activity)) {
            showInstallPermission(activity, info)
            return
        }
        downloadAndInstall(activity, info, url)
    }

    private fun showInstallPermission(activity: Activity, info: UpdateInfo) {
        SimpleDialog.create(activity)
            .title(activity.getString(R.string.update_title))
            .message(activity.getString(R.string.update_install_perm))
            .positive(activity.getString(R.string.update_install_perm_go)) {
                UpdateInstaller.openInstallPermission(activity)
            }
            .negative(activity.getString(R.string.update_open_page)) { openPage(activity, info.pageUrl) }
            .show()
    }

    private fun downloadAndInstall(activity: Activity, info: UpdateInfo, url: String) {
        val dlg = SimpleDialog.create(activity)
            .title(activity.getString(R.string.update_title))
            .message(activity.getString(R.string.update_downloading, 0))
            .show()
        val progressText = dlg.findViewById<TextView>(R.id.dMessage)

        val owner = activity as? LifecycleOwner ?: run {
            dlg.dismiss()
            return
        }

        owner.lifecycleScope.launch {
            val file = withContext(Dispatchers.IO) {
                UpdateInstaller.download(activity.applicationContext, url) { percent ->
                    if (percent >= 0) {
                        activity.runOnUiThread {
                            progressText?.text =
                                activity.getString(R.string.update_downloading, percent)
                        }
                    }
                }
            }
            dlg.dismiss()
            if (activity.isFinishing || activity.isDestroyed) return@launch

            if (file == null) {
                toast(activity, R.string.update_install_failed)
                openPage(activity, info.pageUrl)
                return@launch
            }

            // 哈希 + 签名双校验，任何一项不过都不装
            val ok = withContext(Dispatchers.IO) {
                UpdateInstaller.verify(activity.applicationContext, file, info.sha256)
            }
            if (!ok) {
                toast(activity, R.string.update_verify_failed)
                openPage(activity, info.pageUrl)
                return@launch
            }

            if (!UpdateInstaller.install(activity, file)) {
                toast(activity, R.string.update_install_failed)
                openPage(activity, info.pageUrl)
            }
        }
    }

    private fun openPage(activity: Activity, url: String) {
        try {
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: Exception) {
            toast(activity, R.string.update_install_failed)
        }
    }

    private fun toast(activity: Activity, resId: Int) {
        Toast.makeText(activity, resId, Toast.LENGTH_LONG).show()
    }
}
