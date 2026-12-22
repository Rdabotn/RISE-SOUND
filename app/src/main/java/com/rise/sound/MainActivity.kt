package com.rise.sound

import android.content.Context
import android.content.ComponentName
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.os.IBinder
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.common.util.UnstableApi
import org.json.JSONArray
import org.json.JSONObject
import rikka.shizuku.Shizuku

private val Gold = Color(0xFFD6B36A)
private val Bg = Color(0xFF090909)
private val Panel = Color(0xFF171717)
private data class SoundPad(val id: String, val name: String, val uri: String)
private data class TargetApp(val label: String, val packageName: String)

@OptIn(UnstableApi::class)
class MainActivity : ComponentActivity() {
    private lateinit var player: ExoPlayer
    private lateinit var micTap: MicTapAudioProcessor
    private var shizukuState by mutableStateOf("لم يتم الفحص")
    private var targetApps by mutableStateOf<List<TargetApp>>(emptyList())
    private var selectedTarget by mutableStateOf<TargetApp?>(null)
    private var audioEngine: IAudioEngine? = null
    private var engineState by mutableStateOf("محرك Shizuku غير متصل")
    private var routeState by mutableStateOf("مسار المايك متوقف")
    private var routeActive = false
    private var voiceGain by mutableFloatStateOf(1f)
    private var mediaGain by mutableFloatStateOf(1f)
    private var serviceBound = false
    private var serviceBinding = false
    private val serviceArgs by lazy {
        Shizuku.UserServiceArgs(ComponentName(this, ShellAudioService::class.java))
            .tag("rise-sound-audio-engine")
            .version(1)
            .processNameSuffix("rise_audio")
            .daemon(false)
            .debuggable(BuildConfig.DEBUG)
    }
    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            audioEngine = IAudioEngine.Stub.asInterface(service)
            micTap.setEngine(audioEngine)
            try { audioEngine?.setVolumes(voiceGain, mediaGain) } catch (_: Throwable) {}
            serviceBound = true
            serviceBinding = false
            engineState = try { audioEngine?.diagnostics() ?: "لم يتم إنشاء محرك الصوت" }
                catch (t: Throwable) { "تعذّر قراءة حالة المحرك: ${t.message}" }
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            audioEngine = null
            micTap.setEngine(null)
            serviceBound = false
            serviceBinding = false
            routeActive = false
            micTap.setForwarding(false)
            stopMicKeepAlive()
            routeState = "انقطع اتصال محرك الصوت"
            engineState = "خدمة Shizuku غير متصلة"
        }
    }
    private val permissionRequestCode = 7314
    private val permissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == permissionRequestCode) {
            refreshShizukuState()
            if (grantResult == PackageManager.PERMISSION_GRANTED) bindAudioService()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        micTap = MicTapAudioProcessor()
        val renderersFactory = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): AudioSink? {
                return DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(false)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .setAudioProcessors(arrayOf(micTap))
                    .build()
            }
        }
        player = ExoPlayer.Builder(this, renderersFactory).build()
        Shizuku.addRequestPermissionResultListener(permissionListener)
        loadTargetApps()
        refreshShizukuState()
        setContent {
            RiseSoundScreen(
                this, player, shizukuState, targetApps, selectedTarget,
                engineState, routeState, voiceGain, mediaGain,
                { selectedTarget = it }, { requestShizukuPermission() },
                { startAudioRoute() }, { stopAudioRoute() }, { uri -> playPadToMic(uri) },
                { voice, media ->
                    voiceGain = voice
                    mediaGain = media
                    try { audioEngine?.setVolumes(voice, media) } catch (_: Throwable) {}
                }
            )
        }
    }

    private fun loadTargetApps() {
        val candidates = listOf(
            TargetApp("PUBG Mobile (Global)", "com.tencent.ig"),
            TargetApp("PUBG Mobile (KR)", "com.pubg.krmobile"),
            TargetApp("PUBG Mobile (VN)", "com.vng.pubgmobile"),
            TargetApp("Telegram", "org.telegram.messenger"),
            TargetApp("Instagram (المكالمات)", "com.instagram.android"),
            TargetApp("Discord", "com.discord")
        )
        targetApps = candidates.filter {
            try { packageManager.getPackageInfo(it.packageName, 0); true }
            catch (_: PackageManager.NameNotFoundException) { false }
        }
        selectedTarget = targetApps.firstOrNull()
    }

    private fun refreshShizukuState() {
        shizukuState = when {
            !Shizuku.pingBinder() -> "Shizuku غير مشغّل"
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED -> "متصل — الإذن ممنوح"
            else -> "Shizuku يعمل — يحتاج إذنًا"
        }
    }

    private fun requestShizukuPermission() {
        if (!Shizuku.pingBinder()) shizukuState = "شغّل Shizuku أولًا"
        else if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
            refreshShizukuState()
            bindAudioService()
        } else Shizuku.requestPermission(permissionRequestCode)
    }

    private fun bindAudioService() {
        if (!Shizuku.pingBinder()) {
            engineState = "Shizuku غير متصل"
            return
        }
        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            engineState = "امنح RISE SOUND إذن Shizuku أولًا"
            return
        }
        if (serviceBound || serviceBinding) return
        try {
            serviceBinding = true
            Shizuku.bindUserService(serviceArgs, serviceConnection)
            engineState = "جارٍ تشغيل خدمة الصوت بصلاحيات Shell…"
        } catch (t: Throwable) {
            serviceBinding = false
            engineState = "فشل تشغيل خدمة Shell: ${t.message}"
        }
    }

    private fun startAudioRoute() {
        val target = selectedTarget
        if (target == null) { routeState = "اختر تطبيقًا مستهدفًا أولًا"; return }
        val engine = audioEngine
        if (engine == null) { bindAudioService(); routeState = "اتصل بمحرك Shizuku أولًا"; return }
        Thread({
            try {
                val uid = packageManager.getApplicationInfo(target.packageName, 0).uid
                val result = engine.startRoute(uid)
                runOnUiThread {
                    routeState = result
                    routeActive = result.startsWith("تم تسجيل مسار الحقن")
                    micTap.setForwarding(routeActive)
                    if (routeActive) startMicKeepAlive() else stopMicKeepAlive()
                    engineState = try { engine.diagnostics() } catch (_: Throwable) { "محرك الصوت غير متاح" }
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    routeActive = false
                    micTap.setForwarding(false)
                    routeState = "فشل تشغيل المسار: ${t.message}"
                }
            }
        }, "RISE-Start-Audio-Route").start()
    }

    private fun stopAudioRoute() {
        Thread({
            try { audioEngine?.stopRoute() } catch (_: Throwable) {}
            runOnUiThread {
                routeActive = false
                micTap.setForwarding(false)
                stopMicKeepAlive()
                routeState = "تم إيقاف الحقن واستعادة المايك"
            }
        }, "RISE-Stop-Audio-Route").start()
    }

    private fun playPadToMic(uri: String) {
        val engine = audioEngine
        if (engine != null && routeActive) {
            PcmFileStreamer.stream(this, Uri.parse(uri), engine) { result ->
                runOnUiThread { routeState = result }
            }
        } else {
            playPad(this, uri)
            routeState = "شغّلت المؤثر محليًا؛ شغّل مسار المايك لإرساله للطرف الآخر"
        }
    }

    private fun startMicKeepAlive() {
        try {
            val intent = android.content.Intent(this, MicKeepAliveService::class.java)
            startForegroundService(intent)
        } catch (t: Throwable) {
            engineState = "تعذّر تشغيل خدمة الاستمرار: ${t.message}"
        }
    }

    private fun stopMicKeepAlive() {
        try { stopService(android.content.Intent(this, MicKeepAliveService::class.java)) } catch (_: Throwable) {}
    }

    override fun onResume() {
        super.onResume()
        refreshShizukuState()
        if (Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) bindAudioService()
    }
    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(permissionListener)
        try { audioEngine?.stopRoute() } catch (_: Throwable) {}
        stopMicKeepAlive()
        if (serviceBound || serviceBinding) try { Shizuku.unbindUserService(serviceArgs, serviceConnection, true) } catch (_: Throwable) {}
        micTap.close()
        player.release()
        super.onDestroy()
    }
}

