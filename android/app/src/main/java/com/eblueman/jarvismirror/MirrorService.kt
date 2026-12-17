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
import androidx.core.app.NotificationCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import org.webrtc.*
import java.util.concurrent.Executors

class MirrorService : Service() {
    private val worker = Executors.newSingleThreadExecutor()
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

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        LogStore.log("SERVICE", "onStartCommand entered; startId=$startId")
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
            LogStore.log("FOREGROUND", "Foreground service started successfully")
        } catch (error: Exception) {
            LogStore.log("FOREGROUND_ERROR", "startForeground failed", error)
            stopSelf()
            return START_NOT_STICKY
        }

        val resultCode = intent?.getIntExtra("resultCode", Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        val permissionData = intent?.parcelableIntent("resultData")
        val signalingUrl = intent?.getStringExtra("hostWsUrl")
        LogStore.log("SERVICE_INTENT", "resultCode=$resultCode, permissionDataPresent=${permissionData != null}, signalingUrlPresent=${!signalingUrl.isNullOrBlank()}")
        if (resultCode != Activity.RESULT_OK || permissionData == null || signalingUrl.isNullOrBlank()) {
            LogStore.log("SERVICE_INTENT_ERROR", "Required screen capture or signaling data missing")
            stopSelf()
            return START_NOT_STICKY
        }
        startCaptureAndConnect(permissionData, signalingUrl)
        return START_NOT_STICKY
    }

    private fun startCaptureAndConnect(permissionData: Intent, signalingUrl: String) {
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
                        stopSelf()
                    }
                })
                LogStore.log("CAPTURE_INIT", "Initializing ScreenCapturerAndroid")
                capturer!!.initialize(textureHelper, applicationContext, videoSource!!.capturerObserver)
                LogStore.log("CAPTURE_INIT", "Starting screen capture at 1280x720, 15fps")
                capturer!!.startCapture(1280, 720, 15)
                LogStore.log("CAPTURE_INIT", "ScreenCapturerAndroid.startCapture returned successfully")

                val ice = listOf(
                    PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer()
                )
                LogStore.log("WEBRTC_PEER", "Creating peer connection")
                peer = factory!!.createPeerConnection(PeerConnection.RTCConfiguration(ice), object : PeerConnection.Observer {
                    override fun onSignalingChange(state: PeerConnection.SignalingState?) {}
                    override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {}
                    override fun onStandardizedIceConnectionChange(state: PeerConnection.IceConnectionState?) {}
                    override fun onConnectionChange(state: PeerConnection.PeerConnectionState?) {}
                    override fun onIceConnectionReceivingChange(receiving: Boolean) {}
                    override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {}
                    override fun onIceCandidate(candidate: IceCandidate) {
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
                    override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {}
                    override fun onTrack(transceiver: RtpTransceiver?) {}
                }) ?: throw IllegalStateException("Unable to create WebRTC peer connection")

                val track = factory!!.createVideoTrack("jarvis-screen", videoSource)
                track.setEnabled(true)
                peer!!.addTrack(track, listOf("jarvis-screen-stream"))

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
                        LogStore.log("SIGNALING_MESSAGE", "Received signaling message (0 chars)")
                        try {
                            val message = JSONObject(text)
                            when (message.optString("type")) {
                                "viewer-ready" -> createOffer()
                                "answer" -> {
                                    val sdp = message.getJSONObject("sdp").getString("sdp")
                                    peer?.setRemoteDescription(object : SdpObserver {
                                        override fun onSetSuccess() {
                                            remoteDescriptionSet = true
                                            synchronized(pendingRemoteIce) {
                                                pendingRemoteIce.forEach { peer?.addIceCandidate(it) }
                                                pendingRemoteIce.clear()
                                            }
                                        }
                                        override fun onSetFailure(error: String?) { stopSelf() }
                                        override fun onCreateSuccess(description: SessionDescription?) {}
                                        override fun onCreateFailure(error: String?) {}
                                    }, SessionDescription(SessionDescription.Type.ANSWER, sdp))
                                }
                                "ice" -> {
                                    val c = message.getJSONObject("candidate")
                                    val candidate = IceCandidate(
                                        c.optString("sdpMid"),
                                        c.getInt("sdpMLineIndex"),
                                        c.getString("candidate")
                                    )
                                    synchronized(pendingRemoteIce) {
                                        if (remoteDescriptionSet) peer?.addIceCandidate(candidate)
                                        else pendingRemoteIce.add(candidate)
                                    }
                                }
                                "ended" -> stopSelf()
                            }
                        } catch (_: Exception) {
                            stopSelf()
                        }
                    }

                    override fun onFailure(webSocket: WebSocket, error: Throwable, response: Response?) {
                        LogStore.log("SIGNALING_ERROR", "WebSocket failure; HTTP ${response?.code}", error)
                        stopSelf()
                    }
                })
            } catch (error: Exception) {
                LogStore.log("CAPTURE_FATAL", "Unhandled error while initializing capture/WebRTC", error)
                stopSelf()
            }
        }
    }

    private fun createOffer() {
        peer?.createOffer(object : SdpObserver {
            override fun onCreateSuccess(description: SessionDescription) {
                peer?.setLocalDescription(object : SdpObserver {
                    override fun onSetSuccess() {
                        send(JSONObject().put("type", "offer").put("sdp", JSONObject()
                            .put("type", "offer").put("sdp", description.description)))
                    }
                    override fun onSetFailure(error: String?) { stopSelf() }
                    override fun onCreateSuccess(description: SessionDescription?) {}
                    override fun onCreateFailure(error: String?) {}
                }, description)
            }
            override fun onSetSuccess() {}
            override fun onCreateFailure(error: String?) { stopSelf() }
            override fun onSetFailure(error: String?) {}
        }, MediaConstraints())
    }

    private fun send(message: JSONObject) {
        synchronized(pendingSignals) {
            val ws = socket
            if (socketOpen && ws != null) ws.send(message.toString())
            else pendingSignals.add(message.toString())
        }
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
        LogStore.log("SERVICE", "MirrorService onDestroy; cleaning up resources")
        socketOpen = false
        try { socket?.close(1000, "sender stopped") } catch (_: Exception) {}
        try { capturer?.stopCapture(); capturer?.dispose() } catch (_: Exception) {}
        try {
            peer?.close()
            peer?.dispose()
            videoSource?.dispose()
            textureHelper?.dispose()
            factory?.dispose()
            egl?.release()
        } catch (_: Exception) {}
        worker.shutdownNow()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
}

private fun Intent.parcelableIntent(key: String): Intent? {
    return if (Build.VERSION.SDK_INT >= 33) getParcelableExtra(key, Intent::class.java)
    else @Suppress("DEPRECATION") (getParcelableExtra(key) as? Intent)
}
