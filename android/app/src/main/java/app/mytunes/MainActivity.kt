package app.mytunes

import android.Manifest
import android.content.ComponentName
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import kotlin.concurrent.thread
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject

private data class Now(val id: String? = null, val title: String = "", val artist: String = "", val album: String = "", val playing: Boolean = false, val shuffle: Boolean = false, val repeat: Int = 0, val position: Long = 0, val duration: Long = 1)
private data class Song(val id: String, val title: String, val artist: String, val album: String)

// фон, карточки, текст, акцент
private val themes = listOf(
    listOf(0xFF2A200C, 0xFF34270F, 0xFFF3EBDD, 0xFFB07B1F),
    listOf(0xFF0B0D17, 0xFF15192B, 0xFFF1F5F9, 0xFF6366F1),
    listOf(0xFF121212, 0xFF1E1E1E, 0xFFEAEAEA, 0xFF1DB954),
    listOf(0xFF161412, 0xFF231F1C, 0xFFF5EFE6, 0xFFE5A93C),
    listOf(0xFF0F1115, 0xFF1A1D24, 0xFFF3F4F6, 0xFF00E5FF),
)

class MainActivity : ComponentActivity() {
    private var future: ListenableFuture<MediaController>? = null
    private var player by mutableStateOf<MediaController?>(null)
    private var songs by mutableStateOf(listOf<Song>())
    private var version by mutableIntStateOf(0)
    private var granted by mutableStateOf(false)
    private val audio = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE
    private val ask = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { load() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { key(version) { App() } }
        request()
    }

    private fun request() {
        val needed = mutableListOf(audio)
        if (Build.VERSION.SDK_INT >= 33) needed += Manifest.permission.POST_NOTIFICATIONS
        if (Build.VERSION.SDK_INT >= 37) needed += "android.permission.ACCESS_LOCAL_NETWORK"
        ask.launch(needed.toTypedArray())
    }

    override fun onStart() {
        super.onStart()
        val f = MediaController.Builder(this, SessionToken(this, ComponentName(this, PlaybackService::class.java))).buildAsync()
        future = f
        f.addListener({ if (!f.isCancelled) player = runCatching { f.get() }.getOrNull() }, mainExecutor)
    }

    override fun onStop() {
        player = null
        future?.let { MediaController.releaseFuture(it) }
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        load()
    }

