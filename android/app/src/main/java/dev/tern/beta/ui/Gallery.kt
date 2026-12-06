package dev.tern.beta.ui

import dev.tern.beta.ui.hintScroll
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.tern.beta.TernApp
import dev.tern.beta.files.FolderPicker
import dev.tern.beta.files.saveBlobToFiles
import dev.tern.core.jmap.supportsFiles
import dev.tern.core.model.Attachment
import dev.tern.core.render.riskyAttachment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val GALLERY_MAX = 10L * 1024 * 1024
private const val GALLERY_COUNT = 12

/** Image attachments worth a gallery: raster images, not risky ones, ≤ 10 MB (ImageGallery.svelte). */
fun galleryImages(shown: List<Attachment>): List<Attachment> = shown.filter {
    it.mimeType.lowercase().startsWith("image/") && !it.mimeType.lowercase().startsWith("image/svg") &&
        riskyAttachment(it.name, it.mimeType) == null && it.size <= GALLERY_MAX
}.take(GALLERY_COUNT)

/** Decoded at most ~[max] px on the longer side; raster bytes only (sniffed). */
private fun decode(bytes: ByteArray, max: Int): Bitmap? {
    if (RemoteImages.sniff(bytes) == null) return null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > max) sample *= 2
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
}

/**
 * ImageGallery: a row of thumbnails for a message's image attachments, and a full-screen
 * viewer that swipes between them, with Save.
 */
@Composable
fun ImageGallery(account: String, images: List<Attachment>, onSave: (Attachment) -> Unit) {
    val tk = LocalTokens.current
    if (images.isEmpty()) return
    val pictures = remember(images) { mutableStateMapOf<String, ImageBitmap?>() }
    LaunchedEffect(images) {
        for (a in images) {
            if (a.blobId in pictures) continue
            pictures[a.blobId] = runCatching {
                val bytes = Attachments.bytes(account, a)
                withContext(Dispatchers.Default) { decode(bytes, 1600)?.asImageBitmap() }
            }.getOrNull()
        }
    }
    // Every image tried (the viewer steps through them; one that can't be decoded says so),
    // thumbnails only for the ones that could be.
    val shown = images.filter { it.blobId in pictures }
    if (shown.none { pictures[it.blobId] != null }) return
    var open by remember { mutableStateOf<Int?>(null) }
    Row(Modifier.fillMaxWidth().hintScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        shown.forEachIndexed { i, a ->
            if (pictures[a.blobId] != null) Image(
                pictures[a.blobId]!!, tr("View {name}", "name" to (a.name ?: tr("image"))), contentScale = ContentScale.Crop,
                modifier = Modifier.size(84.dp).clip(RoundedCornerShape(10.dp)).border(1.dp, tk.border, RoundedCornerShape(10.dp)).clickable { open = i },
            )
        }
    }
    open?.let { start ->
        Dialog(onDismissRequest = { open = null }, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
            val pager = rememberPagerState(initialPage = start.coerceIn(0, shown.lastIndex)) { shown.size }
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.92f))) {
                HorizontalPager(pager, Modifier.fillMaxSize()) { page ->
                    Box(Modifier.fillMaxSize().clickable { open = null }, contentAlignment = Alignment.Center) {
                        val picture = pictures[shown[page].blobId]
                        if (picture != null) Image(picture, shown[page].name, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize().padding(8.dp))
                        else Text(tr("This image can't be shown."), color = Color.White.copy(alpha = 0.85f))
                    }
                }
                val a = shown[pager.currentPage.coerceIn(0, shown.lastIndex)]
                Row(
                    Modifier.align(Alignment.BottomCenter).fillMaxWidth().navigationBarsPadding().background(Color.Black.copy(alpha = 0.55f))
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("${a.name ?: tr("image")} · ${dev.tern.beta.compose.humanSize(a.size)}", color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    if (shown.size > 1) Text("${pager.currentPage + 1} / ${shown.size}", color = Color.White.copy(alpha = 0.8f))
                    Box(Modifier.size(40.dp).clip(RoundedCornerShape(50)).clickable { onSave(a) }, contentAlignment = Alignment.Center) {
                        TernIcon("download", tr("Save"), size = 20.dp, tint = Color.White)
                    }
                    Box(Modifier.size(40.dp).clip(RoundedCornerShape(50)).clickable { open = null }, contentAlignment = Alignment.Center) {
                        TernIcon("close", tr("Close"), size = 20.dp, tint = Color.White)
                    }
                }
            }
        }
    }
}

/** Whether "Save to Files" is offered here: the account has Files (blobs are reused, so only the message's own account). */
@Composable
fun rememberFilesHere(account: String): Boolean {
    var here by remember(account) { mutableStateOf(false) }
    LaunchedEffect(account) {
        val app = TernApp.instance
        here = app.db.accounts().get(account)?.sharedFrom == null && app.accounts.engine(account)?.client?.supportsFiles() == true
    }
    return here
}

/** The folder picker for "Save to Files"; [onDone] gets what to tell the user. */
@Composable
fun SaveToFilesDialog(account: String, a: Attachment, onDone: (String?) -> Unit) {
    FolderPicker(account, onPick = { folder ->
        TernApp.instance.scope.launch {
            val msg = runCatching { saveBlobToFiles(account, a.blobId, a.name ?: "attachment", a.mimeType, folder) }
                .fold({ tr("Saved to Files as {name}.", "name" to it) }, { translateMessage(it.message ?: "error") })
            onDone(msg)
        }
    }, onDismiss = { onDone(null) })
}
