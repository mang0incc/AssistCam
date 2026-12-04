package com.mango.helpercam.socket

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket

class VideoClient(private val host: String, private val port: Int) {
    private var socket: Socket? = null
    private var outputStream: OutputStream? = null
    private val sendMutex = Mutex()
    private val jpegBuffer = ByteArrayOutputStream(256 * 1024)

    suspend fun connect(): Boolean = withContext(Dispatchers.IO) {
        Log.i("VideoClient", "========== CONNECT BAŞLADI ==========")
        Log.i("VideoClient", "Host RAW   : '$host'")
        Log.i("VideoClient", "Host len   : ${host.length}")
        Log.i("VideoClient", "Host bytes : ${host.map { it.code }}")
        Log.i("VideoClient", "Port       : $port")
        Log.i("VideoClient", "=====================================")

        try {
            val sock = Socket()
            sock.soTimeout = 4000
            Log.i("VideoClient", "Socket oluşturuldu")
            sock.connect(InetSocketAddress(host, port), 3000)
            Log.i("VideoClient", "✅ CONNECT BAŞARILI")
            sock.tcpNoDelay = true
            socket = sock
            outputStream = sock.getOutputStream()
            Log.i("VideoClient", "OutputStream alındı")
            true
        } catch (e: Exception) {
            Log.e("VideoClient", "❌ CONNECT FAIL", e)
            Log.e("VideoClient", "Exception: ${e.javaClass.name}")
            Log.e("VideoClient", "Message: ${e.message}")
            try { socket?.close() } catch (_: Exception) {}
            socket = null
            outputStream = null
            false
        }
    }

    fun isConnected(): Boolean = socket?.isConnected == true && outputStream != null

    suspend fun sendFrame(nv21: ByteArray, width: Int, height: Int): Boolean =
        withContext(Dispatchers.IO) {
            sendMutex.withLock {
                try {
                    val out = outputStream ?: return@withLock false
                    jpegBuffer.reset()
                    val yuvImage = YuvImage(nv21, ImageFormat.NV21, width, height, null)
                    val ok = yuvImage.compressToJpeg(Rect(0, 0, width, height), 60, jpegBuffer)
                    if (!ok) return@withLock false
                    val jpegBytes = jpegBuffer.toByteArray()
                    val size = jpegBytes.size

                    // SADECE 4 byte size header — JPEG zaten kendi boyutunu içeriyor
                    out.write(size ushr 24)
                    out.write(size ushr 16)
                    out.write(size ushr 8)
                    out.write(size)
                    out.write(jpegBytes, 0, size)
                    out.flush()
                    true
                } catch (e: Exception) {
                    Log.e("VideoClient", "sendFrame error: ${e.message}", e)
                    disconnect()
                    false
                }
            }
        }

    fun disconnect() {
        try { outputStream?.close() } catch (_: Exception) {}
        try { socket?.close() } catch (_: Exception) {}
        outputStream = null
        socket = null
    }
}