package dev.tern.beta.ui

import dev.tern.core.model.BodyPart
import dev.tern.core.model.FullEmail
import dev.tern.core.render.InlineImage
import dev.tern.core.render.render
import dev.tern.core.render.toChunk

/** The reader's document for one email (sanitized by `dev.tern.core.render`; WebView without JavaScript). */
data class RenderedBody(val html: String, val remoteBlocked: Int, val ownColors: Boolean, val linkWarnings: Int, val trackers: List<String>)

object BodyRender {
    /** Images by cid (HTML `cid:` references) or blob id (image body parts). */
    fun render(e: FullEmail, images: Map<String, InlineImage>, remote: Map<String, InlineImage>, dark: Boolean): RenderedBody {
        val r = render(e.body.map { it.toChunk() }, images, remote)
        // Dark theme: only for mail without its own colours (designed mail stays on white).
        val doc = if (dark && !r.ownColors) r.document.replaceFirst("</head>", "<style>$DARK</style></head>") else r.document
        val sized = doc.replaceFirst("</head>", "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\"><style>$PHONE</style></head>")
        return RenderedBody(sized, r.remoteBlocked, r.ownColors, r.linkWarnings, r.trackers)
    }

    /** Which blobs the body needs as images: cid → attachment, and image body parts. */
    fun wantedImages(e: FullEmail): List<Pair<String, dev.tern.core.model.Attachment>> {
        val cids = dev.tern.core.render.referencedCids(e.body.map { it.toChunk() })
        val byCid = e.attachments.filter { it.cid != null && it.cid in cids }.map { it.cid!! to it }
        val parts = e.body.filterIsInstance<BodyPart.Image>().map { it.blobId to dev.tern.core.model.Attachment(it.blobId, null, it.mimeType, it.size) }
        return byCid + parts
    }

    private const val PHONE = "html,body{margin:0}body{padding:12px 16px;overflow-wrap:anywhere}img{max-width:100%;height:auto}pre{white-space:pre-wrap}"
    private const val DARK = "html,body{background:#121212!important;color:#e5e7eb!important}a{color:#8ab4ff!important}blockquote{border-color:#444!important}"
}
