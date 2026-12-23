package com.remotedroid.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.remotedroid.core.*
import kotlinx.coroutines.*
import org.webrtc.SurfaceViewRenderer
import java.io.ByteArrayOutputStream

private fun Collaboration.prepare(board: Boolean, load: () -> Pair<String, ByteArray>) {
    if (!enabled || transfer != null) return
    val max = if (board) FILE_LIMIT else limit
    notice = "Подготовка…"
    scope.launch {
        try {
            val (name, data) = withContext(Dispatchers.IO) { load() }
            if (data.size in 1..max) offer(name, data, board)
            else notice = "Выберите непустой файл до ${max / 1048576} МиБ"
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { notice = "Не удалось прочитать данные. Лимит ${max / 1048576} МиБ" }
    }
}

@Composable
fun SessionTools(c: Collaboration, renderer: SurfaceViewRenderer? = null) {
    val resolver = LocalContext.current.contentResolver
    val t = c.transfer
    val pipe = c.bulk?.takeIf { c.streaming && c.enabled }
    val streaming = pipe?.state?.collectAsState()?.value
    var waiting by remember(c) { mutableStateOf(false) }
    val uiScope = rememberCoroutineScope()
    var saving by rememberSaveable { mutableStateOf<String?>(null) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && uri.scheme == "content") c.prepare(false) {
            val info = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) to (if (it.isNull(1)) null else it.getLong(1)) else null }
            val name = info?.first ?: "document.bin"
            val length = info?.second
            if (length != null && length > 0) {
                require(length <= c.limit)
                // Large files get a single bounded allocation, avoiding a second full-size copy.
                val bytes = ByteArray(length.toInt())
                java.io.DataInputStream(requireNotNull(resolver.openInputStream(uri))).use { input ->
                    input.readFully(bytes)
                    require(input.read() == -1)
                }
                return@prepare name to bytes
            }
            val output = ByteArrayOutputStream()
            requireNotNull(resolver.openInputStream(uri)).use { input ->
                val buffer = ByteArray(16384)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    require(count > 0 && output.size() + count <= FILE_LIMIT)
                    output.write(buffer, 0, count)
                }
            }
            name to output.toByteArray()
        }
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val id = saving
        saving = null
        val data = id?.let { c.content(it) }
        if (uri != null && data != null && uri.scheme == "content") c.scope.launch {
            try {
                withContext(Dispatchers.IO) { requireNotNull(resolver.openOutputStream(uri)).use { it.write(data) } }
                if (c.transfer?.id == id) c.cancelTransfer("Файл сохранён")
            } catch (_: Exception) { c.notice = "Не удалось сохранить файл" }
        }
    }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        if (c.canPause) {
            TextButton({ c.pause(!c.paused) }) {
                Text(if (c.paused) "Показ на паузе · Возобновить" else "Приостановить показ")
            }
            if (c.paused) Text("Захват продолжается локально. Голос управляется отдельно.", style = MaterialTheme.typography.bodySmall)
        }
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            if (c.voice) TextButton({ c.microphone(!c.mic) }) {
                Text(if (c.mic) "Выключить микрофон" else "Включить микрофон")
            }
            if (c.enabled && t == null && (streaming == null || streaming.phase == BulkPhase.IDLE)) {
                if (pipe == null) TextButton({ if (c.pause(true)) pick.launch(arrayOf("*/*")) }) { Text("Файл") }
                if (renderer != null) TextButton({
                    waiting = true
                    uiScope.launch {
                        val pending = CompletableDeferred<Bitmap>()
                        val listener = org.webrtc.EglRenderer.FrameListener { pending.complete(it) }
                        try {
                            renderer.addFrameListener(listener, 0.5f)
                            val frame = withTimeoutOrNull(5000) { pending.await() }
                            if (frame == null) c.notice = "Нет нового кадра. Проверьте показ"
                            else c.prepare(true) {
                                val out = ByteArrayOutputStream()
                                check(frame.compress(Bitmap.CompressFormat.JPEG, 85, out))
                                "Стоп-кадр.jpg" to out.toByteArray()
                            }
                        } finally {
                            if (!pending.isCompleted) renderer.removeFrameListener(listener)
                            waiting = false
                        }
                    }
                }, enabled = !waiting) { Text("Стоп-кадр") }
            }
        }
        if (pipe != null && streaming != null && (t == null || streaming.phase != BulkPhase.IDLE))
            BulkPanel(c, pipe, streaming)
        if (c.notice.isNotBlank()) Text(c.notice, style = MaterialTheme.typography.bodySmall)
        if (t != null) when (t.stage) {
            Stage.BOARD -> Board(c, t)
            Stage.REQUEST, Stage.READY -> AlertDialog(
                onDismissRequest = { c.cancelTransfer() },
                title = { Text(when {
                    t.board -> "Разметить стоп-кадр?"
                    t.stage == Stage.READY -> "Файл проверен по SHA-256"
                    else -> "Принять файл?"
                }) },
                text = { Text(t.name + " · " + t.size + " байт\n" +
                    if (t.board) "Оба участника смогут рисовать. Показ экрана продолжится."
                    else "Открывайте файлы только от знакомых отправителей.") },
                confirmButton = { TextButton({
                    if (t.stage == Stage.READY) { if (c.pause(true)) { saving = t.id; save.launch(t.name) } }
                    else c.accept(t.id)
                }) { Text(if (t.stage == Stage.READY) "Сохранить" else "Принять") } },
                dismissButton = { TextButton({ c.cancelTransfer() }) { Text("Отмена") } }
            )
            else -> {
                LinearProgressIndicator(progress = { t.offset.toFloat() / t.size }, modifier = Modifier.fillMaxWidth())
                if (c.extended && t.stage == Stage.SEND && t.offset < t.size) {
                    TextButton({ c.hold(!c.held) }) {
                        Text(if (c.held) "Продолжить передачу" else "Приостановить передачу")
                    }
                } else if (c.held) Text("Отправитель приостановил передачу")
                TextButton({ c.cancelTransfer() }) {
                    Text((if (t.stage == Stage.WAIT) "Ждём согласия" else "Передача ${100L * t.offset / t.size}%") + " · Отменить")
                }
            }
        }
    }
}

