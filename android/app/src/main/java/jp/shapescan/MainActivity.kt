package jp.shapescan

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.ui.graphics.StrokeCap
import kotlin.random.Random
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

// ひらく 2.0's colours.
private val Ink = Color(0xFF171B1E)
private val Quiet = Color(0xFF555F69)
private val Silver = Color(0xFFC6D0D8)
private val Accent = Color(0xFF168771) // a working connection
private val Colors = lightColorScheme(
    primary = Ink, onPrimary = Color.White, primaryContainer = Silver, onPrimaryContainer = Ink,
    background = Color.White, onBackground = Ink, surface = Color.White, onSurface = Ink,
    surfaceVariant = Color(0xFFEEF1F4), onSurfaceVariant = Quiet, outline = Color(0xFF787F89),
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = Colors) {
                Surface(Modifier.fillMaxSize()) { ShapeScan() }
            }
        }
    }
}

@Composable
fun ShapeScan(state: ScanState = viewModel()) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("shapescan", Context.MODE_PRIVATE) }
    LaunchedEffect(Unit) { if (state.host.isBlank()) state.host = prefs.getString("host", "").orEmpty() }
    var menu by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }
    var details by remember { mutableStateOf(false) }
    var hostDialog by remember { mutableStateOf(state.host.isBlank() && prefs.getString("host", "").isNullOrBlank()) }
    var notice by remember { mutableStateOf<String?>(null) }
    val project = state.project

    val openJson = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) runCatching { Exports.load(context.contentResolver, uri) }
            .onSuccess { state.open(it) }.onFailure { notice = "ふぁいるを ひらけなかったよ。" }
    }
    val saveJson = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val p = state.project
        if (uri != null && p != null) runCatching {
            requireNotNull(context.contentResolver.openOutputStream(uri)).use { it.write(Exports.json(p).toByteArray()) }
        }.onFailure { notice = "ふぁいるに のこせなかったよ。" }
    }
    val savePng = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/png")) { uri ->
        val p = state.project
        if (uri != null && p != null) runCatching {
            requireNotNull(context.contentResolver.openOutputStream(uri)).use { Exports.png(SolidGeometry.build(p.shape).net, it) }
        }.onFailure { notice = "てんかいずを のこせなかったよ。" }
    }

    // From the photo for the solid, back means the result (the orbit's photos are kept either way).
    val back = { state.backToCamera() }
    BackHandler(state.page != Page.CAMERA) { back() }

    Column(Modifier.fillMaxSize()) {
        AppHeader(
            showBack = state.page != Page.CAMERA,
            onBack = back,
            backLabel = "もどる",
        ) {
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, contentDescription = "めにゅー") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("ぱそこんと つなぐ") }, onClick = { menu = false; hostDialog = true })
                    DropdownMenuItem(text = { Text("ふぁいるを ひらく") }, onClick = { menu = false; openJson.launch(arrayOf("application/json")) })
                    if (project != null && state.page == Page.RESULT) {
                        DropdownMenuItem(text = { Text("かたちを なおす") }, onClick = { menu = false; editing = true })
                        if (state.reconstruction != null) {
                            DropdownMenuItem(text = { Text(if (state.viewSlot == null) "しゃしんに かさねる" else "しゃしんを けす") }, onClick = {
                                menu = false
                                state.viewSlot = if (state.viewSlot != null) null
                                else state.reconstruction?.views?.firstOrNull { it.used && it.slot == 0 }?.slot
                                    ?: state.reconstruction?.views?.firstOrNull { it.used }?.slot
                            })
                        }
                        DropdownMenuItem(text = { Text("とりなおす") }, onClick = { menu = false; state.restart() })
                        DropdownMenuItem(text = { Text("ふぁいるに のこす") }, onClick = { menu = false; saveJson.launch("shapescan.json") })
                        DropdownMenuItem(text = { Text("てんかいずを のこす") }, onClick = { menu = false; savePng.launch("shapescan-net.png") })
                        DropdownMenuItem(text = { Text("てんかいずを おくる") }, onClick = {
                            menu = false
                            runCatching { Exports.sharePng(context, SolidGeometry.build(project.shape).net) }
                                .onSuccess { context.startActivity(Intent.createChooser(it, "てんかいずを おくる")) }
                                .onFailure { notice = "てんかいずを おくれなかったよ。" }
                        })
                        DropdownMenuItem(text = { Text("くわしく みる") }, onClick = { menu = false; details = true })
                    }
                }
            }
        }
        Box(Modifier.weight(1f)) {
            when (state.page) {
                Page.CAMERA -> CameraPanel(state, onSend = { if (state.host.isBlank()) hostDialog = true else state.send() })
                Page.ANALYZING -> Analyzing(state, onHost = { hostDialog = true })
                Page.RESULT -> if (project != null) ResultPanel(state, project)
            }
        }
    }

    if (editing && project != null) {
        ShapeEditor(project, onDismiss = { editing = false }) { state.correct(it); editing = false }
    }
    if (hostDialog) {
        HostDialog(state.host, onDismiss = { hostDialog = false }) {
            state.host = it
            prefs.edit().putString("host", it).apply()
            hostDialog = false
        }
    }
    if (details) DetailsDialog(state) { details = false }
    notice?.let {
        AlertDialog(onDismissRequest = { notice = null }, confirmButton = { TextButton(onClick = { notice = null }) { Text("とじる") } }, text = { Text(it) })
    }
}

