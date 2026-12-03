package dev.tern.core.render

/*
 * Attachments that can run code when opened: the reader marks them and asks before saving
 * them (port of tern-render's attachments.rs).
 */

/** Extensions Windows (or a desktop) runs, or that carry macros. */
private val RISKY_EXTENSIONS = setOf(
    "exe", "msi", "msp", "bat", "cmd", "com", "scr", "pif", "cpl", "js", "jse", "vbs", "vbe",
    "wsf", "wsh", "ws", "ps1", "psm1", "jar", "hta", "lnk", "url", "reg", "iso", "img", "vhd",
    "vhdx", "appx", "msix", "application", "docm", "dotm", "xlsm", "xltm", "xlam", "pptm",
    "potm", "ppam", "sldm", "sh", "desktop", "appimage", "run", "deb", "rpm",
)

/** Media types of programs, scripts and macro-enabled documents. */
private val RISKY_TYPES = setOf(
    "application/x-msdownload",
    "application/x-msdos-program",
    "application/x-msi",
    "application/x-ms-installer",
    "application/x-dosexec",
    "application/x-executable",
    "application/x-sh",
    "application/x-bat",
    "application/hta",
    "application/javascript",
    "text/javascript",
    "application/x-javascript",
    "text/vbscript",
    "application/java-archive",
    "application/x-java-archive",
    "application/x-iso9660-image",
    "application/vnd.ms-word.document.macroenabled.12",
    "application/vnd.ms-word.template.macroenabled.12",
    "application/vnd.ms-excel.sheet.macroenabled.12",
    "application/vnd.ms-excel.template.macroenabled.12",
    "application/vnd.ms-excel.addin.macroenabled.12",
    "application/vnd.ms-powerpoint.presentation.macroenabled.12",
    "application/vnd.ms-powerpoint.slideshow.macroenabled.12",
    "application/vnd.ms-powerpoint.addin.macroenabled.12",
)

/** Extensions people expect to be harmless documents, used to disguise programs. */
private val DOCUMENT_EXTENSIONS = setOf(
    "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "jpg", "jpeg", "png", "gif",
    "zip", "odt", "ods", "rtf", "csv", "html", "htm", "mp3", "mp4",
)

/** Why an attachment is risky. */
enum class RiskyAttachment {
    /** A program, script or macro document. */
    RUNS_CODE,

    /** A program pretending to be a document ("invoice.pdf.exe"). */
    DISGUISED,
}

private fun isHiddenChar(c: Char) =
    c in '​'..'‏' || c in '‪'..'‮' || c in '⁦'..'⁩' || c == '﻿'

/** Is this attachment one that can run code when opened? */
fun riskyAttachment(name: String?, mimeType: String): RiskyAttachment? {
    val mime = mimeType.substringBefore(';').rTrim().asciiLower()
    // Invisible and direction-changing characters hide the real extension
    // ("invoice‮fdp.exe" shows as "invoiceexe.pdf").
    val clean = (name ?: "").filterNot(::isHiddenChar).rTrim().trimEnd('.', ' ').lowercase()
    val parts = clean.split('.')
    val last = if ('.' in clean) parts.last() else null
    val before = if (clean.count { it == '.' } >= 2) parts[parts.size - 2] else null
    if (last != null && last in RISKY_EXTENSIONS) {
        // "invoice.pdf.exe" and "invoice.pdf     .exe".
        return if (before != null && before.rTrimEnd() in DOCUMENT_EXTENSIONS) {
            RiskyAttachment.DISGUISED
        } else {
            RiskyAttachment.RUNS_CODE
        }
    }
    return if (mime in RISKY_TYPES) RiskyAttachment.RUNS_CODE else null
}
