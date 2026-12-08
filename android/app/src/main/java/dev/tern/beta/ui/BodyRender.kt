package dev.tern.beta.ui

import dev.tern.core.model.BodyPart
import dev.tern.core.model.FullEmail
import dev.tern.core.render.InlineImage
import dev.tern.core.render.render
import dev.tern.core.render.toChunk

/** The reader's document for one email (sanitized by `dev.tern.core.render`; WebView without JavaScript). */
data class RenderedBody(
    val html: String, val remoteBlocked: Int, val ownColors: Boolean, val linkWarnings: Int, val trackers: List<String>,
    /** The fit-to-width zoom guessed from the HTML (1 = none); the reader corrects it once laid out. */
    val fit: Double = 1.0,
)

object BodyRender {
    // Port of ui/src/fitwidth.ts: designed mail laid out for a fixed width (tables of 600 px)
    // is zoomed out to the screen's width instead of scrolling sideways.
    private val WIDTH_ATTR = Regex("""<(?:table|td|th|div|center)\b[^>]*?\swidth\s*=\s*["']?(\d{3,4})(?:px)?(?=["'\s/>])""", RegexOption.IGNORE_CASE)
    private val WIDTH_CSS = Regex("""(?<![-\w])(?:min-)?width\s*:\s*(\d{3,4})(?:\.\d+)?px""", RegexOption.IGNORE_CASE)
    private const val MOST = 1200

    fun designWidth(doc: String): Int {
        if (Regex("@media[^{]*max-width", RegexOption.IGNORE_CASE).containsMatchIn(doc)) return 0
        var widest = 0
        for (re in listOf(WIDTH_ATTR, WIDTH_CSS)) for (m in re.findAll(doc)) {
            val w = m.groupValues[1].toInt()
            if (w <= MOST && w > widest) widest = w
        }
        return widest
    }

    fun fitZoom(doc: String, available: Int): Double {
        val fixed = designWidth(doc)
        val w = if (fixed > 0) fixed + 64 else 0
        return if (available > 0 && w > available) maxOf(0.4, Math.floor(available.toDouble() / w * 1000) / 1000) else 1.0
    }

    private const val FIT_CSS = "img{max-width:100%!important;height:auto!important}pre{white-space:pre-wrap!important}body{overflow-wrap:break-word}"

    /** Screen width in CSS pixels (set by the reader). */
    @Volatile var screenWidthDp: Int = 400

    /** Images by cid (HTML `cid:` references) or blob id (image body parts). */
    fun render(e: FullEmail, images: Map<String, InlineImage>, remote: Map<String, InlineImage>, dark: Boolean, glass: Boolean = false): RenderedBody {
        val r = render(e.body.map { it.toChunk() }, images, remote)
        // Dark theme: only for mail without its own colours (designed mail stays on white).
        // Aurora: a simple message is see-through and sits on the glass (Reader.svelte `glassBody`).
        val see = if (glass && !r.ownColors) "html,body{background:transparent!important}" else ""
        val doc = if (dark && !r.ownColors) r.document.replaceFirst("</head>", "<style>$DARK$see</style></head>")
            else if (see.isNotEmpty()) r.document.replaceFirst("</head>", "<style>$see</style></head>") else r.document
        val zoom = fitZoom(doc, screenWidthDp)
        val zoomCss = if (zoom < 1.0) "html{zoom:$zoom}" else ""
        val sized = doc.replaceFirst("</head>", "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\"><style>$PHONE$FIT_CSS$zoomCss</style></head>")
        return RenderedBody(sized, r.remoteBlocked, r.ownColors, r.linkWarnings, r.trackers, zoom)
    }

    /** Which blobs the body needs as images: cid → attachment, and image body parts. */
    fun wantedImages(e: FullEmail): List<Pair<String, dev.tern.core.model.Attachment>> {
        val cids = dev.tern.core.render.referencedCids(e.body.map { it.toChunk() })
        val byCid = e.attachments.filter { it.cid != null && it.cid in cids }.map { it.cid!! to it }
        val parts = e.body.filterIsInstance<BodyPart.Image>().map { it.blobId to dev.tern.core.model.Attachment(it.blobId, null, it.mimeType, it.size) }
        return byCid + parts
    }

    private const val PHONE = "html,body{margin:0}body{padding:12px 16px;overflow-wrap:anywhere}img{max-width:100%;height:auto}pre{white-space:pre-wrap}"
    /** Reader.svelte DARK_BODY: the dark theme's tokens (the frame can't read CSS variables). */
    private const val DARK = "html{color-scheme:dark}html,body{background:#171a21!important;color:#e7e9ee!important}a{color:#a5b4fc!important}" +
        "blockquote{border-color:#3a404c!important;color:#b4bac5!important}hr{border-color:#3a404c}"
}
