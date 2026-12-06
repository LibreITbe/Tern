package dev.tern.beta.widget

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.tern.beta.TernApp
import dev.tern.beta.settings.pages.Segmented
import dev.tern.beta.settings.pages.Select
import dev.tern.beta.settings.pages.SettingRow
import dev.tern.beta.settings.pages.SwitchLine
import dev.tern.beta.today.PrimaryButton
import dev.tern.beta.today.SecondaryButton
import dev.tern.beta.ui.LocalTokens
import dev.tern.beta.ui.TernTheme
import dev.tern.beta.ui.rem
import dev.tern.beta.ui.remSp
import dev.tern.beta.ui.tr

/**
 * The widget's settings (opened when it's placed, and from the widget's edit button on
 * Android 12+): background opacity, colours, All / People, account, row size, Mark as read.
 * The top shows the real widget ([TernWidget.previewViews]) over the wallpaper.
 */
class WidgetConfigure : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent?.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
            ?: AppWidgetManager.INVALID_APPWIDGET_ID
        if (id == AppWidgetManager.INVALID_APPWIDGET_ID) { finish(); return }
        val result = Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
        // Leaving without Save: a new widget isn't placed, an existing one stays as it was.
        setResult(Activity.RESULT_CANCELED, result)
        val start = WidgetSettings.load(this, id)
        setContent {
            TernTheme {
                Screen(start, onCancel = { finish() }) { s ->
                    WidgetSettings.save(this, id, s)
                    TernWidget.refresh(applicationContext, intArrayOf(id))
                    setResult(Activity.RESULT_OK, result)
                    finish()
                }
            }
        }
    }
}

@Composable
private fun Screen(start: WidgetSettings, onCancel: () -> Unit, onSave: (WidgetSettings) -> Unit) {
    val tk = LocalTokens.current
    var s by remember { mutableStateOf(start) }
    val accounts by produceState(emptyList<Pair<String, String>>()) {
        value = TernApp.instance.db.accounts().list().filter { it.sharedFrom == null }
            .map { it.key to it.displayName.ifBlank { it.username } }
    }
    val content by produceState<TernWidget.Content?>(null, s.show, s.account, s.meeting) {
        value = runCatching { TernWidget.content(s) }.getOrNull()
    }
    Column(Modifier.fillMaxSize().systemBarsPadding()) {
        // The widget as it will look, on the wallpaper (the window shows it: Theme.Tern.WidgetConfig).
        AndroidView(
            // Clipped to the widget's rounded shape, as the launcher does (rows that don't fit stay hidden).
            factory = { ctx ->
                FrameLayout(ctx).apply {
                    val r = 24 * ctx.resources.displayMetrics.density
                    outlineProvider = object : android.view.ViewOutlineProvider() {
                        override fun getOutline(view: android.view.View, outline: android.graphics.Outline) =
                            outline.setRoundRect(0, 0, view.width, view.height, r)
                    }
                    clipToOutline = true
                }
            },
            update = { frame ->
                frame.removeAllViews()
                frame.addView(TernWidget.previewViews(frame.context, s, content).apply(frame.context, frame))
            },
            modifier = Modifier.fillMaxWidth().height(if (s.compact) 250.dp else 290.dp).padding(horizontal = 16.dp, vertical = 20.dp),
        )
        Column(Modifier.fillMaxWidth().weight(1f).clip(RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)).background(tk.surface)) {
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 1.2.rem, vertical = 1.rem)) {
            Text(tr("Widget settings"), color = tk.fg, fontWeight = FontWeight.Bold, fontSize = 1.3.remSp)
            SettingRow(
                tr("Background"),
                hint = if (s.clear) tr("At this opacity the text turns white with a shadow, so it stays readable on your wallpaper.") else null,
            ) {
                Segmented(WidgetSettings.OPACITIES.map { it to "$it%" }, s.opacity, { v -> s = s.copy(opacity = v) })
            }
            if (!s.clear) {
                SettingRow(tr("Colours")) {
                    Segmented(listOf("auto" to tr("Like the phone"), "light" to tr("Light"), "dark" to tr("Dark")), s.theme, { v -> s = s.copy(theme = v) })
                }
            }
            SettingRow(tr("Show"), hint = if (s.unread) tr("You can also switch with All | People on the widget.")
                else tr("The tick on a row takes it off the list.")) {
                Segmented(listOf(WidgetSettings.ALL to tr("All mail"), WidgetSettings.PEOPLE to tr("People"),
                    WidgetSettings.FLAGGED to tr("Flagged"), WidgetSettings.LATER to tr("Reply later")), s.show, { v -> s = s.copy(show = v) })
            }
            if (accounts.size > 1) {
                SettingRow(tr("Account")) {
                    Select(listOf<Pair<String?, String>>(null to tr("All accounts")) + accounts, s.account, { v -> s = s.copy(account = v) },
                        Modifier.fillMaxWidth())
                }
            }
            SettingRow(tr("Rows")) {
                Segmented(listOf(false to tr("Comfortable"), true to tr("Compact")), s.compact, { v -> s = s.copy(compact = v) })
            }
            SwitchLine(tr("Next meeting"), s.meeting,
                hint = tr("From an hour before until it ends, with Join for video calls.")) { v -> s = s.copy(meeting = v) }
            SwitchLine(if (s.unread) tr("Mark as read button on each row") else tr("Done button on each row"), s.tick) { v -> s = s.copy(tick = v) }
        }
        // Always in reach, whatever the scroll.
        HorizontalDivider(color = tk.border)
        Row(Modifier.fillMaxWidth().padding(horizontal = 1.2.rem, vertical = 0.8.rem),
            horizontalArrangement = Arrangement.spacedBy(0.6.rem, androidx.compose.ui.Alignment.End)) {
            SecondaryButton(tr("Cancel"), onClick = onCancel)
            PrimaryButton(tr("Save"), onClick = { onSave(s) })
        }
        }
    }
}
