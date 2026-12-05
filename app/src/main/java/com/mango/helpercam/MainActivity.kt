package com.mango.helpercam

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.mango.helpercam.socket.VideoClient
import com.mango.helpercam.socket.VideoServer
import com.mango.helpercam.ui.camera.CameraStreamPreview
import com.mango.helpercam.ui.qr.QrGenerator
import com.mango.helpercam.ui.qr.QrScannerView
import com.mango.helpercam.ui.theme.HelpercamTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.NetworkInterface
import java.util.Collections
import java.util.concurrent.atomic.AtomicReference

// ============================================================
// DATA MODELLERİ
// ============================================================

data class LiveFrame(val bitmap: Bitmap, val seq: Long)

data class NetworkIp(val ifaceName: String, val ip: String, val isHotspot: Boolean)

sealed class ServerStatus {
    object Idle : ServerStatus()
    object Listening : ServerStatus()
    data class ClientConnected(val ip: String) : ServerStatus()
    object Streaming : ServerStatus()
    data class Error(val message: String) : ServerStatus()
}

sealed class ClientStatus {
    object Idle : ClientStatus()
    data class Connecting(val attempt: Int) : ClientStatus()
    object Connected : ClientStatus()
    object Streaming : ClientStatus()
    data class Error(val message: String) : ClientStatus()
}

const val STREAM_PORT = 8810

// ============================================================
// ACTIVITY
// ============================================================

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            HelpercamTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    PermissionWrapperScreen()
                }
            }
        }
    }
}

// ============================================================
// IP FONKSİYONLARI
// ============================================================

fun isPrivateIp(ip: String): Boolean {
    return ip.startsWith("192.168.") ||
            ip.startsWith("10.") ||
            (ip.startsWith("172.") &&
                    (ip.split(".").getOrNull(1)?.toIntOrNull() ?: 0) in 16..31)
}

fun getAllPrivateIps(): List<NetworkIp> {
    val result = mutableListOf<NetworkIp>()
    try {
        for (intf in Collections.list(NetworkInterface.getNetworkInterfaces())) {
            if (!intf.isUp || intf.isLoopback) continue
            val name = intf.name ?: continue
            val isHotspot = name.startsWith("ap") ||
                    name.startsWith("swlan") ||
                    name.startsWith("wlan1") ||
                    name.startsWith("softap") ||
                    name.contains("-ap") ||
                    name.contains("hotspot")
            for (addr in Collections.list(intf.inetAddresses)) {
                val s = addr.hostAddress ?: continue
                if (addr.isLoopbackAddress || s.contains(':')) continue
                if (isPrivateIp(s)) {
                    result.add(NetworkIp(name, s, isHotspot))
                }
            }
        }
    } catch (e: Exception) {
        e.printStackTrace()
    }
    return result.sortedByDescending { it.isHotspot }
}

// ============================================================
// İZİN EKRANI
// ============================================================

@Composable
fun PermissionWrapperScreen() {
    val context = LocalContext.current
    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                    PackageManager.PERMISSION_GRANTED
        )
    }
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { hasCameraPermission = it }

    LaunchedEffect(Unit) {
        if (!hasCameraPermission) launcher.launch(Manifest.permission.CAMERA)
    }

    if (hasCameraPermission) {
        RootScreen()
    } else {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("Kamera izni gereklidir.")
                Spacer(modifier = Modifier.height(8.dp))
                Button(onClick = { launcher.launch(Manifest.permission.CAMERA) }) {
                    Text("İzin Ver")
                }
            }
        }
    }
}

// ============================================================
// ANA EKRAN
// ============================================================

@Composable
fun RootScreen() {
    var selectedMode by remember { mutableStateOf<String?>(null) }
    var dualRole by remember { mutableStateOf<String?>(null) }

    BackHandler(enabled = selectedMode != null) {
        if (dualRole != null) dualRole = null else selectedMode = null
    }

    Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        when {
            selectedMode == null -> {
                Text("Helpercam", style = MaterialTheme.typography.headlineMedium)
                Spacer(Modifier.height(32.dp))
                Button(
                    onClick = { selectedMode = "single" },
                    modifier = Modifier.width(240.dp).padding(8.dp)
                ) { Text("Tek Telefon") }
                Button(
                    onClick = { selectedMode = "dual" },
                    modifier = Modifier.width(240.dp).padding(8.dp)
                ) { Text("2 Telefon") }
            }
            selectedMode == "dual" && dualRole == null -> {
                Text("Rol Seçin", style = MaterialTheme.typography.titleLarge)
                Spacer(Modifier.height(24.dp))
                Button(
                    onClick = { dualRole = "server" },
                    modifier = Modifier.width(280.dp).padding(8.dp)
                ) { Text("Ana Telefon (Görüntüyü Al)") }
                Button(
                    onClick = { dualRole = "client" },
                    modifier = Modifier.width(280.dp).padding(8.dp)
                ) { Text("Yardımcı Telefon (Kamerayı Gönder)") }
            }
            selectedMode == "single" -> {
                CameraStreamPreview(modifier = Modifier.fillMaxSize()) { _, _, _ -> }
            }
            dualRole == "server" -> ServerScreen()
            dualRole == "client" -> ClientScreen()
        }
    }
}

