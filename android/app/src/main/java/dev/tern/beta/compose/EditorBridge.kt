package dev.tern.beta.compose

import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface

/**
 * What the editor page hands to Kotlin (window `TernEditor`): pastes and drops (RichEditor.svelte
 * `insertTransfer`) and "something was typed". The page itself runs no scripts (its CSP has no
 * script-src and its content went through `cleanHtml`); only the script Tern injects with
 * `evaluateJavascript` calls this, and it passes a per-editor [token] that is never put in the
 * page, so nothing else could use the bridge even if a script did run. Nothing is returned to
 * the page: pasted HTML comes back only after `sanitizePaste`, files are checked in Kotlin.
 */
internal class EditorBridge(private val token: String) {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var lastInput = 0L

    var onInput: () -> Unit = {}
    var onPaste: (html: String, text: String) -> Unit = { _, _ -> }
    /** A pasted or dropped file; [base64] is empty when it was too large to pass. */
    var onFile: (name: String, type: String, base64: String) -> Unit = { _, _, _ -> }

    /** Typing: reported at most twice a second (each report recomposes the composer). */
    @JavascriptInterface
    fun input(t: String) {
        if (t != token) return
        val now = System.currentTimeMillis()
        if (now - lastInput < 500) return
        lastInput = now
        main.post { onInput() }
    }

    @JavascriptInterface
    fun paste(t: String, html: String, text: String) {
        if (t != token) return
        // Very large HTML (a whole web page) goes in as its text.
        val h = if (html.length > MAX_HTML) "" else html
        main.post { onPaste(h, text.take(MAX_TEXT)) }
    }

    @JavascriptInterface
    fun file(t: String, name: String, type: String, base64: String) {
        if (t != token) return
        val clean = name.filter { !it.isISOControl() }.take(200)
        main.post { onFile(clean, type.take(100), if (base64.length > MAX_FILE_B64) "" else base64) }
    }

    companion object {
        const val NAME = "TernEditor"
        const val MAX_HTML = 2_000_000
        const val MAX_TEXT = 1_000_000
        /** 25 MB of file (the Files view's drop limit) as base64. */
        const val MAX_FILE_BYTES = 25L * 1024 * 1024
        private const val MAX_FILE_B64 = (MAX_FILE_BYTES / 3 * 4 + 8).toInt()
    }
}

/**
 * Run in the editor after [EditorBridge] is attached: pastes and drops go to Kotlin instead of
 * into the page (files read as base64; over 25 MB only the name), typing is reported, and
 * `__ternPut` / `__ternText` insert what Kotlin sends back at the remembered caret (Range API
 * for HTML: `execCommand('insertHTML')` copies computed styles, see CLAUDE.md milestone 6).
 */
internal const val PASTE_SCRIPT = """(function(){
if(window.__ternPasteOn)return;window.__ternPasteOn=true;
var tok='__TOKEN__';var B=window.TernEditor;if(!B)return;
function range(){var s=getSelection();var r=window.__ternRange;if(r&&document.body.contains(r.startContainer))return r;if(s.rangeCount&&document.body.contains(s.anchorNode))return s.getRangeAt(0);r=document.createRange();r.selectNodeContents(document.body);r.collapse(false);return r;}
function keep(r){var s=getSelection();s.removeAllRanges();s.addRange(r);window.__ternRange=r.cloneRange();}
window.__ternPut=function(h){document.body.focus();var r=range();r.deleteContents();var f=r.createContextualFragment(h);var last=f.lastChild;r.insertNode(f);if(last){r=document.createRange();r.setStartAfter(last);r.collapse(true);}keep(r);B.input(tok);};
window.__ternText=function(t){document.body.focus();keep(range());document.execCommand('insertText',false,t);};
function take(d){var fs=[];for(var i=0;i<d.files.length;i++)fs.push(d.files[i]);
if(fs.length){fs.forEach(function(f){if(f.size>__MAX__){B.file(tok,f.name||'',f.type||'','');return;}var rd=new FileReader();rd.onload=function(){var u=String(rd.result);B.file(tok,f.name||'',f.type||'',u.slice(u.indexOf(',')+1));};rd.readAsDataURL(f);});return;}
B.paste(tok,d.getData('text/html')||'',d.getData('text/plain')||'');}
document.body.addEventListener('paste',function(e){if(!e.clipboardData)return;e.preventDefault();var s=getSelection();if(s.rangeCount)window.__ternRange=s.getRangeAt(0).cloneRange();take(e.clipboardData);},true);
document.body.addEventListener('dragover',function(e){e.preventDefault();},true);
document.body.addEventListener('drop',function(e){if(!e.dataTransfer)return;e.preventDefault();var r=document.caretRangeFromPoint&&document.caretRangeFromPoint(e.clientX,e.clientY);if(r)window.__ternRange=r;take(e.dataTransfer);},true);
document.body.addEventListener('input',function(){B.input(tok);});
})()"""
