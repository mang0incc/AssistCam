package com.mango.helpercam.socket

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

class VideoServer(
    private val port: Int,
    private val onListening: () -> Unit = {},
    private val onClientConnected: (String) -> Unit = {},
    private val onFrameReceived: (ByteArray, Int, Int) -> Unit = { _, _, _ -> },
    private val onClientDisconnected: () -> Unit = {},
    private val onError: (String) -> Unit = {}
) {
    private var serverSocket: ServerSocket? = null
    private var clientSocket: Socket? = null

    @Volatile
    private var isRunning = false

    private val maxFrameSize = 5 * 1024 * 1024
    private val reusableBuffer = ByteArray(maxFrameSize)

    suspend fun start() = withContext(Dispatchers.IO) {
        try {
            serverSocket = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress("0.0.0.0", port))
            }
            isRunning = true
            Log.i("VideoServer", "Listening 0.0.0.0:$port")
            onListening()

            while (isRunning) {
                val accepted = try {
                    serverSocket?.accept()
                } catch (e: Exception) {
                    if (isRunning) {
                        Log.e("VideoServer", "accept error: ${e.message}", e)
                        onError("Accept hatası: ${e.message}")
                    }
                    null
                } ?: continue

                clientSocket = accepted
                Log.i("VideoServer", "Client connected: ${accepted.inetAddress.hostAddress}")
                onClientConnected(accepted.inetAddress.hostAddress ?: "?")

                try {
                    handleClient(accepted)
                } catch (e: Exception) {
                    Log.e("VideoServer", "Client loop error: ${e.message}", e)
                } finally {
                    try { accepted.close() } catch (_: Exception) {}
                    clientSocket = null
                    Log.i("VideoServer", "Client disconnected")
                    onClientDisconnected()
                }
            }
        } catch (e: Exception) {
            Log.e("VideoServer", "Server fatal: ${e.message}", e)
            onError("Sunucu hatası: ${e.message}")
        } finally {
            stop()
        }
    }

    private fun handleClient(socket: Socket) {
        val inputStream: InputStream = socket.getInputStream()
        val headerBuffer = ByteArray(4)

        while (isRunning && !socket.isClosed) {
            if (!readFully(inputStream, headerBuffer, 4)) break

            val size = readIntBE(headerBuffer, 0)
            if (size <= 0 || size > maxFrameSize) {
                Log.e("VideoServer", "Invalid size: $size")
                return
            }

            var total = 0
            while (total < size) {
                val n = inputStream.read(reusableBuffer, total, size - total)
                if (n == -1) return
                if (n == 0) continue
                total += n
            }

            if (total == size) {
                val copy = reusableBuffer.copyOf(size)
                // JPEG boyutlarını decode edince kendisi bulur
                onFrameReceived(copy, 0, 0)
            }
        }
    }

    private fun readIntBE(buf: ByteArray, off: Int): Int =
        ((buf[off].toInt() and 0xFF) shl 24) or
                ((buf[off + 1].toInt() and 0xFF) shl 16) or
                ((buf[off + 2].toInt() and 0xFF) shl 8) or
                (buf[off + 3].toInt() and 0xFF)

    private fun readFully(inputStream: InputStream, buffer: ByteArray, length: Int): Boolean {
        var offset = 0
        while (offset < length) {
            val n = inputStream.read(buffer, offset, length - offset)
            if (n == -1) return false
            if (n == 0) continue
            offset += n
        }
        return true
    }

    fun stop() {
        isRunning = false
        try { clientSocket?.close() } catch (_: Exception) {}
        try { serverSocket?.close() } catch (_: Exception) {}
        clientSocket = null
        serverSocket = null
    }
}