@Composable
private fun Board(c: Collaboration, t: Transfer) {
    val image by produceState<Bitmap?>(null, t.id) {
        val data = c.content(t.id) ?: return@produceState
        value = withContext(Dispatchers.Default) {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(data, 0, data.size, options)
            if (options.outMimeType == "image/jpeg" && options.outWidth in 1..4096 &&
                options.outHeight in 1..4096 && options.outWidth * options.outHeight <= 5000000)
                BitmapFactory.decodeByteArray(data, 0, data.size) else null
        }
        if (value == null && c.transfer?.id == t.id) c.cancelTransfer("Кадр повреждён")
    }
    val bitmap = image ?: return
    Dialog(onDismissRequest = { c.cancelTransfer() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxSize().background(Color(0xff101722)).safeDrawingPadding(),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Text("Стоп-кадр · показ продолжается", color = Color.White, modifier = Modifier.padding(12.dp))
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Box(Modifier.aspectRatio(bitmap.width.toFloat() / bitmap.height)) {
                    Image(bitmap.asImageBitmap(), "Общий кадр", Modifier.fillMaxSize())
                    val draft = remember(t.id) { mutableStateListOf<Int>() }
                    Canvas(Modifier.matchParentSize().pointerInput(t.id) {
                        fun point(p: Offset) {
                            if (draft.size >= 256) return
                            draft.add((10000 * p.x / size.width).toInt().coerceIn(0,10000))
                            draft.add((10000 * p.y / size.height).toInt().coerceIn(0,10000))
                        }
                        detectDragGestures(onDragStart = { draft.clear(); point(it) },
                            onDragCancel = { draft.clear() },
                            onDragEnd = { c.line(draft.toList()); draft.clear() }) { change, _ ->
                            change.consume()
                            point(change.position)
                        }
                    }) {
                        fun stroke(ps: List<Int>, local: Boolean) {
                            fun at(i: Int) = Offset(size.width * ps[i] / 10000, size.height * ps[i+1] / 10000)
                            for (i in 2 until ps.size - 1 step 2)
                                drawLine(if (local) Color(0xff00e0ff) else Color(0xffffb22b),
                                    at(i-2), at(i), 3.dp.toPx(), StrokeCap.Round)
                        }
                        c.lines.forEach { stroke(it.points, it.mine) }
                        stroke(draft, true)
                    }
                }
            }
            Text("Ваши линии голубые · ${c.lines.count { it.mine }}/64", color = Color.White)
            Row {
                TextButton({ c.undo() }) { Text("Отменить штрих", color = Color.White) }
                Button({ c.cancelTransfer() }) { Text("Закрыть для обоих") }
            }
        }
    }
}