@Composable
fun AppHeader(showBack: Boolean, onBack: () -> Unit, backLabel: String, actions: @Composable () -> Unit) {
    Box(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).padding(horizontal = 4.dp, vertical = 6.dp)) {
        if (showBack) {
            IconButton(onClick = onBack, modifier = Modifier.align(Alignment.CenterStart)) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = backLabel)
            }
        }
        Text("ひらく", fontSize = 18.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.align(Alignment.Center))
        Box(Modifier.align(Alignment.CenterEnd)) { actions() }
    }
}

private fun decode(jpeg: ByteArray?): ImageBitmap? = jpeg?.let { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() }

@Composable
fun Analyzing(state: ScanState, onHost: () -> Unit) {
    val photo = remember(state.photos.toList()) { decode(state.photos.firstOrNull { it != null }) }
    var seconds by remember { mutableIntStateOf(0) }
    val error = state.error
    LaunchedEffect(error) {
        seconds = 0
        while (error == null) {
            delay(1000)
            seconds++
        }
    }
    Box(Modifier.fillMaxSize()) {
        photo?.let { Image(it, "とった しゃしん", Modifier.fillMaxSize(), contentScale = ContentScale.Fit, alpha = 0.25f) }
        Column(
            Modifier.fillMaxSize().padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (error == null) {
                CircularProgressIndicator()
                Text("かたちを しらべているよ… ${seconds}びょう", fontSize = 18.sp)
                Text("ぱそこんが ${state.count}まいの しゃしんから かたちを つくっているよ", fontSize = 13.sp)
                OutlinedButton(onClick = { state.backToCamera() }) { Text("やめる") }
            } else {
                Text(error, color = Color(0xFFC62828))
                Button(onClick = { state.send() }) { Text("もういちど おくる") }
                OutlinedButton(onClick = onHost) { Text("ぱそこんと つなぐ") }
                OutlinedButton(onClick = { state.restart() }) { Text("とりなおす") }
            }
        }
    }
}