// ============================================================
// SUNUCU (ANA TELEFON)
// ============================================================

@Composable
private fun ServerScreen() {
    val allIps = remember { getAllPrivateIps() }
    var selectedIp by remember { mutableStateOf(allIps.firstOrNull()?.ip ?: "127.0.0.1") }
    var showIpDropdown by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<ServerStatus>(ServerStatus.Idle) }
    var liveFrame by remember { mutableStateOf<LiveFrame?>(null) }
    var frameSeq by remember { mutableStateOf(0L) }
    val scope = rememberCoroutineScope()
    var serverJob by remember { mutableStateOf<Job?>(null) }
    val serverRef = remember { AtomicReference<VideoServer?>(null) }

    DisposableEffect(Unit) {
        val server = VideoServer(
            port = STREAM_PORT,
            onListening = {
                scope.launch {
                    status = ServerStatus.Listening
                    Log.i("ServerScreen", "Listening")
                }
            },
            onClientConnected = { ip ->
                scope.launch {
                    status = ServerStatus.ClientConnected(ip)
                    Log.i("ServerScreen", "Client connected: $ip")
                }
            },
            onFrameReceived = { jpegBytes, _w, _h ->
                try {
                    val opts = BitmapFactory.Options().apply {
                        inPreferredConfig = Bitmap.Config.RGB_565
                    }
                    val bmp = BitmapFactory.decodeByteArray(
                        jpegBytes, 0, jpegBytes.size, opts
                    )
                    if (bmp != null) {
                        scope.launch {
                            frameSeq++
                            liveFrame = LiveFrame(bmp, frameSeq)
                            if (status !is ServerStatus.Streaming) {
                                status = ServerStatus.Streaming
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.e("ServerScreen", "Frame decode error: ${e.message}", e)
                }
            },
            onClientDisconnected = {
                scope.launch {
                    status = ServerStatus.Listening
                    liveFrame = null
                    Log.i("ServerScreen", "Client disconnected")
                }
            },
            onError = { msg ->
                scope.launch {
                    status = ServerStatus.Error(msg)
                    Log.e("ServerScreen", "Error: $msg")
                }
            }
        )
        serverRef.set(server)
        serverJob = scope.launch(Dispatchers.IO) { server.start() }

        onDispose {
            serverJob?.cancel()
            server.stop()
            serverRef.set(null)
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Surface(
            color = when (status) {
                is ServerStatus.Error -> MaterialTheme.colorScheme.errorContainer
                is ServerStatus.Streaming -> MaterialTheme.colorScheme.primaryContainer
                else -> MaterialTheme.colorScheme.surfaceVariant
            },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = when (val s = status) {
                    is ServerStatus.Idle -> "Başlatılıyor..."
                    is ServerStatus.Listening -> "Dinleniyor: $selectedIp:$STREAM_PORT"
                    is ServerStatus.ClientConnected -> "Bağlandı: ${s.ip}"
                    is ServerStatus.Streaming -> "Yayın Aktif"
                    is ServerStatus.Error -> "HATA: ${s.message}"
                },
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(12.dp)
            )
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when (status) {
                is ServerStatus.Listening, is ServerStatus.Idle -> {
                    val qrContent = "$selectedIp:$STREAM_PORT"
                    val qrBitmap = remember(qrContent) {
                        QrGenerator.createQrBitmap(qrContent, 512)
                    }
                    Column(
                        modifier = Modifier.fillMaxSize().padding(16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        if (allIps.size > 1) {
                            Box {
                                OutlinedButton(onClick = { showIpDropdown = true }) {
                                    Text(
                                        "Ağ: $selectedIp ▼",
                                        style = MaterialTheme.typography.bodyMedium
                                    )
                                }
                                DropdownMenu(
                                    expanded = showIpDropdown,
                                    onDismissRequest = { showIpDropdown = false }
                                ) {
                                    allIps.forEach { ipInfo ->
                                        DropdownMenuItem(
                                            text = {
                                                Column {
                                                    Text(
                                                        ipInfo.ip,
                                                        style = MaterialTheme.typography.bodyMedium
                                                    )
                                                    Text(
                                                        "${ipInfo.ifaceName}" +
                                                                if (ipInfo.isHotspot) " 🔥 hotspot" else "",
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                                    )
                                                }
                                            },
                                            onClick = {
                                                selectedIp = ipInfo.ip
                                                showIpDropdown = false
                                            }
                                        )
                                    }
                                }
                            }
                            Spacer(Modifier.height(12.dp))
                        } else if (allIps.size == 1) {
                            Text(
                                "Ağ: ${allIps[0].ip} (${allIps[0].ifaceName})",
                                style = MaterialTheme.typography.bodySmall
                            )
                            Spacer(Modifier.height(8.dp))
                        }

                        Text(
                            "Yardımcı Telefonla Okutun",
                            style = MaterialTheme.typography.titleMedium
                        )
                        Spacer(Modifier.height(12.dp))
                        Card(
                            modifier = Modifier.size(240.dp),
                            elevation = CardDefaults.cardElevation(8.dp)
                        ) {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Image(
                                    qrBitmap.asImageBitmap(),
                                    "QR",
                                    modifier = Modifier.size(220.dp)
                                )
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                        Text(qrContent, style = MaterialTheme.typography.bodyLarge)
                    }
                }
                is ServerStatus.Streaming, is ServerStatus.ClientConnected -> {
                    val frame = liveFrame
                    if (frame != null) {
                        Image(
                            frame.bitmap.asImageBitmap(),
                            "Canlı",
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        Box(
                            Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                CircularProgressIndicator()
                                Spacer(Modifier.height(16.dp))
                                Text("Görüntü bekleniyor...")
                            }
                        }
                    }
                }
                is ServerStatus.Error -> {
                    Column(
                        modifier = Modifier.fillMaxSize().padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Text(
                            "Sunucu Başlatılamadı",
                            style = MaterialTheme.typography.headlineSmall,
                            color = MaterialTheme.colorScheme.error
                        )
                        Spacer(Modifier.height(8.dp))
                        Text((status as ServerStatus.Error).message)
                    }
                }
            }
        }
    }
}

// ============================================================
// CLIENT (YARDIMCI TELEFON)
// ============================================================

@Composable
private fun ClientScreen() {
    var targetHost by remember { mutableStateOf<String?>(null) }
    var targetPort by remember { mutableStateOf(STREAM_PORT) }
    var status by remember { mutableStateOf<ClientStatus>(ClientStatus.Idle) }
    var videoClient by remember { mutableStateOf<VideoClient?>(null) }
    val scope = rememberCoroutineScope()

    DisposableEffect(Unit) {
        onDispose {
            videoClient?.disconnect()
            videoClient = null
        }
    }

    if (targetHost == null) {
        Box(modifier = Modifier.fillMaxSize()) {
            QrScannerView(modifier = Modifier.fillMaxSize()) { scanned ->
                Log.i("ClientScreen", "QR RAW = '$scanned'")
                val parts = scanned.split(":")
                if (parts.size != 2) {
                    status = ClientStatus.Error("Geçersiz QR: '$scanned'")
                    return@QrScannerView
                }
                val host = parts[0].trim()
                val port = parts[1].trim().toIntOrNull() ?: STREAM_PORT
                if (status is ClientStatus.Connecting) return@QrScannerView
                status = ClientStatus.Connecting(0)

                scope.launch(Dispatchers.IO) {
                    var successClient: VideoClient? = null
                    for (attempt in 1..30) {
                        withContext(Dispatchers.Main) {
                            status = ClientStatus.Connecting(attempt)
                        }
                        val c = VideoClient(host, port)
                        if (c.connect()) {
                            successClient = c
                            break
                        }
                        delay(1000)
                    }
                    withContext(Dispatchers.Main) {
                        if (successClient != null) {
                            targetHost = host
                            targetPort = port
                            videoClient = successClient
                            status = ClientStatus.Connected
                        } else {
                            status = ClientStatus.Error("Bağlantı kurulamadı: $host:$port")
                        }
                    }
                }
            }
            Text(
                "Ana Telefonun QR Kodunu Okutun",
                color = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 64.dp)
            )
            when (val s = status) {
                is ClientStatus.Error -> {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                    ) {
                        Text(
                            s.message,
                            modifier = Modifier.padding(16.dp),
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                    }
                }
                is ClientStatus.Connecting -> {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.dp
                            )
                            Spacer(Modifier.width(12.dp))
                            Text("Bağlanıyor... (deneme ${s.attempt}/30)")
                        }
                    }
                }
                else -> {}
            }
        }
    } else {
        val sendChannel = remember {
            Channel<Pair<ByteArray, Pair<Int, Int>>>(
                capacity = 1,
                onBufferOverflow = BufferOverflow.DROP_OLDEST
            )
        }
        LaunchedEffect(videoClient) {
            val vc = videoClient ?: return@LaunchedEffect
            for ((bytes, dims) in sendChannel) {
                val ok = vc.sendFrame(bytes, dims.first, dims.second)
                if (!ok) {
                    withContext(Dispatchers.Main) {
                        status = ClientStatus.Error("Gönderim hatası")
                    }
                    break
                } else if (status != ClientStatus.Streaming) {
                    withContext(Dispatchers.Main) {
                        status = ClientStatus.Streaming
                    }
                }
            }
        }
        Box(modifier = Modifier.fillMaxSize()) {
            CameraStreamPreview(modifier = Modifier.fillMaxSize()) { nv21, w, h ->
                sendChannel.trySend(nv21 to (w to h))
            }
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier.align(Alignment.TopCenter).fillMaxWidth()
            ) {
                Text(
                    "Gönderiliyor → $targetHost:$targetPort",
                    modifier = Modifier.padding(12.dp)
                )
            }
        }
    }
}