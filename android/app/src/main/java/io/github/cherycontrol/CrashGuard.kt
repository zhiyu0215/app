package io.github.cherycontrol

import android.content.Context
import java.io.File

/**
 * 上一轮启动崩了要留下证据，不然只能靠猜。
 * 只写本机文件（filesDir/crash/last.txt），不上报、不含任何账号信息。
 */
object CrashGuard {
    private fun file(context: Context)=File(File(context.filesDir,"crash"),"last.txt")

    fun install(context: Context) {
        val app=context.applicationContext
        val previous=Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler {thread,error->
            runCatching {
                val target=file(app)
                target.parentFile?.mkdirs()
                target.writeText(
                    buildString {
                        appendLine("time="+java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss",java.util.Locale.US).format(java.util.Date()))
                        appendLine("thread="+thread.name)
                        appendLine("device="+android.os.Build.MANUFACTURER+" "+android.os.Build.MODEL+" / API "+android.os.Build.VERSION.SDK_INT)
                        appendLine("app="+runCatching {app.packageManager.getPackageInfo(app.packageName,0).versionName}.getOrNull())
                        appendLine()
                        appendLine(error.stackTraceToString().take(16_000))
                    }
                )
            }
            previous?.uncaughtException(thread,error)
        }
    }

    /** 上次运行留下的崩溃记录；读取后由调用方决定是否清除。 */
    fun last(context: Context): String?=runCatching {
        file(context).takeIf {it.isFile && it.length()>0}?.readText()?.takeIf {it.isNotBlank()}
    }.getOrNull()

    fun clear(context: Context) {runCatching {file(context).delete()}}
}