@Composable
private fun BulkPanel(c: Collaboration, pipe: BulkPipe, state: BulkState) {
    val resolver = LocalContext.current.contentResolver
    var accepting by rememberSaveable { mutableStateOf<String?>(null) }
    val cache = LocalContext.current.cacheDir
    LaunchedEffect(cache) { withContext(Dispatchers.IO) { FolderCache.clean(cache) } }
    var preparing by remember(pipe) { mutableStateOf<Job?>(null) }
    var folder by remember(pipe) { mutableStateOf<android.net.Uri?>(null) }
    val choose = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { files ->
        if (files.isNotEmpty()) c.scope.launch {
            c.notice = ""
            try {
                val batch = withContext(Dispatchers.IO) { resolver.selectedFiles(files) }
                pipe.offerBatch(batch).await()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { c.notice = "Проверьте канал и выбор. До 1000 файлов по 1 байт – 16 ГиБ." }
        }
    }
    val directory = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { folder = it }
    folder?.let { tree ->
        AlertDialog(
            onDismissRequest = { folder = null },
            title = { Text("Отправить всю папку?") },
            text = { Text("В ZIP попадут все вложенные файлы, включая скрытые. До 10 000 элементов и 16 ГиБ. Для временной копии нужно место на телефоне.") },
            dismissButton = { TextButton({ folder = null }) { Text("Отмена") } },
            confirmButton = { TextButton({
                folder = null
                preparing = c.scope.launch {
                    var temp: java.io.File? = null
                    c.notice = ""
                    try {
                        val zip = withContext(Dispatchers.IO) {
                            val entries = resolver.selectedFolder(tree)
                            val file = FolderCache.create(cache)
                            temp = file
                            packFolder(entries, file)
                            file
                        }
                        preparing = null
                        pipe.offerBatch(listOf(BulkItem("Папка.zip", zip.length()) { zip.inputStream() })).await()
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { c.notice = "Проверьте свободное место, доступ к файлам, имена и размер папки." }
                    finally {
                        temp?.delete()
                        preparing = null
                    }
                }
            }) { Text("Упаковать и отправить") } }
        )
    }
    var prefixUri by rememberSaveable { mutableStateOf<String?>(null) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val id = accepting
        val prefix = prefixUri?.let { android.net.Uri.parse(it) }
        accepting = null
        prefixUri = null
        if (id == state.id.toString() && state.phase == BulkPhase.ASK) {
            if (uri == null || uri.scheme != "content" || uri == prefix) pipe.cancel(state.id)
            else if (prefix == null) pipe.accept(state.id) { requireNotNull(resolver.openOutputStream(uri, "wt")) }
            else pipe.resume(state.id, length = {
                resolver.query(prefix, arrayOf(OpenableColumns.SIZE), null, null, null)?.use {
                    if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else -1L
                } ?: -1L
            }, prefix = { requireNotNull(resolver.openInputStream(prefix)) },
                create = { requireNotNull(resolver.openOutputStream(uri, "wt")) })
        }
    }
    val previous = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (accepting == state.id.toString() && state.phase == BulkPhase.ASK && uri?.scheme == "content") {
            prefixUri = uri.toString()
            save.launch(state.name)
        } else accepting = null
    }
    val formatted = android.text.format.Formatter.formatFileSize(LocalContext.current, state.size)
    when (state.phase) {
        BulkPhase.IDLE -> {
            if (preparing != null) {
                TextButton({ preparing?.cancel() }) { Text("Создаём ZIP · отменить") }
            } else Row(Modifier.horizontalScroll(rememberScrollState())) {
                OutlinedButton({ if (c.pause(true)) choose.launch(arrayOf("*/*")) }) { Text("Файлы · до 16 ГиБ") }
                Spacer(Modifier.width(8.dp))
                OutlinedButton({ if (c.pause(true)) directory.launch(null) }) { Text("Папка ZIP") }
            }
            if (state.notice.isNotEmpty()) Text(state.notice)
        }
        BulkPhase.ASK -> AlertDialog(
            onDismissRequest = { pipe.cancel(state.id) },
            title = { Text("Принять файл?") },
            text = {
                Column {
                    Text("${state.name} · $formatted\nДождитесь проверки SHA-256.")
                    if (state.resumable) {
                        Text("Для докачки выберите неполный файл, затем место для новой полной копии. Отправитель узнает размер сохранённой части.")
                        OutlinedButton({
                            if (c.pause(true)) {
                                accepting = state.id.toString()
                                previous.launch(arrayOf("*/*"))
                            }
                        }, enabled = accepting == null) { Text("Докачать") }
                    }
                }
            },
            confirmButton = { TextButton({
                if (c.pause(true)) { accepting = state.id.toString(); save.launch(state.name) }
            }, enabled = accepting == null) { Text("С начала") } },
            dismissButton = { TextButton({ pipe.cancel(state.id) }) { Text("Отклонить") } }
        )
        else -> {
            val label = when {
                state.held -> "Пауза"
                state.phase == BulkPhase.CHECK -> "Сверка начала файла"
                state.phase == BulkPhase.COPY -> "Копирование начала"
                state.phase == BulkPhase.WAIT -> "Ждём согласия"
                state.phase == BulkPhase.VERIFY -> "Проверка SHA-256"
                state.phase == BulkPhase.SEND -> "Отправка"
                else -> "Получение"
            }
            if (state.total > 1) Text("Очередь ${state.position} из ${state.total} · ${state.name}")
            Text("$label · ${100L * state.offset / state.size}% · $formatted")
            LinearProgressIndicator(progress = { state.offset.toFloat() / state.size }, modifier = Modifier.fillMaxWidth())
            Row {
                if (state.phase == BulkPhase.SEND) TextButton({ pipe.pause(state.id, !state.held) }) {
                    Text(if (state.held) "Продолжить" else "Пауза")
                }
                TextButton({ pipe.cancel(state.id) }) { Text(if (state.total > 1) "Отменить очередь" else "Отменить") }
            }
        }
    }
}
