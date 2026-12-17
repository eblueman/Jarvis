package com.eblueman.jarvismirror

import android.app.Activity
import android.app.ActivityManager
import android.os.Build
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.os.Process
import android.text.InputType
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {
    private val baseUrl = "https://jarvis.eblueman.workers.dev"
    private val http = OkHttpClient.Builder().callTimeout(20, TimeUnit.SECONDS).build()
    private lateinit var ownerKey: EditText
    private lateinit var status: TextView
    private lateinit var link: TextView
    private var hostWsUrl: String? = null
    private var viewerUrl: String? = null
    private var pendingIceServers: String = "[]"

    private val captureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        val socketUrl = hostWsUrl
        LogStore.log("CAPTURE_RESULT", "resultCode=${result.resultCode}, dataPresent=${data != null}, hostSocketPresent=${socketUrl != null}")
        if (result.resultCode == Activity.RESULT_OK && data != null && socketUrl != null) {
            val service = Intent(this, MirrorService::class.java).apply {
                putExtra("resultCode", result.resultCode)
                putExtra("resultData", data)
                putExtra("hostWsUrl", socketUrl)
                putExtra("iceServers", pendingIceServers)
            }
            try {
                LogStore.log("SERVICE_START", "Requesting MirrorService foreground start")
                ContextCompat.startForegroundService(this, service)
                status.text = "Screen sharing is starting. Return to ChatGPT."
                LogStore.log("SERVICE_START", "Foreground service start request submitted")
            } catch (error: Exception) {
                LogStore.log("SERVICE_START_ERROR", "Could not start MirrorService", error)
                status.text = "Could not start sharing. Check Documents/JarvisLiveMirror."
            }
        } else {
            status.text = "Screen sharing was cancelled."
            LogStore.log("CAPTURE_RESULT", "Permission was cancelled or required data was missing")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LogStore.initialize(applicationContext)
        logPreviousProcessExitReasons()
        LogStore.log("APP", "MainActivity created; Android SDK=" + Build.VERSION.SDK_INT)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(28, 36, 28, 28)
        }
        root.addView(TextView(this).apply {
            text = "Jarvis Live Mirror"
            textSize = 25f
        })
        root.addView(TextView(this).apply {
            text = "Create a private viewer link, send it, then start full-screen sharing."
            textSize = 14f
            setPadding(0, 12, 0, 20)
        })
        ownerKey = EditText(this).apply {
            hint = "Owner key"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
        }
        root.addView(ownerKey)
        root.addView(Button(this).apply {
            text = "1 · Create viewer link"
            setOnClickListener { createSession() }
        })
        link = TextView(this).apply {
            text = "Viewer link will appear here"
            setTextIsSelectable(true)
            setPadding(0, 18, 0, 18)
        }
        root.addView(link)
        root.addView(Button(this).apply {
            text = "Copy viewer link"
            setOnClickListener {
                viewerUrl?.let { value ->
                    val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("Jarvis viewer link", value))
                    status.text = "Viewer link copied."
                }
            }
        })
        root.addView(Button(this).apply {
            text = "2 · Start screen sharing"
            setOnClickListener {
                if (hostWsUrl == null) {
                    status.text = "Create a viewer link first."
                } else {
                    val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                    LogStore.log("CAPTURE_REQUEST", "Launching Android screen-capture permission dialog")
                    try {
                        captureLauncher.launch(manager.createScreenCaptureIntent())
                    } catch (error: Exception) {
                        LogStore.log("CAPTURE_REQUEST_ERROR", "Could not launch screen-capture permission dialog", error)
                        status.text = "Could not request screen capture permission."
                    }
                }
            }
        })
        root.addView(Button(this).apply {
            text = "Stop sharing"
            setOnClickListener {
                stopService(Intent(this@MainActivity, MirrorService::class.java))
                status.text = "Sharing stopped."
            }
        })
        status = TextView(this).apply {
            text = "Ready"
            setPadding(0, 22, 0, 0)
        }
        root.addView(status)
        setContentView(ScrollView(this).apply { addView(root) })
    }


    private fun logPreviousProcessExitReasons() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        try {
            val manager = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val exits = manager.getHistoricalProcessExitReasons(packageName, 0, 5)
            if (exits.isEmpty()) {
                LogStore.log("PROCESS_EXIT_HISTORY", "No historical process exit records returned")
                return
            }
            for (exit in exits) {
                LogStore.log(
                    "PROCESS_EXIT_HISTORY",
                    "reason=${exit.reason}, status=${exit.status}, importance=${exit.importance}, " +
                        "timestamp=${exit.timestamp}, process=${exit.processName}, " +
                        "description=${exit.description}, pssKb=${exit.pss}, rssKb=${exit.rss}"
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    (exit.reason == android.app.ApplicationExitInfo.REASON_CRASH_NATIVE ||
                     exit.reason == android.app.ApplicationExitInfo.REASON_CRASH)) {
                    try {
                        val trace = exit.traceInputStream
                        if (trace != null) {
                            val saved = LogStore.writeNativeTrace(trace)
                            LogStore.log(
                                "PROCESS_EXIT_TRACE",
                                "Native trace export completed; savedFile=$saved, reason=${exit.reason}, status=${exit.status}"
                            )
                        } else {
                            LogStore.log("PROCESS_EXIT_TRACE", "Android returned no native trace stream")
                        }
                    } catch (traceError: Exception) {
                        LogStore.log("PROCESS_EXIT_TRACE_ERROR", "Could not read previous exit trace", traceError)
                    }
                }
            }
        } catch (error: Exception) {
            LogStore.log("PROCESS_EXIT_HISTORY_ERROR", "Could not query Android process exit history", error)
        }
    }

    override fun onPause() {
        LogStore.log("ACTIVITY_PAUSE", "MainActivity paused; pid=${Process.myPid()}")
        super.onPause()
    }

    override fun onStop() {
        LogStore.log("ACTIVITY_STOP", "MainActivity stopped; service may continue independently; pid=${Process.myPid()}")
        super.onStop()
    }

    override fun onDestroy() {
        LogStore.log("ACTIVITY_DESTROY", "MainActivity destroyed; isFinishing=$isFinishing, changingConfigurations=$isChangingConfigurations, pid=${Process.myPid()}")
        super.onDestroy()
    }

    private fun createSession() {
        val key = ownerKey.text.toString().trim()
        if (key.isEmpty()) {
            status.text = "Enter the owner key configured on Cloudflare."
            return
        }
        status.text = "Creating private session…"
        LogStore.log("SESSION", "Creating viewer session")
        Thread {
            try {
                val request = Request.Builder()
                    .url("$baseUrl/api/sessions")
                    .header("Authorization", "Bearer $key")
                    .post("{}".toRequestBody("application/json".toMediaType()))
                    .build()
                http.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (!response.isSuccessful) throw IllegalStateException("HTTP ${response.code}: $body")
                    val payload = JSONObject(body)
                    hostWsUrl = payload.getString("hostWsUrl")
                    pendingIceServers = payload.optJSONArray("iceServers")?.toString() ?: "[]"
                    LogStore.log("SESSION", "Viewer session created successfully; ICE servers=${org.json.JSONArray(pendingIceServers).length()}, TURN configured=${payload.optBoolean("turnAvailable", false)}")
                    viewerUrl = payload.getString("viewerUrl")
                    runOnUiThread {
                        link.text = viewerUrl
                        status.text = "Link created. Send it to your viewer."
                    }
                }
            } catch (error: Exception) {
                LogStore.log("SESSION_ERROR", "Viewer session creation failed", error)
                runOnUiThread { status.text = "Error: ${error.message}" }
            }
        }.start()
    }
}
