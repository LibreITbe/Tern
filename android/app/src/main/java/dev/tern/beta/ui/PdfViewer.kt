package dev.tern.beta.ui

import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.tern.beta.TernApp
import dev.tern.core.model.Attachment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** An open PDF: PdfRenderer isn't thread-safe, so every use goes through [lock]. */
private class OpenPdf(val file: File, val fd: ParcelFileDescriptor, val renderer: PdfRenderer, val sizes: List<Pair<Int, Int>>) {
    val lock = Mutex()
    var closed = false

    suspend fun render(page: Int, widthPx: Int): Bitmap? = lock.withLock {
        if (closed) return@withLock null
        withContext(Dispatchers.IO) {
            renderer.openPage(page).use { p ->
                // At most ~6 MP per page (24 MB): zoomed pages stay sharp without running out of memory.
                val ratio = p.height.toFloat() / p.width
                var w = widthPx.coerceIn(1, 4096)
                if (w * w * ratio > 6_000_000) w = sqrt(6_000_000 / ratio).toInt()
                val h = (w * ratio).roundToInt().coerceAtLeast(1)
                Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also {
                    it.eraseColor(android.graphics.Color.WHITE)
                    p.render(it, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                }
            }
        }
    }

    suspend fun close() = lock.withLock {
        if (closed) return@withLock
        closed = true
        withContext(Dispatchers.IO) {
            runCatching { renderer.close() }
            runCatching { fd.close() }
            file.delete()
        }
    }

    companion object {
        suspend fun open(file: File): OpenPdf = withContext(Dispatchers.IO) {
            val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            try {
                val r = PdfRenderer(fd)
                try {
                    if (r.pageCount == 0) error("no pages")
                    OpenPdf(file, fd, r, (0 until r.pageCount).map { i -> r.openPage(i).use { it.width to it.height } })
                } catch (e: Throwable) { r.close(); throw e }
            } catch (e: Throwable) {
                runCatching { fd.close() }
                throw e
            }
        }
    }
}

private const val MIN_ZOOM = 1f
private const val MAX_ZOOM = 4f

/**
 * "View in Tern" for a PDF attachment (the desktop's pdf.js viewer, read-only like on its
 * phones): pages drawn by Android's PdfRenderer as they scroll into view, pinch or double
 * tap to zoom, Save and Open with…. The bytes sit in a private cache file while it's open.
 */
@Composable
fun PdfViewer(account: String, a: Attachment, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val app = TernApp.instance
    var pdf by remember { mutableStateOf<OpenPdf?>(null) }
    /** Why it can't be shown (null while loading or shown). */
    var problem by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(a.blobId) {
        val file = try { Attachments.pdfFile(ctx, account, a) } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) {
            problem = translateMessage(e.message ?: "error"); return@LaunchedEffect
        }
        try {
            pdf = OpenPdf.open(file)
        } catch (e: kotlinx.coroutines.CancellationException) {
            file.delete(); throw e
        } catch (_: Throwable) {
            // Malformed or password-protected: PdfRenderer refuses it.
            file.delete()
            problem = tr("This PDF can't be shown.")
        }
    }
    DisposableEffect(Unit) {
        onDispose { pdf?.let { p -> app.scope.launch { p.close() } } }
    }

    val saver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { uri ->
        if (uri != null) app.scope.launch {
            notice = runCatching { Attachments.saveTo(ctx, account, a, uri); tr("Saved.") }.getOrElse { translateMessage(it.message ?: "error") }
        }
    }
    fun openWith() {
        scope.launch {
            runCatching { Attachments.openWith(ctx, account, a) }
                .onSuccess { if (!it) notice = tr("No app on this phone can open this file. Save it instead.") }
                .onFailure { notice = translateMessage(it.message ?: "error") }
        }
    }

    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        val list = rememberLazyListState()
        Column(Modifier.fillMaxSize().background(Color(0xFF2B2B2E))) {
            // Top bar: Back, name, Save, Open with….
            Row(
                Modifier.fillMaxWidth().background(Color.Black.copy(alpha = 0.6f)).statusBarsPadding().padding(horizontal = 4.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BarButton("left", tr("Back"), onClose)
                Text(a.name ?: tr("attachment"), color = Color.White, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(horizontal = 6.dp))
                BarButton("download", tr("Save")) { saver.launch(Attachments.safeName(a.name)) }
                BarButton("popOut", tr("Open with…")) { openWith() }
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                val p = pdf
                when {
                    problem != null -> Column(Modifier.align(Alignment.Center).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        TernIcon("file", null, size = 40.dp, tint = Color.White.copy(alpha = 0.7f))
                        Spacer(Modifier.height(12.dp))
                        Text(problem!!, color = Color.White, textAlign = TextAlign.Center)
                        Spacer(Modifier.height(16.dp))
                        Text(tr("Open with…"), color = Color.White, fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(Color.White.copy(alpha = 0.16f)).clickable { openWith() }
                                .padding(horizontal = 16.dp, vertical = 10.dp))
                    }
                    p == null -> CircularProgressIndicator(Modifier.align(Alignment.Center), color = Color.White)
                    else -> Pages(p, list)
                }
                if (p != null && problem == null) Text(
                    "${(list.firstVisibleItemIndex + 1).coerceAtMost(p.sizes.size)} / ${p.sizes.size}",
                    color = Color.White, fontSize = 12.sp,
                    modifier = Modifier.align(Alignment.TopEnd).padding(10.dp).clip(RoundedCornerShape(50)).background(Color.Black.copy(alpha = 0.55f))
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                )
                notice?.let {
                    LaunchedEffect(it) { kotlinx.coroutines.delay(3500); notice = null }
                    Text(it, color = Color.White, modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(16.dp)
                        .clip(RoundedCornerShape(8.dp)).background(Color.Black.copy(alpha = 0.75f)).padding(horizontal = 14.dp, vertical = 8.dp))
                }
            }
        }
    }
}