@Composable
private fun RiseSoundScreen(
    context: Context, player: ExoPlayer, shizukuState: String,
    targetApps: List<TargetApp>, selectedTarget: TargetApp?,
    engineState: String, routeState: String, voiceGain: Float, mediaGain: Float,
    onTargetSelected: (TargetApp) -> Unit, onConnectShizuku: () -> Unit,
    onStartRoute: () -> Unit, onStopRoute: () -> Unit, onPlayPad: (String) -> Unit,
    onVolumesChanged: (Float, Float) -> Unit
) {
    val prefs = remember { context.getSharedPreferences("rise_sound", Context.MODE_PRIVATE) }
    var pads by remember { mutableStateOf(loadPads(prefs)) }
    var trackName by remember { mutableStateOf("لم يتم اختيار ملف") }
    var isPlaying by remember { mutableStateOf(false) }
    var duration by remember { mutableLongStateOf(0L) }
    var position by remember { mutableLongStateOf(0L) }
    var dragging by remember { mutableStateOf(false) }
    var targetExpanded by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("جاهز") }

    val musicPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try { context.contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
            player.setMediaItem(MediaItem.fromUri(uri)); player.prepare(); player.playWhenReady = true
            trackName = uri.lastPathSegment?.substringAfterLast('/') ?: "ملف صوتي"
            isPlaying = true
        }
    }
    val padPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try { context.contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
            val name = uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':') ?: "مؤثر ${pads.size + 1}"
            val item = SoundPad(java.util.UUID.randomUUID().toString(), name.take(32), uri.toString())
            pads = pads + item; savePads(prefs, pads); status = "تمت إضافة ${item.name}"
        }
    }

    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) { isPlaying = playing }
            override fun onPlaybackStateChanged(state: Int) {
                duration = player.duration.coerceAtLeast(0L)
                if (state == Player.STATE_READY) position = player.currentPosition
            }
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener) }
    }
    LaunchedEffect(player, dragging) {
        while (true) {
            if (!dragging) { position = player.currentPosition.coerceAtLeast(0L); duration = player.duration.coerceAtLeast(0L) }
            kotlinx.coroutines.delay(250)
        }
    }

    MaterialTheme(colorScheme = darkColorScheme(primary = Gold, background = Bg, surface = Panel)) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).background(Bg).padding(horizontal = 16.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("RISE", color = Gold, fontSize = 13.sp, fontWeight = FontWeight.Bold, letterSpacing = 6.sp)
                    Text("SOUND", color = Color.White, fontSize = 29.sp, fontWeight = FontWeight.Black, letterSpacing = 2.sp)
                }
                Surface(color = Panel, shape = RoundedCornerShape(50)) { Text("BETA 0.6", color = Gold, modifier = Modifier.padding(horizontal = 13.dp, vertical = 8.dp), fontSize = 10.sp) }
            }
            Card(colors = CardDefaults.cardColors(containerColor = Panel), shape = RoundedCornerShape(20.dp)) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionTitle("MUSIC PLAYER")
                    Text(trackName, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                    Slider(value = if (duration > 0) position.toFloat().coerceIn(0f, duration.toFloat()) else 0f,
                        onValueChange = { dragging = true; position = it.toLong() },
                        onValueChangeFinished = { player.seekTo(position); dragging = false },
                        valueRange = 0f..duration.coerceAtLeast(1L).toFloat(),
                        colors = SliderDefaults.colors(thumbColor = Gold, activeTrackColor = Gold))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(formatTime(position), color = Color.Gray, fontSize = 11.sp)
                        Text(formatTime(duration), color = Color.Gray, fontSize = 11.sp)
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { player.seekTo((player.currentPosition - 10_000).coerceAtLeast(0L)) }) { Text("-10", color = Color.White) }
                        FilledIconButton(onClick = { if (player.isPlaying) player.pause() else player.play() }, colors = IconButtonDefaults.filledIconButtonColors(containerColor = Gold, contentColor = Bg), modifier = Modifier.size(54.dp)) {
                            Icon(if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow, contentDescription = "تشغيل أو إيقاف", modifier = Modifier.size(30.dp))
                        }
                        TextButton(onClick = { player.seekTo((player.currentPosition + 10_000).coerceAtMost(duration)) }) { Text("+10", color = Color.White) }
                        IconButton(onClick = { player.stop(); isPlaying = false }) { Icon(Icons.Default.Stop, contentDescription = "إيقاف", tint = Color.White) }
                    }
                    OutlinedButton(onClick = { musicPicker.launch(arrayOf("audio/*")) }, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.outlinedButtonColors(contentColor = Gold)) {
                        Icon(Icons.Default.FolderOpen, contentDescription = null); Spacer(Modifier.width(8.dp)); Text("اختيار أغنية")
                    }
                }
            }
            Card(colors = CardDefaults.cardColors(containerColor = Panel), shape = RoundedCornerShape(20.dp)) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        SectionTitle("SOUNDPAD"); Spacer(Modifier.weight(1f))
                        IconButton(onClick = { padPicker.launch(arrayOf("audio/*")) }) { Icon(Icons.Default.Add, contentDescription = "إضافة مؤثر", tint = Gold) }
                    }
                    Text("اضغط على المؤثر لإرساله إلى المايك. صوت الأغنية الجاري تشغيلها يُلتقط من مشغّل Media3 تلقائيًا عند تفعيل المسار.", color = Color.LightGray, fontSize = 11.sp)
                    if (pads.isEmpty()) Text("لا توجد مؤثرات بعد. أضف ملفات MP3 أو WAV أو M4A.", color = Color.Gray, fontSize = 12.sp, modifier = Modifier.padding(vertical = 12.dp))
                    else LazyColumn(Modifier.heightIn(max = 210.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        items(pads, key = { it.id }) { pad ->
                            Row(Modifier.fillMaxWidth().background(Color(0xFF242018), RoundedCornerShape(12.dp)).padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(pad.name, color = Color.White, modifier = Modifier.weight(1f), maxLines = 1, fontSize = 13.sp)
                                IconButton(onClick = { onPlayPad(pad.uri) }) { Icon(Icons.Default.PlayArrow, contentDescription = "تشغيل ${pad.name}", tint = Gold) }
                                IconButton(onClick = { pads = pads.filterNot { it.id == pad.id }; savePads(prefs, pads) }) { Icon(Icons.Default.Delete, contentDescription = "حذف ${pad.name}", tint = Color.Gray) }
                            }
                        }
                    }
                    Text(status, color = Gold, fontSize = 10.sp)
                }
            }
            Card(colors = CardDefaults.cardColors(containerColor = Panel), shape = RoundedCornerShape(20.dp)) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SectionTitle("MICROPHONE ROUTING")
                    Text("Shizuku: $shizukuState", color = Color.White, fontSize = 12.sp)
                    Box {
                        OutlinedButton(onClick = { targetExpanded = true }, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.outlinedButtonColors(contentColor = Gold)) { Text(selectedTarget?.label ?: "لم يتم العثور على تطبيق مدعوم") }
                        DropdownMenu(expanded = targetExpanded, onDismissRequest = { targetExpanded = false }) {
                            targetApps.forEach { app -> DropdownMenuItem(text = { Text(app.label) }, onClick = { onTargetSelected(app); targetExpanded = false }) }
                        }
                    }
                    OutlinedButton(onClick = onConnectShizuku, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.outlinedButtonColors(contentColor = Gold)) { Text("فحص / طلب صلاحية Shizuku") }
                    Text("Shell engine: $engineState", color = Color.LightGray, fontSize = 10.sp)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = onStartRoute, modifier = Modifier.weight(1f), colors = ButtonDefaults.buttonColors(containerColor = Gold, contentColor = Bg)) { Text("بدء مسار المايك") }
                        OutlinedButton(onClick = onStopRoute, modifier = Modifier.weight(1f), colors = ButtonDefaults.outlinedButtonColors(contentColor = Gold)) { Text("إيقاف") }
                    }
                    Text(routeState, color = Color(0xFFFFCC80), fontSize = 11.sp)
                    Text("مستوى صوتك: ${(voiceGain * 100).toInt()}%", color = Color.LightGray, fontSize = 10.sp)
                    Slider(value = voiceGain, onValueChange = { onVolumesChanged(it, mediaGain) }, valueRange = 0f..2f,
                        colors = SliderDefaults.colors(thumbColor = Gold, activeTrackColor = Gold))
                    Text("مستوى الأغاني والمؤثرات: ${(mediaGain * 100).toInt()}%", color = Color.LightGray, fontSize = 10.sp)
                    Slider(value = mediaGain, onValueChange = { onVolumesChanged(voiceGain, it) }, valueRange = 0f..2f,
                        colors = SliderDefaults.colors(thumbColor = Gold, activeTrackColor = Gold))
                    Text("بعد بدء المسار، افتح مايك التطبيق المستهدف. مشغّل الأغاني والمؤثرات يرسلان الصوت إلى المايك؛ أوقف المسار لإرجاع المايك الطبيعي.", color = Color.Gray, fontSize = 10.sp)
                }
            }
            Spacer(Modifier.height(8.dp))
            Text("RISE SOUND • BUILT FOR YOUR VOICE", color = Color.DarkGray, fontSize = 9.sp, letterSpacing = 1.3.sp, modifier = Modifier.align(Alignment.CenterHorizontally))
        }
    }
}

