package com.mango.helpercam.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.mango.helpercam.LiveFrame
import com.mango.helpercam.MainActivity
import com.mango.helpercam.ServerStatus
import com.mango.helpercam.socket.VideoServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

class StreamService : Service() {

    companion object {
        private const val CHANNEL_ID = "helpercam_stream"
        private const val NOTIF_ID = 1
        private const val TAG = "StreamService"
        private const val PORT = 8810
        private const val ACTION_STOP = "com.mango.helpercam.STOP_STREAM"

        val statusFlow = MutableStateFlow<ServerStatus>(ServerStatus.Idle)
        val frameFlow = MutableStateFlow<LiveFrame?>(null)

        @Volatile
        var isRunning = false
            private set

        fun start(context: Context) {
            if (isRunning) return
            val intent = Intent(context, StreamService::class.java)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, StreamService::class.java))
        }
    }

    private var server: VideoServer? = null
    private var serverJob: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val frameSeq = AtomicLong(0)

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForegroundCompat("Başlatılıyor...")
        isRunning = true
        startServer()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        Log.i(TAG, "Service destroyed")
        isRunning = false
        serverJob?.cancel()
        server?.stop()
        server = null
        statusFlow.value = ServerStatus.Idle
        frameFlow.value = null
        scope.launch { }
        super.onDestroy()
    }

    private fun startServer() {
        server = VideoServer(
            port = PORT,
            onListening = {
                statusFlow.value = ServerStatus.Listening
                updateNotification("Dinleniyor: port $PORT")
                Log.i(TAG, "Listening")
            },
            onClientConnected = { ip ->
                statusFlow.value = ServerStatus.ClientConnected(ip)
                updateNotification("Bağlandı: $ip")
                Log.i(TAG, "Client connected: $ip")
            },
            onFrameReceived = { jpegBytes, _, _ ->
                try {
                    val opts = BitmapFactory.Options().apply {
                        inPreferredConfig = Bitmap.Config.RGB_565
                    }
                    val bmp = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, opts)
                    if (bmp != null) {
                        frameFlow.value = LiveFrame(bmp, frameSeq.incrementAndGet())
                        if (statusFlow.value !is ServerStatus.Streaming) {
                            statusFlow.value = ServerStatus.Streaming
                            updateNotification("Yayın aktif")
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Frame decode error: ${e.message}", e)
                }
            },
            onClientDisconnected = {
                statusFlow.value = ServerStatus.Listening
                frameFlow.value = null
                updateNotification("Dinleniyor: port $PORT")
                Log.i(TAG, "Client disconnected")
            },
            onError = { msg ->
                statusFlow.value = ServerStatus.Error(msg)
                updateNotification("HATA: $msg")
                Log.e(TAG, "Error: $msg")
            }
        )
        serverJob = scope.launch { server?.start() }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Helpercam Yayın",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Kamera yayını durumu"
                setShowBadge(false)
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun startForegroundCompat(text: String) {
        val notif = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, StreamService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Helpercam")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_delete, "Durdur", stopIntent)
            .build()
    }
}