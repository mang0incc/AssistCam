package com.mango.helpercam

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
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
import kotlin.math.roundToInt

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
    val context = LocalContext.current
    val allIps = remember { getAllPrivateIps() }
    var selectedIp by remember { mutableStateOf(allIps.firstOrNull()?.ip ?: "127.0.0.1") }
    var showIpDropdown by remember { mutableStateOf(false) }

    val status by com.mango.helpercam.service.StreamService.statusFlow.collectAsState()
    val liveFrame by com.mango.helpercam.service.StreamService.frameFlow.collectAsState()

    val notifLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* izin sonucu — yoksa da çalışır */ }

    LaunchedEffect(Unit) {
        if (ContextCompat.checkSelfPermission(
                context, Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        com.mango.helpercam.service.StreamService.start(context)
    }

    DisposableEffect(Unit) {
        onDispose {
            com.mango.helpercam.service.StreamService.stop(context)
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
                                    Text("Ağ: $selectedIp ▼",
                                        style = MaterialTheme.typography.bodyMedium)
                                }
                                DropdownMenu(
                                    expanded = showIpDropdown,
                                    onDismissRequest = { showIpDropdown = false }
                                ) {
                                    allIps.forEach { ipInfo ->
                                        DropdownMenuItem(
                                            text = {
                                                Column {
                                                    Text(ipInfo.ip,
                                                        style = MaterialTheme.typography.bodyMedium)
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
                            Text("Ağ: ${allIps[0].ip} (${allIps[0].ifaceName})",
                                style = MaterialTheme.typography.bodySmall)
                            Spacer(Modifier.height(8.dp))
                        }

                        Text("Yardımcı Telefonla Okutun",
                            style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.height(12.dp))
                        Card(modifier = Modifier.size(240.dp),
                            elevation = CardDefaults.cardElevation(8.dp)) {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Image(qrBitmap.asImageBitmap(), "QR",
                                    modifier = Modifier.size(220.dp))
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                        Text(qrContent, style = MaterialTheme.typography.bodyLarge)
                        Spacer(Modifier.height(16.dp))
                        Text(
                            "ℹ️ Ekranı kapatsanız bile yayın devam eder.\nBildirim çubuğundan durdurabilirsiniz.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                    }
                }
                is ServerStatus.Streaming, is ServerStatus.ClientConnected -> {
                    VideoCanvas(liveFrame = liveFrame)
                }
                is ServerStatus.Error -> {
                    Column(
                        modifier = Modifier.fillMaxSize().padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Text("Sunucu Başlatılamadı",
                            style = MaterialTheme.typography.headlineSmall,
                            color = MaterialTheme.colorScheme.error)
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
    val context = LocalContext.current
    val activity = context as? android.app.Activity

    DisposableEffect(Unit) {
        activity?.window?.addFlags(
            android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        )
        onDispose {
            activity?.window?.clearFlags(
                android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
            )
        }
    }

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
                    "Gönderiliyor → $targetHost:$targetPort (ekran açık kalmalı)",
                    modifier = Modifier.padding(12.dp)
                )
            }
        }
    }
}

// ============================================================
// FOTOĞRAF YÜKLEYİCİ
// ============================================================

fun loadBitmapFromUri(context: Context, uri: Uri): Bitmap? {
    return try {
        val source = ImageDecoder.createSource(context.contentResolver, uri)
        ImageDecoder.decodeBitmap(source) { decoder, _, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
    } catch (e: Exception) {
        Log.e("PhotoPicker", "Failed to load: ${e.message}", e)
        try {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream)
            }
        } catch (e2: Exception) {
            null
        }
    }
}

// ============================================================
// VIDEO CANVAS — ZOOM + PAN + FOTOĞRAF OVERLAY
// ============================================================

@Composable
private fun VideoCanvas(liveFrame: LiveFrame?) {
    val context = LocalContext.current
    val activity = context as? android.app.Activity
    val density = LocalDensity.current

    var scale by remember { mutableStateOf(1f) }
    var offsetX by remember { mutableStateOf(0f) }
    var offsetY by remember { mutableStateOf(0f) }
    var screenSize by remember { mutableStateOf(IntSize.Zero) }

    var overlayBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var photoX by remember { mutableStateOf(0f) }
    var photoY by remember { mutableStateOf(0f) }
    var photoWidth by remember { mutableStateOf(0f) }
    var photoHeight by remember { mutableStateOf(0f) }
    var photoAspectRatio by remember { mutableStateOf(1f) }
    var photoOpacity by remember { mutableStateOf(0.5f) }
    var photoMoveMode by remember { mutableStateOf(false) }

    DisposableEffect(Unit) {
        activity?.window?.addFlags(
            android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        )
        onDispose {
            activity?.window?.clearFlags(
                android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
            )
        }
    }

    BackHandler(enabled = photoMoveMode) {
        photoMoveMode = false
    }

    val photoPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null && screenSize.width > 0) {
            val bmp = loadBitmapFromUri(context, uri)
            if (bmp != null) {
                val aspect = bmp.width.toFloat() / bmp.height.toFloat()
                photoAspectRatio = aspect
                val w = screenSize.width * 0.6f
                val h = w / aspect
                photoWidth = w
                photoHeight = h
                photoX = (screenSize.width - w) / 2f
                photoY = (screenSize.height - h) / 2f
                overlayBitmap = bmp
                photoMoveMode = false
                scale = 1f
                offsetX = 0f
                offsetY = 0f
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .onSizeChanged { screenSize = it }
                .pointerInput(photoMoveMode) {
                    if (photoMoveMode) return@pointerInput
                    detectTransformGestures { centroid, pan, zoom, _ ->
                        val newScale = (scale * zoom).coerceIn(0.5f, 15f)
                        val zoomRatio = newScale / scale
                        offsetX = centroid.x - (centroid.x - offsetX) * zoomRatio + pan.x
                        offsetY = centroid.y - (centroid.y - offsetY) * zoomRatio + pan.y
                        scale = newScale
                        if (screenSize.width > 0) {
                            val maxOffX = screenSize.width * 0.8f
                            val maxOffY = screenSize.height * 0.8f
                            offsetX = offsetX.coerceIn(-maxOffX * scale, maxOffX)
                            offsetY = offsetY.coerceIn(-maxOffY * scale, maxOffY)
                        }
                    }
                }
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    translationX = offsetX
                    translationY = offsetY
                    transformOrigin = TransformOrigin(0f, 0f)
                }
        ) {
            liveFrame?.let { frame ->
                Image(
                    bitmap = frame.bitmap.asImageBitmap(),
                    contentDescription = "Live",
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Fit
                )
            }

            overlayBitmap?.let { bmp ->
                Box(
                    modifier = Modifier
                        .offset { IntOffset(photoX.roundToInt(), photoY.roundToInt()) }
                        .size(
                            with(density) { photoWidth.toDp() },
                            with(density) { photoHeight.toDp() }
                        )
                ) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = "Overlay",
                        alpha = photoOpacity,
                        modifier = Modifier
                            .fillMaxSize()
                            .then(
                                if (photoMoveMode) {
                                    Modifier
                                        .border(2.dp, Color.Yellow)
                                        .pointerInput(Unit) {
                                            detectDragGestures { change, dragAmount ->
                                                change.consume()
                                                photoX += dragAmount.x / scale
                                                photoY += dragAmount.y / scale
                                            }
                                        }
                                } else {
                                    Modifier.pointerInput(Unit) {
                                        detectTapGestures(
                                            onDoubleTap = { photoMoveMode = true }
                                        )
                                    }
                                }
                            )
                    )

                    // Resize handle — sadece anchor modunda
                    if (photoMoveMode) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .offset(x = 12.dp, y = 12.dp)
                                .graphicsLayer {
                                    scaleX = 1f / scale
                                    scaleY = 1f / scale
                                    transformOrigin = TransformOrigin(1f, 1f)
                                }
                                .size(48.dp)
                                .background(Color.Yellow, CircleShape)
                                .border(2.dp, Color.Black, CircleShape)
                                .pointerInput(Unit) {
                                    detectDragGestures { change, dragAmount ->
                                        change.consume()
                                        val dx = dragAmount.x / scale
                                        val dy = dragAmount.y / scale
                                        val delta =
                                            if (kotlin.math.abs(dx) > kotlin.math.abs(dy))
                                                dx else dy
                                        val newWidth = (photoWidth + delta)
                                            .coerceIn(120f, screenSize.width * 2f)
                                        photoWidth = newWidth
                                        photoHeight = newWidth / photoAspectRatio
                                    }
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                "◢",
                                color = Color.Black,
                                style = MaterialTheme.typography.titleMedium
                            )
                        }
                    }
                }
            }
        }

        // Sağ üst köşe — Sıfırla + Fotoğraf Ekle
        Column(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(52.dp)
                    .background(Color.Black.copy(alpha = 0.6f), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                IconButton(onClick = {
                    scale = 1f
                    offsetX = 0f
                    offsetY = 0f
                }) {
                    Text("↺", color = Color.White,
                        style = MaterialTheme.typography.titleLarge)
                }
            }
            Box(
                modifier = Modifier
                    .size(52.dp)
                    .background(Color.Black.copy(alpha = 0.6f), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                IconButton(onClick = { photoPicker.launch("image/*") }) {
                    Text("＋", color = Color.White,
                        style = MaterialTheme.typography.titleLarge)
                }
            }
        }

        // Alt panel — fotoğraf varsa
        if (overlayBitmap != null) {
            Surface(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth(),
                color = Color.Black.copy(alpha = 0.75f)
            ) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "Opaklık: ${(photoOpacity * 100).roundToInt()}%",
                            color = Color.White,
                            style = MaterialTheme.typography.bodySmall
                        )
                        Spacer(Modifier.width(12.dp))
                        Slider(
                            value = photoOpacity,
                            onValueChange = { photoOpacity = it },
                            valueRange = 0f..1f,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = { photoMoveMode = !photoMoveMode },
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (photoMoveMode) Color.Yellow else Color.DarkGray
                            )
                        ) {
                            Text(
                                text = if (photoMoveMode) "Taşımayı Bitir" else "Fotoğrafı Taşı",
                                color = if (photoMoveMode) Color.Black else Color.White
                            )
                        }
                        Button(
                            onClick = {
                                overlayBitmap = null
                                photoMoveMode = false
                            },
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFFB00020)
                            )
                        ) {
                            Text("Kaldır", color = Color.White)
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = if (photoMoveMode)
                            "📌 Sarı nokta = boyutlandır  •  Sarı çerçeve içinde sürükle = taşı"
                        else
                            "💡 Fotoğrafa çift dokun → taşıma + boyutlandırma modu",
                        color = if (photoMoveMode) Color.Yellow else Color.White.copy(alpha = 0.7f),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        }
    }
}