@Composable
private fun BarButton(icon: String, label: String, onClick: () -> Unit) {
    Box(Modifier.size(44.dp).clip(RoundedCornerShape(50)).clickable(onClick = onClick), contentAlignment = Alignment.Center) {
        TernIcon(icon, label, size = 20.dp, tint = Color.White)
    }
}

/** The pages, one under the other; zooming widens them (the list then also scrolls sideways). */
@Composable
private fun Pages(pdf: OpenPdf, list: androidx.compose.foundation.lazy.LazyListState) {
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val sideways = rememberScrollState()
    var zoom by remember { mutableFloatStateOf(1f) }
    val gap = 8.dp
    BoxWithConstraints(
        Modifier.fillMaxSize()
            // Two fingers zoom around their centre; one finger is left to the scrolling.
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    do {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (event.changes.count { it.pressed } >= 2) {
                            val factor = event.calculateZoom()
                            if (factor != 1f) {
                                val next = (zoom * factor).coerceIn(MIN_ZOOM, MAX_ZOOM)
                                zoomTo(next, zoom, event.calculateCentroid(useCurrent = true), list, sideways, scope)
                                zoom = next
                            }
                            event.changes.forEach { it.consume() }
                        }
                    } while (event.changes.any { it.pressed })
                }
            }
            .pointerInput(Unit) {
                detectTapGestures(onDoubleTap = { at ->
                    val next = if (zoom > 1.2f) 1f else 2.5f
                    zoomTo(next, zoom, at, list, sideways, scope)
                    zoom = next
                })
            },
    ) {
        val pageWidth = maxWidth * zoom
        val baseWidthPx = with(density) { maxWidth.toPx() }
        // Pages are drawn again only when the zoom passes a whole step (1×, 2×, 3×, 4×).
        val quality = ceil(zoom).toInt().coerceIn(1, 4)
        Box(Modifier.fillMaxSize().horizontalScroll(sideways, enabled = zoom > 1f)) {
            LazyColumn(Modifier.width(pageWidth).fillMaxHeight(), state = list, contentPadding = PaddingValues(vertical = gap), verticalArrangement = Arrangement.spacedBy(gap)) {
                items(pdf.sizes.size) { i ->
                    val (w, h) = pdf.sizes[i]
                    var bitmap by remember(i) { mutableStateOf<ImageBitmap?>(null) }
                    LaunchedEffect(i, quality) {
                        pdf.render(i, (baseWidthPx * quality).roundToInt())?.let { bitmap = it.asImageBitmap() }
                    }
                    Box(Modifier.fillMaxWidth().aspectRatio(w.toFloat() / h.coerceAtLeast(1)).background(Color.White)) {
                        bitmap?.let { Image(it, null, contentScale = ContentScale.FillBounds, modifier = Modifier.fillMaxSize()) }
                    }
                }
            }
        }
    }
}

/** Keeps the point under the fingers (or the double tap) in place while the pages grow or shrink. */
private fun zoomTo(
    next: Float, prev: Float, at: Offset,
    list: androidx.compose.foundation.lazy.LazyListState,
    sideways: androidx.compose.foundation.ScrollState,
    scope: kotlinx.coroutines.CoroutineScope,
) {
    if (next == prev) return
    val ratio = next / prev
    val dx = (sideways.value + at.x) * ratio - at.x - sideways.value
    val dy = (list.firstVisibleItemScrollOffset + at.y) * (ratio - 1)
    scope.launch {
        // After the new widths are laid out.
        kotlinx.coroutines.yield()
        sideways.scrollBy(dx)
        list.scrollBy(dy)
    }
}
