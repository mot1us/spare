package io.github.mot1us.spare

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import java.io.File
import java.util.Locale

/**
 * How Spare last closed, for Settings › About Spare › Performance report: a crash, the system reclaiming memory, or a
 * screen that stopped answering. Android keeps the reasons; Spare adds where its own code was in a crash. Kept on this
 * TV, bounded, and never sent anywhere. Exception messages are left out, as they can hold a stream address.
 */
internal object LastExit {
    private const val FILE = "last-crash.txt"
    private const val LIMIT = 4000
    private var installed = false

    /** Notes a crash before Android handles it as usual. */
    fun install(context: Context) {
        if (installed) return
        installed = true
        val file = File(context.filesDir, FILE); val next = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, failure ->
            try { file.writeText("${System.currentTimeMillis()}\nSpare ${BuildConfig.VERSION_NAME} · thread ${thread.name.take(40)}\n${describe(failure)}") } catch (_: Throwable) {}
            next?.uncaughtException(thread, failure)
        }
    }

    /** Exception classes and stack frames only. */
    fun describe(failure: Throwable): String {
        val lines = ArrayList<String>(); var cause: Throwable? = failure; var depth = 0
        while (cause != null && depth++ < 4) {
            lines += (if (depth > 1) "caused by " else "") + cause.javaClass.name
            lines += cause.stackTrace.take(14).map { "  ${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
            cause = cause.cause.takeIf { it !== cause }
        }
        return lines.joinToString("\n").take(LIMIT)
    }

    fun reason(code: Int) = when (code) {
        ApplicationExitInfo.REASON_CRASH -> "crash"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "crash in native code"
        ApplicationExitInfo.REASON_ANR -> "stopped answering"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "the box ran out of memory"
        ApplicationExitInfo.REASON_SIGNALED -> "ended by the system"
        ApplicationExitInfo.REASON_EXIT_SELF -> "closed itself"
        ApplicationExitInfo.REASON_USER_REQUESTED, ApplicationExitInfo.REASON_USER_STOPPED -> "closed by the user or an update"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "used too much of the box"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "failed to start"
        else -> "other ($code)"
    }

    /** The main thread's frames in a "stopped answering" trace; the rest of it is other threads. */
    fun mainThread(lines: Sequence<String>): List<String> = lines.take(20000).dropWhile { !it.startsWith("\"main\"") }.drop(1)
        .takeWhile { it.isNotBlank() }.filter { it.trimStart().startsWith("at ") || it.trimStart().startsWith("native:") }
        .map { "  " + it.trim().take(110) }.take(12).toList()

    fun report(context: Context): String {
        val lines = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) runCatching {
            val exits = context.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(context.packageName, 0, 12)
                .filter { it.processName == context.packageName }.take(5)
            exits.forEach { exit ->
                val memory = if (exit.pss > 0) " · memory ${exit.pss / 1024} MB" else ""
                val signal = if (exit.reason in setOf(ApplicationExitInfo.REASON_SIGNALED, ApplicationExitInfo.REASON_CRASH_NATIVE)) " · signal ${exit.status}" else ""
                val shown = if (exit.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE) "on screen" else "in the background"
                lines += "  ${stamp(exit.timestamp)} · ${reason(exit.reason)} · $shown$memory$signal"
                if (exit.reason == ApplicationExitInfo.REASON_ANR) runCatching { exit.traceInputStream?.bufferedReader()?.use { lines += mainThread(it.lineSequence()) } }
            }
        }
        val crash = runCatching { File(context.filesDir, FILE).takeIf { it.exists() && it.length() < 4 * LIMIT }?.readText() }.getOrNull()
        crash?.substringBefore('\n')?.toLongOrNull()?.let { at -> lines += "  Last crash noted ${stamp(at)} · " + crash.substringAfter('\n').lines().joinToString("\n  ") }
        return if (lines.isEmpty()) "" else "How Spare last closed (newest first):\n" + lines.joinToString("\n")
    }
    private fun stamp(at: Long) = java.text.SimpleDateFormat("MMM d HH:mm:ss", Locale.US).format(java.util.Date(at))
}
