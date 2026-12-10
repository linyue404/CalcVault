package com.tools.simplecalculator.core

import com.tools.simplecalculator.BuildConfig

/**
 * 唯一允许调用的日志入口。
 *
 * 为什么不用 Log.d 而要用它：
 *  - release 构建里 BuildConfig.DEBUG 是编译期常量 false，R8 会把整个方法体删成空，
 *    连字符串常量都不会进 APK；
 *  - 业务代码里禁止出现任何文件路径、密码、密钥片段，只允许写"阶段名 + 结果码"。
 */
object LogX {

    private const val TAG = "Sys"

    fun d(msg: String) {
        if (BuildConfig.DEBUG) android.util.Log.d(TAG, msg)
    }

    fun e(msg: String, t: Throwable? = null) {
        if (BuildConfig.DEBUG) android.util.Log.e(TAG, msg, t)
    }
}