/** ひらく 2.0's result: the solid on the photo, a slider from solid to net, and ひらく / とじる. Drag turns the model. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ResultPanel(state: ScanState, project: Project) {
    val scope = rememberCoroutineScope()
    val shape = project.shape
    val reconstruction = state.reconstruction
    val opening = remember { Animatable(state.opening) }
    LaunchedEffect(project) { opening.snapTo(state.opening) }
    // Just analysed: let it open by itself on the photo.
    LaunchedEffect(state.autoplay) {
        if (!state.autoplay) return@LaunchedEffect
        state.autoplay = false
        opening.snapTo(0f)
        delay(800)
        opening.animateTo(1f, tween(2400))
        state.opening = 1f
    }
    val slot = state.viewSlot
    val camera = reconstruction?.views?.firstOrNull { it.slot == slot }?.camera
    val photo = remember(slot, state.photos.toList()) { decode(slot?.let { state.photos.getOrNull(it) }) }
    val placement = reconstruction?.placements?.get(shape.kind)
    val anchor = if (camera != null && photo != null && placement != null) PhotoAnchor(photo, camera, reconstruction.modelToWorld, placement) else null
    val rough = project.estimated && reconstruction?.rough == true

    // The quiz: stars are kept on the phone; one for a right answer at the first try.
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("hiraku", Context.MODE_PRIVATE) }
    var stars by remember { mutableIntStateOf(prefs.getInt("stars", 0)) }
    val choices = remember(project) { quizChoices(shape.kind, Random(project.hashCode())) }
    var tried by remember(project) { mutableStateOf(setOf<ShapeKind>()) }
    var mark by remember(project) { mutableStateOf<Boolean?>(null) } // true ○, false ×
    fun answer(kind: ShapeKind) {
        if (mark == true) return
        if (kind == shape.kind) {
            mark = true
            Chime.right()
            if (tried.isEmpty()) {
                stars += 1
                prefs.edit().putInt("stars", stars).apply()
            }
            scope.launch {
                delay(1600)
                mark = null
                state.quizzing = false
                state.autoplay = true
            }
        } else {
            mark = false
            tried = tried + kind
            Chime.wrong()
            scope.launch {
                delay(900)
                if (mark == false) mark = null
            }
        }
    }

    Column(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            if (state.quizzing) {
                Text("この りったいの なまえは？", fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                Text("★ $stars", fontSize = 16.sp, color = Quiet)
                return@Column
            }
            Text(shape.kind.title, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            Text(
                when {
                    !project.estimated -> "じぶんで きめた かたち"
                    rough -> "だいたいの かたち"
                    else -> "しらべた かたち"
                },
                fontSize = 13.sp, color = Quiet,
            )
            if (rough) {
                Text(
                    "かたちが すこし ずれているかも。ずれていたら、ものを まんなかに おいて もういちど とってね。",
                    fontSize = 12.sp, color = Color(0xFFC62828), modifier = Modifier.padding(horizontal = 24.dp),
                )
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            UnfoldView(
                shape, opening.value, anchor,
                mesh = reconstruction?.let { MeshModel(it.vertices, it.faces) }?.takeIf { anchor == null },
                placement = placement,
                modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceVariant),
            )
            mark?.let { right -> Mark(right, if (right && tried.isEmpty()) "せいかい！ ★ を もらったよ" else if (right) "せいかい！" else "ちがうよ。もういちど！") }
        }
        if (state.quizzing) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                for (kind in choices) {
                    OutlinedButton(
                        onClick = { answer(kind) },
                        enabled = kind !in tried,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                    ) { Text(kind.title, fontSize = 22.sp, color = if (kind in tried) Quiet else Ink) }
                }
            }
            return@Column
        }
        Column(Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Slider(
                value = opening.value,
                onValueChange = { scope.launch { opening.snapTo(it) }; state.opening = it },
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = "ひらく りょう" },
                thumb = { Box(Modifier.width(58.dp).height(20.dp).background(Silver, CircleShape)) },
                track = {
                    Canvas(Modifier.fillMaxWidth().height(20.dp)) {
                        val x = 3.dp.toPx()
                        val y = size.height / 2
                        drawLine(Ink, Offset(x, y), Offset(size.width - x, y), 1.dp.toPx())
                        drawCircle(Ink, 2.dp.toPx(), Offset(x, y), style = Stroke(1.dp.toPx()))
                        drawCircle(Ink, 2.dp.toPx(), Offset(size.width - x, y), style = Stroke(1.dp.toPx()))
                    }
                },
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("りったい", color = Quiet, style = MaterialTheme.typography.labelMedium)
                Text("てんかいず", color = Quiet, style = MaterialTheme.typography.labelMedium)
            }
            Spacer(Modifier.height(14.dp))
            val closed = opening.value < 0.5f
            Button(
                onClick = {
                    scope.launch {
                        opening.animateTo(if (closed) 1f else 0f, tween(2400))
                        state.opening = opening.value
                    }
                },
                modifier = Modifier.widthIn(min = 126.dp).heightIn(min = 46.dp),
            ) { Text(if (closed) "ひらく" else "とじる") }
            TextButton(onClick = { state.backToCamera() }) { Text("べつの むきから とる", color = Ink) }
        }
    }
}

/** The quiz's big red ○ (right) or × (wrong) over the photo, with a word under it. */
@Composable
private fun Mark(right: Boolean, words: String) {
    val red = Color(0xFFE53935)
    Column(Modifier.fillMaxSize().semantics { contentDescription = words }, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Canvas(Modifier.size(220.dp)) {
            val stroke = Stroke(26.dp.toPx(), cap = StrokeCap.Round)
            val r = size.minDimension / 2 - stroke.width
            if (right) drawCircle(red, r, center, style = stroke)
            else {
                drawLine(red, Offset(center.x - r, center.y - r), Offset(center.x + r, center.y + r), stroke.width, StrokeCap.Round)
                drawLine(red, Offset(center.x + r, center.y - r), Offset(center.x - r, center.y + r), stroke.width, StrokeCap.Round)
            }
        }
        Text(words, fontSize = 24.sp, fontWeight = FontWeight.Bold, color = Color.White,
            modifier = Modifier.background(red, CircleShape).padding(horizontal = 20.dp, vertical = 8.dp))
    }
}