@Composable private fun SectionTitle(text: String) { Text(text, color = Gold, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp) }

private fun playPad(context: Context, uri: String) {
    val mp = MediaPlayer()
    try {
        mp.setDataSource(context, Uri.parse(uri))
        mp.setOnPreparedListener { it.start() }
        mp.setOnCompletionListener { it.release() }
        mp.setOnErrorListener { p, _, _ -> p.release(); true }
        mp.prepareAsync()
    } catch (_: Exception) { mp.release() }
}

private fun loadPads(prefs: android.content.SharedPreferences): List<SoundPad> = try {
    val array = JSONArray(prefs.getString("pads", "[]"))
    (0 until array.length()).map { i -> array.getJSONObject(i).let { SoundPad(it.getString("id"), it.getString("name"), it.getString("uri")) } }
} catch (_: Exception) { emptyList() }

private fun savePads(prefs: android.content.SharedPreferences, pads: List<SoundPad>) {
    val array = JSONArray()
    pads.forEach { array.put(JSONObject().put("id", it.id).put("name", it.name).put("uri", it.uri)) }
    prefs.edit().putString("pads", array.toString()).apply()
}

private fun formatTime(ms: Long): String {
    if (ms <= 0L) return "00:00"
    val seconds = ms / 1000
    return "%02d:%02d".format(seconds / 60, seconds % 60)
}