    private fun load() {
        granted = checkSelfPermission(audio) == PackageManager.PERMISSION_GRANTED
        if (!granted) return
        thread {
            val list = mutableListOf<Song>()
            contentResolver.query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, arrayOf("_id", "title", "artist", "album"), "is_music != 0", null, "title COLLATE NOCASE")?.use { c ->
                while (c.moveToNext()) list += Song(c.getString(0), c.getString(1) ?: "", c.getString(2) ?: "", c.getString(3) ?: "")
            }
            runOnUiThread { songs = list }
        }
    }

    private fun play(list: List<Song>, index: Int) {
        player?.run {
            val items = list.map {
                val data = MediaMetadata.Builder().setTitle(it.title).setArtist(it.artist).setAlbumTitle(it.album).build()
                MediaItem.Builder().setMediaId(it.id).setMediaMetadata(data).build()
            }
            setMediaItems(items, index, 0L)
            prepare()
            play()
        }
    }

    @Composable
    private fun App() {
        val prefs = remember { getSharedPreferences("mytunes", MODE_PRIVATE) }
        var theme by remember { mutableIntStateOf(prefs.getInt("look", 4)) }
        var favs by remember { mutableStateOf(prefs.getStringSet("fav", emptySet())!!.toSet()) }
        var lists by remember {
            val json = JSONObject(prefs.getString("lists", "{}")!!)
            mutableStateOf(json.keys().asSequence().associateWith { k -> json.getJSONArray(k).let { a -> List(a.length()) { a.getString(it) } } })
        }
        var tab by remember { mutableIntStateOf(0) }
        var view by remember { mutableStateOf("Все") }
        var group by remember { mutableStateOf<String?>(null) }
        var query by remember { mutableStateOf<String?>(null) }
        var newName by remember { mutableStateOf<String?>(null) }
        var newTrack by remember { mutableStateOf<String?>(null) }
        var syncing by remember { mutableStateOf(false) }
        var topMenu by remember { mutableStateOf(false) }
        fun save(next: Map<String, List<String>>) {
            lists = next
            prefs.edit().putString("lists", JSONObject(next.mapValues { JSONArray(it.value) }).toString()).apply()
        }
        fun like(id: String) {
            favs = if (id in favs) favs - id else favs + id
            prefs.edit().putStringSet("fav", favs).apply()
        }
        val now by produceState(Now(), player) {
            while (true) {
                value = player?.let { p ->
                    val m = p.mediaMetadata
                    Now(p.currentMediaItem?.mediaId, m.title?.toString() ?: "", m.artist?.toString() ?: "", m.albumTitle?.toString() ?: "", p.isPlaying, p.shuffleModeEnabled, p.repeatMode, p.currentPosition, p.duration.coerceAtLeast(1))
                } ?: Now()
                delay(500)
            }
        }
        val t = themes[theme % themes.size]
        val accent = Color(t[3])
        val card = Color(t[1])
        val soft = Color(0xFF9AA4B5)
        val byId = remember(songs) { songs.associateBy { it.id } }
        val field: ((Song) -> String)? = when (view) {
            "Исполнители" -> { s -> s.artist }
            "Альбомы" -> { s -> s.album }
            else -> null
        }
        var shown = when {
            view == "Избранное" -> songs.filter { it.id in favs }
            view in lists -> lists.getValue(view).mapNotNull { byId[it] }
            else -> songs
        }
        if (field != null && group != null) shown = shown.filter { field(it) == group }
        query?.let { q -> shown = shown.filter { "${it.title} ${it.artist} ${it.album}".contains(q, ignoreCase = true) } }
        val scroll = rememberLazyListState()
        BackHandler(group != null || query != null || tab != 0) {
            if (group != null) group = null else if (query != null) query = null else tab = 0
        }

        @Composable
        fun controls(big: Boolean) {
            val size = if (big) 30.dp else 22.dp
            val box = if (big) 48.dp else 36.dp
            Act(Icons.shuffle, "Случайный порядок", if (now.shuffle) accent else Color.White, size, box) { player?.shuffleModeEnabled = !now.shuffle }
            Act(Icons.previous, "Назад", Color.White, size, box) { player?.seekToPrevious() }
            val toggle = { player?.let { if (it.isPlaying) it.pause() else if (it.mediaItemCount > 0) it.play() else if (shown.isNotEmpty()) play(shown, 0) }; Unit }
            val icon = if (now.playing) Icons.pause else Icons.play
            if (big) IconButton(toggle, Modifier.size(60.dp).background(Color.White, CircleShape)) { Icon(icon, "Играть или пауза", Modifier.size(32.dp), Color(0xFF0A0E14)) }
            else Act(icon, "Играть или пауза", Color.White, 26.dp, box, toggle)
            Act(Icons.next, "Дальше", Color.White, size, box) { player?.seekToNext() }
            Act(if (now.repeat == Player.REPEAT_MODE_ONE) Icons.repeatOne else Icons.repeat, "Повтор", if (now.repeat != Player.REPEAT_MODE_OFF) accent else Color.White, size, box) {
                player?.repeatMode = (now.repeat + 1) % 3
            }
        }

        MaterialTheme(colorScheme = darkColorScheme(background = Color(t[0]), surface = card, onBackground = Color(t[2]), onSurface = Color(t[2]), primary = accent)) {
            Surface(Modifier.fillMaxSize(), color = Color(t[0])) {
                Column(Modifier.safeDrawingPadding()) {
                    Row(Modifier.padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("MyTunes", Modifier.weight(1f), color = accent, fontSize = 34.sp, fontWeight = FontWeight.Medium)
                        Act(Icons.search, "Поиск", accent, 28.dp, 48.dp) { query = if (query == null) "" else null; if (tab > 1) tab = 0 }
                        Box {
                            Act(Icons.more, "Меню", accent, 28.dp, 48.dp) { topMenu = true }
                            DropdownMenu(topMenu, { topMenu = false }) {
                                DropdownMenuItem({ Text("Новый плейлист") }, { topMenu = false; newTrack = null; newName = "" })
                                if (view in lists) DropdownMenuItem({ Text("Удалить плейлист «$view»") }, { topMenu = false; save(lists - view); view = "Все" })
                            }
                        }
                    }
                    query?.let { q -> OutlinedTextField(q, { query = it }, Modifier.fillMaxWidth().padding(horizontal = 16.dp), label = { Text("Поиск") }, singleLine = true) }

                    if (tab <= 1) LazyColumn(Modifier.weight(1f), state = scroll) {
                        if (!granted) item {
                            Column(Modifier.padding(16.dp)) {
                                Text("Нужен доступ к музыке на телефоне.")
                                Button(onClick = { request() }) { Text("Разрешить") }
                            }
                        }
                        if (tab == 0 && query == null) item {
                            Box(Modifier.fillMaxWidth().padding(12.dp).clip(RoundedCornerShape(20.dp)).background(card).border(1.dp, accent.copy(alpha = 0.3f), RoundedCornerShape(20.dp))) {
                                Cover(now.id, Modifier.matchParentSize().alpha(0.18f))
                                Box(Modifier.matchParentSize().background(Brush.linearGradient(listOf(Color.Transparent, accent.copy(alpha = 0.18f)))))
                                Column(Modifier.padding(14.dp)) {
                                    Row {
                                        Cover(now.id, Modifier.size(132.dp))
                                        Column(Modifier.weight(1f).padding(start = 14.dp)) {
                                            Box(Modifier.fillMaxWidth().height(32.dp), contentAlignment = Alignment.CenterEnd) {
                                                now.id?.let { id -> Act(if (id in favs) Icons.liked else Icons.like, "Избранное", accent) { like(id) } }
                                            }
                                            Text(now.title.ifEmpty { "Выберите трек" }, fontSize = 20.sp, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                            Text(now.artist, color = soft, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            Text(now.album, color = soft, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            SeekBar((now.position.toFloat() / now.duration).coerceIn(0f, 1f), accent) { player?.seekTo((it * now.duration).toLong()) }
                                            Row {
                                                Text(time(if (now.id == null) 0 else now.position), Modifier.weight(1f), color = soft, fontSize = 12.sp)
                                                Text(time(if (now.id == null) 0 else now.duration), color = soft, fontSize = 12.sp)
                                            }
                                        }
                                    }
                                    Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) { controls(true) }
                                }
                            }
                        }
                        item {
                            val tabs = listOf("Все", "Исполнители", "Альбомы", "Избранное") + lists.keys
                            val icons = listOf(Icons.note, Icons.person, Icons.album, Icons.list)
                            LazyRow(Modifier.padding(vertical = 6.dp), contentPadding = PaddingValues(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                items(tabs.size) { i ->
                                    val on = view == tabs[i]
                                    val color = if (on) Color(0xFF06131A) else Color(t[2])
                                    Row(Modifier.clip(CircleShape).background(if (on) accent else Color.Transparent).border(1.dp, if (on) accent else Color(0x33FFFFFF), CircleShape).clickable { view = tabs[i]; group = null }.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Icon(icons.getOrElse(i) { Icons.list }, null, Modifier.size(18.dp), color)
                                        Text(tabs[i], Modifier.padding(start = 8.dp), color = color, fontSize = 14.sp)
                                    }
                                }
                            }
                        }
                        if (field != null && group == null) {
                            val groups = shown.map(field).distinct().sorted()
                            items(groups.size) { i -> Text(groups[i], Modifier.fillMaxWidth().clickable { group = groups[i] }.padding(horizontal = 20.dp, vertical = 16.dp)) }
                        } else {
                            items(shown.size) { i ->
                                val s = shown[i]
                                var menu by remember { mutableStateOf(false) }
                                Row(Modifier.fillMaxWidth().clickable { play(shown, i) }.padding(start = 14.dp, end = 4.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Cover(s.id, Modifier.size(60.dp))
                                    Column(Modifier.weight(1f).padding(start = 16.dp)) {
                                        Text(s.title, color = if (s.id == now.id) accent else Color(t[2]), fontSize = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text("${s.artist} • ${s.album}", color = soft, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                    Act(if (s.id in favs) Icons.liked else Icons.like, "Избранное", if (s.id in favs) accent else soft) { like(s.id) }
                                    Box {
                                        Act(Icons.more, "Действия", soft) { menu = true }
                                        DropdownMenu(menu, { menu = false }) {
                                            DropdownMenuItem({ Text("Новый плейлист с этим треком") }, { menu = false; newTrack = s.id; newName = "" })
                                            lists.forEach { (name, ids) ->
                                                DropdownMenuItem({ Text((if (s.id in ids) "Убрать из: " else "В плейлист: ") + name) }, {
                                                    save(lists + (name to if (s.id in ids) ids - s.id else ids + s.id))
                                                    menu = false
                                                })
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    } else Column(Modifier.weight(1f).fillMaxWidth().padding(16.dp)) {
                        if (tab == 2) {
                            Text("Получить музыку, плейлисты и избранное с компьютера по домашней сети.")
                            Button(onClick = { syncing = true }) { Text("Получить с ПК") }
                        } else {
                            Text("Тема")
                            listOf("Signature", "Индиго", "Минимализм", "Ночной винил", "Клубный").forEachIndexed { i, name ->
                                Row(Modifier.fillMaxWidth().clickable { theme = i; prefs.edit().putInt("look", i).apply() }, verticalAlignment = Alignment.CenterVertically) {
                                    RadioButton(theme == i, { theme = i; prefs.edit().putInt("look", i).apply() })
                                    Text(name)
                                }
                            }
                        }
                    }

                    if (now.id != null) {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp).clip(RoundedCornerShape(16.dp)).background(card).border(1.dp, accent.copy(alpha = 0.3f), RoundedCornerShape(16.dp)).padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Cover(now.id, Modifier.size(44.dp))
                            Column(Modifier.weight(1f).padding(start = 10.dp)) {
                                Text(now.title, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(now.artist, color = soft, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            controls(false)
                        }
                    }
                    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                        listOf("Главная" to Icons.home, "Библиотека" to Icons.note, "Синхронизация" to Icons.sync, "Настройки" to Icons.settings).forEachIndexed { i, (name, icon) ->
                            val color = if (tab == i) accent else soft
                            Column(Modifier.weight(1f).clickable { tab = i; group = null }, horizontalAlignment = Alignment.CenterHorizontally) {
                                Icon(icon, null, Modifier.size(26.dp), color)
                                Text(name, color = color, fontSize = 11.sp, maxLines = 1)
                                Box(Modifier.padding(top = 3.dp).size(width = 44.dp, height = 3.dp).background(if (tab == i) accent else Color.Transparent))
                            }
                        }
                    }
                }
                if (syncing) SyncDialog { syncing = false; load(); version++ }
                newName?.let { name ->
                    AlertDialog(
                        onDismissRequest = { newName = null },
                        title = { Text("Новый плейлист") },
                        text = { OutlinedTextField(name, { newName = it }, singleLine = true) },
                        confirmButton = {
                            TextButton(onClick = {
                                val n = name.trim()
                                if (n.isNotEmpty() && n !in lists && n !in listOf("Все", "Исполнители", "Альбомы", "Избранное")) save(lists + (n to listOfNotNull(newTrack)))
                                newName = null
                            }) { Text("Создать") }
                        },
                    )
                }
            }
        }
    }

    private fun time(ms: Long) = "%d:%02d".format(ms / 60000, ms / 1000 % 60)
}
