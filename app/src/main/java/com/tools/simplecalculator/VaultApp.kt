package com.tools.simplecalculator

import android.app.Application
import android.os.StrictMode

/**
 * 全局入口。
 *
 * 这里只做两件事：
 *  1. debug 包打开 StrictMode，尽早暴露“主线程读写文件 / 未关闭的流”这类问题；
 *  2. release 包不做任何初始化（不注册崩溃上报、不启动任何后台线程）——越少初始化越少攻击面。
 */
class VaultApp : Application() {

    override fun onCreate() {
        super.onCreate()

        if (BuildConfig.DEBUG) {
            StrictMode.setVmPolicy(
                StrictMode.VmPolicy.Builder()
                    .detectLeakedClosableObjects()
                    .detectLeakedSqlLiteObjects()
                    .penaltyLog()
                    .build()
            )
            StrictMode.setThreadPolicy(
                StrictMode.ThreadPolicy.Builder()
                    .detectDiskReads()
                    .detectDiskWrites()
                    .penaltyLog()
                    .build()
            )
        }
    }
}
