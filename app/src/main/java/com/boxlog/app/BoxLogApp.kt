package com.boxlog.app

import android.app.Application
import com.boxlog.app.storage.CrashLog

class BoxLogApp : Application() {

    override fun onCreate() {
        super.onCreate()
        instance = this
        installCrashHandler()
    }

    /**
     * 任何未捕获异常先落盘再交给系统默认处理。
     *
     * 现场设备不一定能连 adb，闪退原因全靠这份栈：下次启动会显示在时间线上。
     */
    private fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            CrashLog.record(this, "未捕获异常 · ${thread.name}", throwable)
            previous?.uncaughtException(thread, throwable)
        }
    }

    companion object {
        lateinit var instance: BoxLogApp
            private set
    }
}
