package com.eblueman.jarvismirror

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.io.InputStream

/**
 * Writes diagnostic events to Documents/JarvisLiveMirror.
 * Android 10+ uses MediaStore, so no storage permission is required.
 */
object LogStore {
    private const val TAG = "JarvisMirror"
    private const val RELATIVE_DIR = "Documents/JarvisLiveMirror"
    private val lock = Any()
    @Volatile private var appContext: Context? = null
    @Volatile private var logUri: Uri? = null

    fun initialize(context: Context) {
        appContext = context.applicationContext
        installCrashHandler()
        synchronized(lock) {
            if (logUri == null) createLogFile()
        }
        log("LOG", "Logger initialized; destination: $RELATIVE_DIR")
    }

    fun log(event: String, message: String, error: Throwable? = null) {
        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
        val details = buildString {
            append(timestamp).append(" [").append(event).append("] ").append(message)
            if (error != null) {
                append("\n").append(Log.getStackTraceString(error))
            }
            append("\n")
        }
        Log.d(TAG, details)
        synchronized(lock) {
            try {
                if (logUri == null) createLogFile()
                val context = appContext ?: return
                val uri = logUri ?: return
                context.contentResolver.openOutputStream(uri, "wa")?.use { stream ->
                    stream.write(details.toByteArray(Charsets.UTF_8))
                    stream.flush()
                } ?: Log.e(TAG, "Unable to open diagnostic log output stream")
            } catch (writeError: Exception) {
                Log.e(TAG, "Unable to write diagnostic log", writeError)
            }
        }
    }


    /**
     * Persists the original Android ApplicationExitInfo trace without converting
     * its protobuf bytes to text. The stream is copied directly to MediaStore.
     * A 32 MiB cap prevents an unexpectedly large trace from exhausting storage.
     */
    fun writeNativeTrace(input: InputStream): String? {
        val context = appContext ?: return null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val displayName = "jarvis-native-trace-$stamp.pb"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
            put(MediaStore.MediaColumns.RELATIVE_PATH, RELATIVE_DIR)
        }
        val uri = context.contentResolver.insert(
            MediaStore.Files.getContentUri("external"),
            values
        ) ?: return null
        try {
            context.contentResolver.openOutputStream(uri, "w")?.use { output ->
                input.use { source ->
                    val buffer = ByteArray(8192)
                    var total = 0L
                    val maxBytes = 32L * 1024L * 1024L
                    while (total < maxBytes) {
                        val allowed = minOf(buffer.size.toLong(), maxBytes - total).toInt()
                        val count = source.read(buffer, 0, allowed)
                        if (count < 0) break
                        if (count == 0) continue
                        output.write(buffer, 0, count)
                        total += count
                    }
                    output.flush()
                    log("PROCESS_EXIT_TRACE_FILE", "Saved original native trace; file=$displayName, bytes=$total, capped=${total >= maxBytes}")
                }
            } ?: run {
                log("PROCESS_EXIT_TRACE_ERROR", "Could not open output stream for $displayName")
                return null
            }
            return displayName
        } catch (error: Exception) {
            log("PROCESS_EXIT_TRACE_ERROR", "Could not save original native trace", error)
            return null
        }
    }

    private fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        if (previous is JarvisCrashHandler) return
        Thread.setDefaultUncaughtExceptionHandler(JarvisCrashHandler(previous))
    }

    private class JarvisCrashHandler(
        private val previous: Thread.UncaughtExceptionHandler?
    ) : Thread.UncaughtExceptionHandler {
        override fun uncaughtException(thread: Thread, error: Throwable) {
            log("FATAL_CRASH", "Uncaught exception on thread ${thread.name}", error)
            previous?.uncaughtException(thread, error)
                ?: android.os.Process.killProcess(android.os.Process.myPid())
        }
    }

    private fun createLogFile() {
        val context = appContext ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            Log.e(TAG, "Public Documents logging requires Android 10 or later")
            return
        }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "jarvis-log-$stamp.txt")
            put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
            put(MediaStore.MediaColumns.RELATIVE_PATH, RELATIVE_DIR)
        }
        logUri = context.contentResolver.insert(
            MediaStore.Files.getContentUri("external"),
            values
        )
        if (logUri == null) Log.e(TAG, "MediaStore could not create the log file")
    }
}
