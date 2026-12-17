package com.eblueman.jarvismirror

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.app.Activity
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.os.Build
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import org.json.JSONArray
import org.webrtc.*
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class MirrorService : Service() {
    private val worker = Executors.newSingleThreadExecutor()
    private val heartbeat = Executors.newSingleThreadScheduledExecutor()
    @Volatile private var heartbeatTask: java.util.concurrent.ScheduledFuture<*>? = null
    @Volatile private var serviceStartedAt = 0L
    @Volatile private var stopReason = "none"
    @Volatile private var lastSignalType = "none"
    private val http = OkHttpClient()
    private var socket: WebSocket? = null
    private var socketOpen = false
    private val pendingSignals = mutableListOf<String>()
    private val pendingRemoteIce = mutableListOf<IceCandidate>()
    @Volatile private var remoteDescriptionSet = false

    private var egl: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var peer: PeerConnection? = null
    private var videoSource: VideoSource? = null
    private var capturer: ScreenCapturerAndroid? = null
    private var textureHelper: SurfaceTextureHelper? = null
    private var localVideoTrack: VideoTrack? = null
    @Volatile private var localFrameCount = 0L
    @Volatile private var lastFrameAtElapsedMs = 0L
    @Volatile private var lastHeartbeatFrameCount = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        serviceStartedAt = SystemClock.elapsedRealtime()
        LogStore.log("SERVICE", "onStartCommand entered; startId=$startId, pid=${Process.myPid()}, thread=${Thread.currentThread().name}")
        createNotificationChannel()
        val notification = NotificationCompat.Builder(this, "jarvis-mirror")
            .setContentTitle("Jarvis is sharing your screen")
            .setContentText("Use Android's screen-sharing controls or this app to stop.")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setOngoing(true)
            .build()

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(21, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            } else {
                startForeground(21, notification)
            }
            LogStore.log("FOREGROUND", "Foreground service started successfully; type=mediaProjection")
            startHeartbeat()
        } catch (error: Exception) {
            LogStore.log("FOREGROUND_ERROR", "startForeground failed", error)
            stopWithReason("foreground-start-failed")
            return START_NOT_STICKY
        }

        val resultCode = intent?.getIntExtra("resultCode", Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        val permissionData = intent?.parcelableIntent("resultData")
        val signalingUrl = intent?.getStringExtra("hostWsUrl")
        LogStore.log("SERVICE_INTENT", "resultCode=$resultCode, permissionDataPresent=${permissionData != null}, signalingUrlPresent=${!signalingUrl.isNullOrBlank()}")
        if (resultCode != Activity.RESULT_OK || permissionData == null || signalingUrl.isNullOrBlank()) {
            LogStore.log("SERVICE_INTENT_ERROR", "Required screen capture or signaling data missing")
            stopWithReason("invalid-service-intent")
            return START_NOT_STICKY
        }
        startCaptureAndConnect(permissionData, signalingUrl, intent?.getStringExtra("iceServers"))
        return START_NOT_STICKY
    }

    private fun startCaptureAndConnect(permissionData: Intent, signalingUrl: String, iceServersJson: String?) {
        worker.execute {
            try {
                LogStore.log("CAPTURE_INIT", "Creating EGL context")
                egl = EglBase.create()
                LogStore.log("WEBRTC_INIT", "Initializing PeerConnectionFactory")
                PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions.builder(applicationContext)
                        .createInitializationOptions()
                )
                factory = PeerConnectionFactory.builder()
                    .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl!!.eglBaseContext, true, true))
                    .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl!!.eglBaseContext))
                    .createPeerConnectionFactory()

                LogStore.log("CAPTURE_INIT", "Creating video source and texture helper")
                videoSource = factory!!.createVideoSource(false)
                textureHelper = SurfaceTextureHelper.create("JarvisScreenCapture", egl!!.eglBaseContext)
                capturer = ScreenCapturerAndroid(permissionData, object : MediaProjection.Callback() {
                    override fun onStop() {
                        LogStore.log("MEDIA_PROJECTION_STOP", "Android stopped screen capture/session; pid=${Process.myPid()}")
                        stopWithReason("media-projection-stopped-by-system")
                    }
                })
                LogStore.log("CAPTURE_INIT", "Initializing ScreenCapturerAndroid")
                capturer!!.initialize(textureHelper, applicationContext, videoSource!!.capturerObserver)
                val displayMetrics = android.util.DisplayMetrics()
                @Suppress("DEPRECATION")
                (getSystemService(android.content.Context.WINDOW_SERVICE) as android.view.WindowManager).defaultDisplay.getRealMetrics(displayMetrics)
                val screenWidth = displayMetrics.widthPixels.coerceAtLeast(2)
                val screenHeight = displayMetrics.heightPixels.coerceAtLeast(2)
                val scale = minOf(1f, 2560f / maxOf(screenWidth, screenHeight).toFloat())
                val captureWidth = ((screenWidth * scale).toInt() / 2) * 2
                val captureHeight = ((screenHeight * scale).toInt() / 2) * 2
                val captureFps = 20
                LogStore.log("CAPTURE_INIT", "Starting screen capture at ${captureWidth}x${captureHeight}, ${captureFps}fps; sourceDisplay=${screenWidth}x${screenHeight}")
                capturer!!.startCapture(captureWidth, captureHeight, captureFps)
                LogStore.log("CAPTURE_INIT", "ScreenCapturerAndroid.startCapture returned successfully")

                val iceServers = mutableListOf<PeerConnection.IceServer>()
                if (!iceServersJson.isNullOrBlank()) {
                    try {
                        val configured = JSONArray(iceServersJson)
                        for (i in 0 until configured.length()) {
                            val server = configured.getJSONObject(i)
                            val username = server.optString("username", "")
                            val credential = server.optString("credential", "")
                            val urls = server.opt("urls")
                            if (urls is JSONArray) {
                                for (j in 0 until urls.length()) {
                                    val url = urls.optString(j)
                                    if (url.isNotBlank()) {
                                        val builder = PeerConnection.IceServer.builder(url)
                                        if (username.isNotBlank()) builder.setUsername(username).setPassword(credential)
                                        iceServers.add(builder.createIceServer())
                                    }
                                }
                            } else if (urls is String && urls.isNotBlank()) {
                                val builder = PeerConnection.IceServer.builder(urls)
                                if (username.isNotBlank()) builder.setUsername(username).setPassword(credential)
                                iceServers.add(builder.createIceServer())
                            }
                        }
                    } catch (error: Exception) {
                        LogStore.log("ICE_CONFIG_ERROR", "Could not parse ICE server configuration; using STUN fallback", error)
                    }
                }
                if (iceServers.isEmpty()) {
                    iceServers.add(PeerConnection.IceServer.builder("stun:stun.cloudflare.com:3478").createIceServer())
                    iceServers.add(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer())
                }
                LogStore.log("ICE_CONFIG", "Configured ICE servers=${iceServers.size}, TURN present=${iceServers.any { it.uri.startsWith("turn:", true) || it.uri.startsWith("turns:", true) }}")
                LogStore.log("WEBRTC_PEER", "Creating peer connection")
                peer = factory!!.createPeerConnection(PeerConnection.RTCConfiguration(iceServers), object : PeerConnection.Observer {
                    override fun onSignalingChange(state: PeerConnection.SignalingState?) { LogStore.log("PC_SIGNALING_STATE", "state=" + state) }
                    override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) { LogStore.log("ICE_CONNECTION_STATE", "state=" + state + ", frames=$localFrameCount, remoteDescriptionSet=$remoteDescriptionSet, elapsedMs=${SystemClock.elapsedRealtime() - serviceStartedAt}") }
                    override fun onStandardizedIceConnectionChange(state: PeerConnection.IceConnectionState?) { LogStore.log("ICE_STANDARD_STATE", "state=" + state) }
                    override fun onConnectionChange(state: PeerConnection.PeerConnectionState?) { LogStore.log("PEER_CONNECTION_STATE", "state=" + state + ", frames=$localFrameCount, remoteDescriptionSet=$remoteDescriptionSet, elapsedMs=${SystemClock.elapsedRealtime() - serviceStartedAt}") }
                    override fun onIceConnectionReceivingChange(receiving: Boolean) { LogStore.log("ICE_RECEIVING", "receiving=" + receiving) }
                    override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) { LogStore.log("ICE_GATHERING_STATE", "state=" + state) }
                    override fun onIceCandidate(candidate: IceCandidate) {
                        LogStore.log("ICE_LOCAL_CANDIDATE", "mid=" + candidate.sdpMid + ", line=" + candidate.sdpMLineIndex + ", length=" + candidate.sdp.length)
                        send(JSONObject().put("type", "ice").put("candidate", JSONObject()
                            .put("sdpMid", candidate.sdpMid)
                            .put("sdpMLineIndex", candidate.sdpMLineIndex)
                            .put("candidate", candidate.sdp)))
                    }
                    override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
                    override fun onAddStream(stream: MediaStream?) {}
                    override fun onRemoveStream(stream: MediaStream?) {}
                    override fun onDataChannel(channel: DataChannel?) {}
                    override fun onRenegotiationNeeded() {}
                    override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) { LogStore.log("REMOTE_TRACK", "onAddTrack receiverPresent=" + (receiver != null) + ", streams=" + (streams?.size ?: 0)) }
                    override fun onTrack(transceiver: RtpTransceiver?) { LogStore.log("REMOTE_TRACK", "onTrack transceiverPresent=" + (transceiver != null)) }
                }) ?: throw IllegalStateException("Unable to create WebRTC peer connection")

                val track = factory!!.createVideoTrack("jarvis-screen", videoSource)
                localVideoTrack = track
                track.setEnabled(true)
                val sender = peer!!.addTrack(track, listOf("jarvis-screen-stream"))
                try {
                    val senderParameters = sender.parameters
                    senderParameters.encodings.forEach { encoding ->
                        encoding.maxBitrateBps = 6_000_000
                        encoding.maxFramerate = 20
                    }
                    val parametersApplied = sender.setParameters(senderParameters)
                    LogStore.log("VIDEO_QUALITY", "Sender parameters applied=${parametersApplied}, maxBitrate=6000000bps, maxFramerate=20fps")
                } catch (qualityError: Exception) {
                    LogStore.log("VIDEO_QUALITY_WARNING", "Could not apply explicit sender bitrate; using WebRTC defaults", qualityError)
                }
                LogStore.log("VIDEO_TRACK", "Local video track created; enabled=" + track.enabled())
                track.addSink(object : VideoSink {
                    override fun onFrame(frame: VideoFrame) {
                        localFrameCount++
                        lastFrameAtElapsedMs = SystemClock.elapsedRealtime()
                        if (localFrameCount == 1L || localFrameCount % 150L == 0L) {
                            LogStore.log("VIDEO_FRAME", "Local frames=" + localFrameCount + ", size=" + frame.buffer.width + "x" + frame.buffer.height)
                        }
                    }
                })

                LogStore.log("SIGNALING", "Opening signaling WebSocket")
                socket = http.newWebSocket(Request.Builder().url(signalingUrl).build(), object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        LogStore.log("SIGNALING", "WebSocket opened; HTTP ${response.code}")
                        synchronized(pendingSignals) {
                            socketOpen = true
                            pendingSignals.forEach { webSocket.send(it) }
                            pendingSignals.clear()
                        }
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        try {
                            val message = JSONObject(text)
                            val messageType = message.optString("type", "unknown")
                            lastSignalType = messageType
                            LogStore.log("SIGNALING_IN", "type=" + messageType + ", bytes=" + text.toByteArray(Charsets.UTF_8).size + ", thread=" + Thread.currentThread().name)
                            when (messageType) {
                                "viewer-ready" -> { LogStore.log("SIGNALING", "Viewer ready; creating offer"); createOffer() }
                                "answer" -> {
                                    val sdp = message.getJSONObject("sdp").getString("sdp")
                                    LogStore.log("SDP_ANSWER", "Received answer SDP length=" + sdp.length)
                                    val activePeer = peer
                                    if (activePeer == null) {
                                        LogStore.log("SDP_REMOTE_ERROR", "PeerConnection was null while applying remote answer")
                                        stopWithReason("peer-null-on-answer")
                                        return
                                    }
                                    LogStore.log("SDP_REMOTE_SET", "Applying remote answer to PeerConnection")
                                    activePeer.setRemoteDescription(object : SdpObserver {
                                        override fun onSetSuccess() {
                                            remoteDescriptionSet = true
                                            LogStore.log("SDP_REMOTE_SET_SUCCESS", "Remote answer applied; queued ICE=" + pendingRemoteIce.size + ", thread=" + Thread.currentThread().name + ", elapsedMs=" + (SystemClock.elapsedRealtime() - serviceStartedAt))
                                            synchronized(pendingRemoteIce) {
                                                pendingRemoteIce.forEachIndexed { index, candidate ->
                                                    val added = peer?.addIceCandidate(candidate)
                                                    LogStore.log("ICE_REMOTE_ADD", "Queued candidate index=$index accepted=$added, mid=${candidate.sdpMid}, line=${candidate.sdpMLineIndex}")
                                                }
                                                pendingRemoteIce.clear()
                                            }
                                        }
                                        override fun onSetFailure(error: String?) { LogStore.log("SDP_REMOTE_ERROR", "Could not apply remote answer: " + error + ", thread=" + Thread.currentThread().name + ", elapsedMs=" + (SystemClock.elapsedRealtime() - serviceStartedAt)); stopWithReason("remote-answer-rejected") }
                                        override fun onCreateSuccess(description: SessionDescription?) {}
                                        override fun onCreateFailure(error: String?) {}
                                    }, SessionDescription(SessionDescription.Type.ANSWER, sdp))
                                    LogStore.log("SDP_REMOTE_SET_REQUESTED", "setRemoteDescription call returned")
                                }
                                "ice" -> {
                                    val c = message.getJSONObject("candidate")
                                    val candidate = IceCandidate(
                                        c.optString("sdpMid"),
                                        c.getInt("sdpMLineIndex"),
                                        c.getString("candidate")
                                    )
                                    synchronized(pendingRemoteIce) {
                                        if (remoteDescriptionSet) {
                                            val added = peer?.addIceCandidate(candidate)
                                            LogStore.log("ICE_REMOTE_ADD", "Candidate accepted=" + added + ", mid=${candidate.sdpMid}, line=${candidate.sdpMLineIndex}, thread=" + Thread.currentThread().name)
                                        } else {
                                            pendingRemoteIce.add(candidate)
                                            LogStore.log("ICE_REMOTE_QUEUE", "Queued remote candidate; count=" + pendingRemoteIce.size)
                                        }
                                    }
                                }
                                "ended" -> { LogStore.log("SIGNALING", "Worker sent ended message"); stopWithReason("worker-ended-session") }
                                else -> LogStore.log("SIGNALING_UNKNOWN", "Unhandled message type=" + messageType)
                            }
                        } catch (error: Exception) {
                            LogStore.log("SIGNALING_PARSE_ERROR", "Could not process signaling message", error)
                            stopWithReason("signaling-message-processing-failed")
                        }
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        LogStore.log("SIGNALING_CLOSING", "WebSocket closing; code=$code, reason=$reason")
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        socketOpen = false
                        LogStore.log("SIGNALING_CLOSED", "WebSocket closed; code=$code, reason=$reason")
                        if (stopReason == "none") stopWithReason("websocket-closed-unexpectedly")
                    }

                    override fun onFailure(webSocket: WebSocket, error: Throwable, response: Response?) {
                        socketOpen = false
                        LogStore.log("SIGNALING_ERROR", "WebSocket failure; HTTP ${response?.code}; stopReason=$stopReason", error)
                        stopWithReason("websocket-failure")
                    }
                })
            } catch (error: Exception) {
                LogStore.log("CAPTURE_FATAL", "Unhandled error while initializing capture/WebRTC", error)
                stopWithReason("capture-or-webrtc-initialization-failed")
            }
        }
    }

    private fun createOffer() {
        peer?.createOffer(object : SdpObserver {
            override fun onCreateSuccess(description: SessionDescription) {
                LogStore.log("SDP_OFFER", "Created offer SDP length=" + description.description.length)
                peer?.setLocalDescription(object : SdpObserver {
                    override fun onSetSuccess() {
                        LogStore.log("SDP_LOCAL_SET", "Local offer applied; sending offer")
                        send(JSONObject().put("type", "offer").put("sdp", JSONObject()
                            .put("type", "offer").put("sdp", description.description)))
                    }
                    override fun onSetFailure(error: String?) { LogStore.log("SDP_LOCAL_ERROR", "Could not apply local offer: " + error); stopWithReason("local-offer-rejected") }
                    override fun onCreateSuccess(description: SessionDescription?) {}
                    override fun onCreateFailure(error: String?) {}
                }, description)
            }
            override fun onSetSuccess() {}
            override fun onCreateFailure(error: String?) { LogStore.log("SDP_OFFER_ERROR", "Could not create offer: " + error); stopWithReason("offer-creation-failed") }
            override fun onSetFailure(error: String?) { LogStore.log("SDP_OFFER_SET_ERROR", "Offer set failure: " + error); stopWithReason("offer-set-failed") }
        }, MediaConstraints())
    }

    private fun send(message: JSONObject) {
        val payload = message.toString()
        val type = message.optString("type", "unknown")
        synchronized(pendingSignals) {
            val ws = socket
            if (socketOpen && ws != null) {
                val accepted = ws.send(payload)
                LogStore.log("SIGNALING_OUT", "type=" + type + ", accepted=" + accepted + ", bytes=" + payload.toByteArray(Charsets.UTF_8).size)
            } else {
                pendingSignals.add(payload)
                LogStore.log("SIGNALING_QUEUE", "type=" + type + ", queued=" + pendingSignals.size)
            }
        }
    }

    private fun startHeartbeat() {
        heartbeatTask?.cancel(false)
        heartbeatTask = heartbeat.scheduleAtFixedRate({
            try {
                val queuedIce = synchronized(pendingRemoteIce) { pendingRemoteIce.size }
                val queuedSignals = synchronized(pendingSignals) { pendingSignals.size }
                val now = SystemClock.elapsedRealtime()
                val elapsed = if (serviceStartedAt > 0L) now - serviceStartedAt else -1L
                val framesNow = localFrameCount
                val frameDelta = framesNow - lastHeartbeatFrameCount
                lastHeartbeatFrameCount = framesNow
                val frameAgeMs = if (lastFrameAtElapsedMs > 0L) now - lastFrameAtElapsedMs else -1L
                LogStore.log("SERVICE_HEARTBEAT", "alive=true, pid=${Process.myPid()}, elapsedMs=$elapsed, frames=$framesNow, frameDelta5s=$frameDelta, lastFrameAgeMs=$frameAgeMs, socketOpen=$socketOpen, remoteDescriptionSet=$remoteDescriptionSet, queuedIce=$queuedIce, queuedSignals=$queuedSignals, lastSignal=$lastSignalType, stopReason=$stopReason")
            } catch (error: Exception) {
                LogStore.log("HEARTBEAT_ERROR", "Heartbeat diagnostic failed", error)
            }
        }, 5, 5, TimeUnit.SECONDS)
    }

    private fun stopWithReason(reason: String) {
        if (stopReason == "none") stopReason = reason
        LogStore.log("SERVICE_STOP_REQUEST", "reason=$reason, firstReason=$stopReason, pid=${Process.myPid()}, thread=${Thread.currentThread().name}")
        stopSelf()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        LogStore.log("SERVICE_TASK_REMOVED", "Task removed from recents")
        super.onTaskRemoved(rootIntent)
    }

    override fun onTrimMemory(level: Int) {
        LogStore.log("SERVICE_TRIM_MEMORY", "level=$level, pid=${Process.myPid()}")
        super.onTrimMemory(level)
    }

    override fun onLowMemory() {
        LogStore.log("SERVICE_LOW_MEMORY", "Android reported low memory; pid=${Process.myPid()}")
        super.onLowMemory()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel("jarvis-mirror", "Screen sharing", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    override fun onDestroy() {
        val elapsed = if (serviceStartedAt > 0L) SystemClock.elapsedRealtime() - serviceStartedAt else -1L
        heartbeatTask?.cancel(false)
        LogStore.log("SERVICE_DESTROY", "onDestroy; stopReason=$stopReason, elapsedMs=$elapsed, pid=${Process.myPid()}, frames=$localFrameCount, socketOpen=$socketOpen, remoteDescriptionSet=$remoteDescriptionSet, lastSignal=$lastSignalType, thread=${Thread.currentThread().name}")
        socketOpen = false
        try { socket?.close(1000, "sender stopped") } catch (_: Exception) {}
        try { capturer?.stopCapture(); capturer?.dispose() } catch (error: Exception) { LogStore.log("CLEANUP_ERROR", "Capturer cleanup failed", error) }
        try {
            localVideoTrack?.dispose()
            peer?.close()
            peer?.dispose()
            videoSource?.dispose()
            textureHelper?.dispose()
            factory?.dispose()
            egl?.release()
        } catch (_: Exception) {}
        worker.shutdownNow()
        heartbeat.shutdownNow()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
}

private fun Intent.parcelableIntent(key: String): Intent? {
    return if (Build.VERSION.SDK_INT >= 33) getParcelableExtra(key, Intent::class.java)
    else @Suppress("DEPRECATION") (getParcelableExtra(key) as? Intent)
}