private fun format(v: Double) = "%.2f".format(v)

fun dimensionText(shape: ShapeParameters) = shape.kind.dimensions.zip(shape.values).joinToString("　") { (name, v) -> "$name ${format(v)}" }

/** Shape and sizes by hand; the same check as 2.0, triangle sides included. */
@Composable
private fun ShapeEditor(project: Project, onDismiss: () -> Unit, onApply: (ShapeParameters) -> Unit) {
    var kind by remember { mutableStateOf(project.shape.kind) }
    var choosing by remember { mutableStateOf(false) }
    val texts = remember { mutableStateOf(project.shape.values.map(::format)) }
    var problem by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("かたちを なおす") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Box {
                    OutlinedButton(onClick = { choosing = true }) { Text("かたち: ${kind.title}") }
                    DropdownMenu(expanded = choosing, onDismissRequest = { choosing = false }) {
                        for (k in ShapeKind.entries) {
                            DropdownMenuItem(text = { Text(k.title) }, onClick = {
                                choosing = false
                                if (k != kind) {
                                    kind = k
                                    texts.value = k.initial.map(::format)
                                }
                            })
                        }
                    }
                }
                kind.dimensions.forEachIndexed { i, name ->
                    OutlinedTextField(
                        value = texts.value.getOrElse(i) { "" },
                        onValueChange = { v -> texts.value = texts.value.toMutableList().also { it[i] = v } },
                        label = { Text("$name") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    )
                }
                problem?.let { Text(it, color = Color(0xFFC62828), fontSize = 13.sp) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val values = texts.value.map { it.trim().toDoubleOrNull() ?: Double.NaN }
                val shape = kind.parameters(values)
                if (shape == null) problem = "おおきさの かずを たしかめてね。" else onApply(shape)
            }) { Text("これに する") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("とじる") } },
    )
}

@Composable
private fun HostDialog(saved: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var host by remember { mutableStateOf(saved) }
    var status by remember { mutableStateOf<String?>(null) }
    var ok by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("ぱそこんと つなぐ") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("ぱそこんで start.command を うごかして、でてきた すうじを いれてね。", fontSize = 13.sp)
                OutlinedTextField(
                    value = host, onValueChange = { host = it; ok = false; status = null },
                    label = { Text("ぱそこんの すうじ（れい 192.168.1.23）") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                )
                OutlinedButton(onClick = {
                    status = "つないでいるよ…"
                    scope.launch {
                        status = try {
                            MacApi.health(host).also { ok = true }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            ok = false
                            describe(e)
                        }
                    }
                }, enabled = host.isNotBlank()) { Text("つながるか ためす") }
                status?.let { Text(it, color = if (ok) Accent else Color(0xFFC62828), fontSize = 13.sp) }
            }
        },
        confirmButton = { TextButton(onClick = { onSave(host.trim()) }, enabled = host.isNotBlank()) { Text("これに する") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("とじる") } },
    )
}

@Composable
private fun DetailsDialog(state: ScanState, onDismiss: () -> Unit) {
    val r = state.reconstruction
    val tilts = state.tilts.filterNotNull()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("くわしく みる") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (r == null) {
                    Text("ふぁいるから ひらいた かたち だよ。", fontSize = 13.sp)
                } else {
                    Text("しらべた かたち: ${r.kind.title}（つかった しゃしん ${r.views.count { it.used }} / ${r.views.size}まい）", fontSize = 13.sp)
                    if (tilts.isNotEmpty()) Text("すまほの かたむき ${tilts.min().roundToInt()}〜${tilts.max().roundToInt()}°", fontSize = 13.sp)
                    Text("ほかの かたちの こうほ", fontSize = 13.sp, fontWeight = FontWeight.Bold)
                    for ((kind, shape) in r.shapes) Text("${kind.title}: ${dimensionText(shape)}", fontSize = 12.sp)
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("とじる") } },
    )
}
