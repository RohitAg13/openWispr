package com.voicerewriter

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import android.view.HapticFeedbackConstants
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import com.voicerewriter.ui.BrandCoral
import com.voicerewriter.ui.MarkCream
import com.voicerewriter.ui.Mulish
import com.voicerewriter.ui.OpenWisprTheme
import com.voicerewriter.ui.PlexMono
import com.voicerewriter.ui.SunsetBrush
import kotlin.math.roundToLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * The app's home: a stat band over a day-grouped feed of recent dictations, with a
 * Material-3 bottom nav (Home · Talk · Settings). Talk opens the existing dictation
 * sheet; Settings opens the existing full settings screen — only Home is new here.
 * Implements the "OpenWispr Mobile" design handoff (Home tab).
 */
/** How many unfinished recordings to show before collapsing the rest behind "See all". */
private const val UNFINISHED_PREVIEW = 3

class HomeActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge() // draw under the status/nav bars; the cream/plum bg fills the whole screen
        super.onCreate(savedInstanceState)
        setContent { OpenWisprTheme { HomeScreen() } }
        // First launch: route once into onboarding (it returns here when finished).
        lifecycleScope.launch {
            val done = withContext(Dispatchers.IO) {
                // Cheap, and this is the app's entry point: drop download leftovers from models
                // we no longer offer before anything starts fetching ~1GB of new ones. Sidecars
                // for current models are kept, since those are what a resume needs.
                ModelDownloader.sweepOrphans(this@HomeActivity)
                SettingsRepository(this@HomeActivity).get().hasCompletedOnboarding
            }
            if (!done && !isFinishing) startActivity(OnboardingActivity.intent(this@HomeActivity))
        }
    }

    private data class HomeData(
        val keepHistory: Boolean,
        val groups: List<DayGroup>,
        val stats: DictationStats,
        /** Recordings whose transcription never landed — offered back to the user to retry. */
        val unfinished: List<PendingRecording>,
    )

    private data class DayGroup(val label: String, val items: List<DictationEntry>)

    @Composable
    private fun HomeScreen() {
        val ctx = this
        val scope = rememberCoroutineScope()
        val lifecycle = LocalLifecycleOwner.current.lifecycle

        var data by remember { mutableStateOf<HomeData?>(null) }
        var viewBefore by remember { mutableStateOf(setOf<String>()) }
        var teachOpen by remember { mutableStateOf<String?>(null) }
        var editOpen by remember { mutableStateOf<String?>(null) }
        var toast by remember { mutableStateOf<String?>(null) }
        // Unfinished recordings are capped on first paint: they lead the screen, and an
        // unlucky run of failures used to push Recent and everything below it off the bottom.
        var showAllUnfinished by remember { mutableStateOf(false) }

        fun reload() {
            scope.launch {
                val d = withContext(Dispatchers.IO) { loadHome(ctx) }
                data = d
            }
        }

        // Reload every time the screen resumes (stats change as you dictate).
        DisposableEffect(lifecycle) {
            val obs = LifecycleEventObserver { _, e ->
                if (e == Lifecycle.Event.ON_RESUME) { reload(); restoreBubbleIfWanted(ctx) }
            }
            lifecycle.addObserver(obs)
            onDispose { lifecycle.removeObserver(obs) }
        }

        LaunchedEffect(toast) {
            if (toast != null) { kotlinx.coroutines.delay(2200); toast = null }
        }

        fun showToast(m: String) { toast = m }

        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Box(Modifier.fillMaxSize()) {
                Column(Modifier.fillMaxSize()) {
                    // Scroll area
                    Column(
                        Modifier.weight(1f).fillMaxWidth().statusBarsPadding()
                            .verticalScroll(rememberScrollState())
                            .padding(18.dp, 14.dp, 18.dp, 28.dp),
                    ) {
                        TopLockup()
                        Spacer(Modifier.height(18.dp))

                        val d = data
                        StatBand(d?.stats)

                        // Unfinished recordings sit above "Recent": they're the only thing on
                        // this screen that still needs the user, so they lead.
                        if (d != null && d.unfinished.isNotEmpty()) {
                            // The expand control lives in the header, not under the list: once
                            // expanded there can be a dozen cards, and a "Show fewer" at the
                            // bottom of them is somewhere you have to go looking for.
                            Row(
                                Modifier.fillMaxWidth().padding(top = 26.dp, bottom = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    stringResource(R.string.home_unfinished),
                                    style = MaterialTheme.typography.titleLarge,
                                    color = MaterialTheme.colorScheme.onBackground,
                                    modifier = Modifier.weight(1f),
                                )
                                if (d.unfinished.size > UNFINISHED_PREVIEW) {
                                    ActionText(
                                        if (showAllUnfinished) stringResource(R.string.home_show_fewer) else stringResource(R.string.home_see_all, d.unfinished.size),
                                        onClick = { showAllUnfinished = !showAllUnfinished },
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                }
                            }
                            // Said once for the whole section rather than on every card. It is the
                            // same sentence every time, and repeating it was most of each card's height.
                            Text(
                                if (d.unfinished.size == 1)
                                    stringResource(R.string.home_unfinished_one)
                                else
                                    stringResource(R.string.home_unfinished_many),
                                fontFamily = Mulish, fontSize = 12.5.sp, lineHeight = 18.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(bottom = 10.dp),
                            )
                            val shown = if (showAllUnfinished) d.unfinished else d.unfinished.take(UNFINISHED_PREVIEW)
                            shown.forEach { rec ->
                                UnfinishedCard(
                                    rec = rec,
                                    onRetry = { startActivity(RewriteActivity.retryIntent(ctx, rec.id)) },
                                    onDelete = {
                                        scope.launch {
                                            withContext(Dispatchers.IO) { PendingAudio.discard(ctx, rec.id) }
                                            reload(); showToast(ctx.getString(R.string.toast_recording_deleted))
                                        }
                                    },
                                )
                                Spacer(Modifier.height(7.dp))
                            }
                            Spacer(Modifier.height(2.dp))
                        }

                        Text(
                            stringResource(R.string.home_recent),
                            style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.onBackground,
                            modifier = Modifier.padding(top = 26.dp, bottom = 12.dp),
                        )

                        when {
                            d == null -> Unit
                            !d.keepHistory -> HistoryOffCard { openSettings() }
                            d.groups.isEmpty() -> EmptyHistoryCard()
                            else -> d.groups.forEach { group ->
                                DayHeader(group.label)
                                group.items.forEach { e ->
                                    EntryCard(
                                        entry = e,
                                        showBefore = viewBefore.contains(e.id),
                                        teachOpen = teachOpen == e.id,
                                        editOpen = editOpen == e.id,
                                        onToggleBefore = { before ->
                                            viewBefore = if (before) viewBefore + e.id else viewBefore - e.id
                                        },
                                        onCopy = {
                                            val txt = if (viewBefore.contains(e.id)) e.before else e.after
                                            copyToClipboard(txt); showToast(ctx.getString(R.string.toast_copied))
                                        },
                                        onEdit = {
                                            editOpen = if (editOpen == e.id) null else e.id
                                            if (editOpen == e.id) teachOpen = null
                                        },
                                        onSaveEdit = { newText, pairs ->
                                            val old = e.after
                                            if (newText.isNotBlank() && newText != old) {
                                                scope.launch {
                                                    withContext(Dispatchers.IO) {
                                                        DictationHistory.update(ctx, e.id, newText)
                                                        val repo = VocabRepository(ctx)
                                                        pairs.forEach { (from, to) -> runCatching { repo.learnAlias(from, to) } }
                                                        runCatching { repo.learnFromEdit(old, newText) }
                                                        runCatching {
                                                            CorrectionCorpus.record(ctx, CorrectionSample(
                                                                ts = System.currentTimeMillis(), category = "generic",
                                                                cleaned = old, final = newText, edited = true,
                                                            ))
                                                        }
                                                    }
                                                    editOpen = null
                                                    reload(); showToast(ctx.getString(R.string.toast_saved_learned))
                                                }
                                            } else {
                                                editOpen = null
                                            }
                                        },
                                        onCloseEdit = { editOpen = null },
                                        onTeach = {
                                            teachOpen = if (teachOpen == e.id) null else e.id
                                            if (teachOpen == e.id) editOpen = null
                                        },
                                        onDelete = {
                                            scope.launch {
                                                withContext(Dispatchers.IO) { DictationHistory.delete(ctx, e.id) }
                                                if (teachOpen == e.id) teachOpen = null
                                                if (editOpen == e.id) editOpen = null
                                                reload(); showToast(ctx.getString(R.string.toast_dictation_deleted))
                                            }
                                        },
                                        onSaveTeach = { pairs ->
                                            scope.launch {
                                                val valid = pairs.map { it.first.trim() to it.second.trim() }
                                                    .filter { it.first.isNotBlank() && it.second.isNotBlank() }
                                                if (valid.isNotEmpty()) {
                                                    withContext(Dispatchers.IO) {
                                                        val repo = VocabRepository(ctx)
                                                        valid.forEach { (from, to) -> runCatching { repo.learnAlias(from, to) } }
                                                    }
                                                    showToast(if (valid.size == 1) ctx.getString(R.string.toast_correction_saved) else ctx.getString(R.string.toast_corrections_saved, valid.size))
                                                }
                                                teachOpen = null
                                            }
                                        },
                                        onCloseTeach = { teachOpen = null },
                                    )
                                    Spacer(Modifier.height(11.dp))
                                }
                                Spacer(Modifier.height(13.dp))
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                    }

                    AppBottomBar(
                        selected = NavTab.HOME,
                        onHome = {},
                        onTalk = ::openTalk,
                        onSettings = ::openSettings,
                    )
                }

                // Snackbar
                AnimatedVisibility(
                    visible = toast != null,
                    modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 104.dp),
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.inverseSurface,
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.padding(horizontal = 16.dp),
                    ) {
                        Text(
                            toast ?: "",
                            color = MaterialTheme.colorScheme.inverseOnSurface,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(16.dp, 13.dp),
                        )
                    }
                }
            }
        }
    }

    // ---------------- pieces ----------------

    @Composable
    private fun TopLockup() {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(
                    painterResource(R.drawable.ic_aperture),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(28.dp),
                )
                Text(
                    "OpenWispr",
                    fontFamily = Mulish,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 19.sp,
                    letterSpacing = (-0.02).em,
                    color = MaterialTheme.colorScheme.onBackground,
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                Box(Modifier.size(11.dp).clip(CircleShape).background(SunsetBrush))
                Eyebrow(stringResource(R.string.home_ready))
            }
        }
    }

    @Composable
    private fun StatBand(stats: DictationStats?) {
        Surface(
            color = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(18.dp),
            border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(20.dp, 22.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                    StatCell(stringResource(R.string.stat_words), formatWords(stats?.totalWords ?: 0L), Modifier.weight(1f))
                    StatDivider()
                    StatCell(stringResource(R.string.stat_saved), formatSaved(stats?.timeSavedMinutes ?: 0.0), Modifier.weight(1f))
                    StatDivider()
                    StatCell(stringResource(R.string.stat_streak), (stats?.streakDays ?: 0).toString(), Modifier.weight(1f))
                }
                Spacer(Modifier.height(16.dp))
                Box(Modifier.fillMaxWidth().height(1.dp).background(MaterialTheme.colorScheme.outline.copy(alpha = 0.6f)))
                Spacer(Modifier.height(15.dp))
                // fillMaxWidth + weights so the pair can never ask for more room than the
                // band has. `fill = false` keeps each chip content-sized at ordinary font
                // scales (they do not stretch), while capping it at half the row once the
                // text grows — which is what stops the overflow that made the labels wrap.
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                    StatChip(stringResource(R.string.chip_accept), rateLabel(stats?.acceptRate ?: -1), Modifier.weight(1f, fill = false))
                    StatChip(stringResource(R.string.chip_on_device), rateLabel(stats?.onDeviceRate ?: -1), Modifier.weight(1f, fill = false))
                }
            }
        }
    }

    @Composable
    private fun StatCell(label: String, value: String, modifier: Modifier = Modifier) {
        Column(modifier) {
            Box(Modifier.width(22.dp).height(3.dp).clip(RoundedCornerShape(3.dp)).background(MaterialTheme.colorScheme.primary))
            Spacer(Modifier.height(11.dp))
            Text(
                value,
                fontFamily = Mulish,
                fontWeight = FontWeight.SemiBold,
                // Shrink by length rather than wrap. Compose 1.7 has no autoSize (it arrives
                // in 1.8), and these cells are ~73dp on a 360dp screen, so a long value has
                // to give somewhere. Giving on size keeps one line; giving on width is what
                // produced the two-characters-per-line band. [formatWords] keeps the common
                // case at four glyphs, so 30.sp is what almost everyone sees.
                // The ladder below says what fits this cell at font scale 1; dividing by the
                // scale holds that physical size however the user has set their text size.
                //
                // This is the one place in the app that deliberately opts out of text
                // scaling, and it is a trade, not an oversight. The cell is a fixed ~73dp
                // third of a 360dp row, so there is no extra width to grow into: measured on
                // a Pixel 7 at scale 1.3 — ordinary "large text", not an extreme setting —
                // "120.5k" scaled past the cell and ellipsised to "120.…". A number nobody
                // can read is not an accessible number. Every label around it still scales
                // normally; only these three values are pinned.
                fontSize = run {
                    val base = when (value.length) {
                        in 0..5 -> 30f
                        6 -> 25f
                        else -> 21f
                    }
                    (base / LocalDensity.current.fontScale).sp
                },
                letterSpacing = (-0.02).em,
                color = MaterialTheme.colorScheme.onSurface,
                // The real guard. Without these, a token with no break opportunity — any
                // number, with or without separators — is broken mid-token, and the band
                // collapses into a column of single characters. Clipping a stat is
                // recoverable; that was not.
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(9.dp))
            Eyebrow(label, size = 9.5f)
        }
    }

    @Composable
    private fun StatDivider() {
        // 10dp rather than 16dp: the two dividers were spending 66dp of a 284dp row on
        // whitespace, which is a third of one stat cell. Buys ~8dp per cell back.
        Box(Modifier.padding(horizontal = 10.dp).width(1.dp).height(60.dp).background(MaterialTheme.colorScheme.outline.copy(alpha = 0.6f)))
    }

    @Composable
    private fun StatChip(label: String, value: String, modifier: Modifier = Modifier) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = modifier.clip(RoundedCornerShape(20.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .padding(12.dp, 7.dp),
        ) {
            Box(Modifier.size(6.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary))
            // The label takes the weight, so it is the part that gives when the chip is
            // squeezed. Weighted children are measured from what the unweighted ones leave,
            // which keeps the number — the only part carrying information — whole: a chip
            // reading "ACCEPT .." is strictly worse than one reading "ACC… 95%".
            Eyebrow(label, size = 10f, modifier = Modifier.weight(1f, fill = false))
            Text(value, fontFamily = Mulish, fontWeight = FontWeight.SemiBold, fontSize = 12.5.sp,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
        }
    }

    @Composable
    private fun DayHeader(label: String) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(11.dp),
            modifier = Modifier.fillMaxWidth().padding(bottom = 11.dp),
        ) {
            Eyebrow(label, size = 10f, tracking = 0.14)
            Box(Modifier.weight(1f).height(1.dp).background(MaterialTheme.colorScheme.outline.copy(alpha = 0.7f)))
        }
    }

    @Composable
    private fun EntryCard(
        entry: DictationEntry,
        showBefore: Boolean,
        teachOpen: Boolean,
        editOpen: Boolean,
        onToggleBefore: (Boolean) -> Unit,
        onCopy: () -> Unit,
        onEdit: () -> Unit,
        onSaveEdit: (String, List<Pair<String, String>>) -> Unit,
        onCloseEdit: () -> Unit,
        onTeach: () -> Unit,
        onDelete: () -> Unit,
        onSaveTeach: (List<Pair<String, String>>) -> Unit,
        onCloseTeach: () -> Unit,
    ) {
        Surface(
            color = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(14.dp),
            border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                // header: app + time
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                        Box(
                            Modifier.size(22.dp).clip(RoundedCornerShape(7.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                entry.appLabel.take(1).uppercase(),
                                fontFamily = PlexMono, fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Text(entry.appLabel, fontFamily = Mulish, fontWeight = FontWeight.SemiBold,
                            fontSize = 13.5.sp, color = MaterialTheme.colorScheme.onSurface)
                    }
                    Text(clockTime(entry.timestamp), fontFamily = PlexMono, fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }

                // meta chips
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    MetaChip(durationLabel(entry.durationSec))
                    MetaChip(stringResource(R.string.home_words_count, entry.words))
                    if (entry.onDevice) MetaChip(stringResource(R.string.home_on_device_chip), dot = true)
                }

                // text (before / after) — or the inline editor when editing
                if (editOpen) {
                    EditForm(entry = entry, onSave = onSaveEdit, onCancel = onCloseEdit)
                } else {
                    Text(
                        if (showBefore) entry.before else entry.after,
                        fontFamily = Mulish,
                        fontSize = 15.sp,
                        lineHeight = 22.sp,
                        color = if (showBefore) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                        fontStyle = if (showBefore) androidx.compose.ui.text.font.FontStyle.Italic else androidx.compose.ui.text.font.FontStyle.Normal,
                    )
                }

                if (teachOpen) TeachForm(onSave = onSaveTeach, onCancel = onCloseTeach)

                // footer: before/after toggle + actions (hidden while the inline editor is open)
                if (!editOpen) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween) {
                        BeforeAfterToggle(showBefore, onToggleBefore)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            ActionText(stringResource(R.string.action_edit), onClick = onEdit)
                            ActionText(stringResource(R.string.action_copy), onClick = onCopy)
                            ActionText(stringResource(R.string.action_teach), onClick = onTeach)
                            ActionDelete(onClick = onDelete)
                        }
                    }
                }
            }
        }
    }

    /**
     * A recording whose transcription never landed. The point of the card is reassurance
     * first — the audio is still here — and a one-tap way to run it again.
     */
    @Composable
    private fun UnfinishedCard(rec: PendingRecording, onRetry: () -> Unit, onDelete: () -> Unit) {
        Surface(
            color = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(14.dp),
            border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.primary),
            modifier = Modifier.fillMaxWidth(),
        ) {
            // Two lines, not four stacked blocks. An unfinished recording needs to be
            // recognised and acted on, which takes a name, when, how long — and the two
            // buttons. Everything else was prose the user reads once, now in the header.
            Row(
                Modifier.fillMaxWidth().padding(start = 13.dp, end = 10.dp, top = 10.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        rec.appLabel.ifBlank { stringResource(R.string.home_dictation_fallback) },
                        fontFamily = Mulish, fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        stringResource(R.string.home_recording_meta, durationLabel(rec.durationSec), clockTime(rec.timestamp)),
                        fontFamily = PlexMono, fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
                ActionDelete(onClick = onDelete)
                Spacer(Modifier.width(6.dp))
                Box(
                    Modifier.clip(RoundedCornerShape(20.dp)).background(MaterialTheme.colorScheme.primary)
                        .clickable(onClick = onRetry).padding(16.dp, 8.dp),
                ) {
                    Text(stringResource(R.string.action_retry), fontFamily = Mulish, fontWeight = FontWeight.SemiBold, fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onPrimary)
                }
            }
        }
    }

    @Composable
    private fun BeforeAfterToggle(showBefore: Boolean, onToggle: (Boolean) -> Unit) {
        Row(
            Modifier.clip(RoundedCornerShape(9.dp)).background(MaterialTheme.colorScheme.surfaceVariant).padding(3.dp),
        ) {
            SegItem(stringResource(R.string.seg_before), selected = showBefore) { onToggle(true) }
            SegItem(stringResource(R.string.seg_after), selected = !showBefore) { onToggle(false) }
        }
    }

    @Composable
    private fun SegItem(label: String, selected: Boolean, onClick: () -> Unit) {
        Box(
            Modifier.clip(RoundedCornerShape(7.dp))
                .background(if (selected) MaterialTheme.colorScheme.surface else Color.Transparent)
                .clickable(onClick = onClick)
                .padding(11.dp, 5.dp),
        ) {
            Text(
                label,
                fontFamily = Mulish,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                fontSize = 12.sp,
                color = if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    /**
     * Delete is an icon and not a word: at the width this card gives the action row, "Elimina"
     * and "Supprimer" wrapped onto two lines next to Before/After/Edit/Copy/Teach.
     */
    @Composable
    private fun ActionDelete(onClick: () -> Unit) {
        Icon(
            Icons.Filled.Delete,
            contentDescription = stringResource(R.string.action_delete),
            tint = MaterialTheme.colorScheme.error,
            modifier = Modifier.clip(RoundedCornerShape(8.dp))
                .clickable(onClick = onClick).padding(8.dp, 6.dp).size(16.dp),
        )
    }

    @Composable
    private fun ActionText(label: String, onClick: () -> Unit, color: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
        Text(
            label,
            fontFamily = Mulish,
            fontWeight = FontWeight.Medium,
            fontSize = 12.5.sp,
            color = color,
            modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onClick).padding(8.dp, 6.dp),
        )
    }

    @Composable
    private fun TeachForm(onSave: (List<Pair<String, String>>) -> Unit, onCancel: () -> Unit) {
        // One or more corrections in a single pass — "When I say X, write Y" rows you can stack
        // before saving, so fixing several mis-heard words doesn't mean reopening the form N times.
        var pairs by remember { mutableStateOf(listOf("" to "")) }
        fun setFrom(i: Int, v: String) { pairs = pairs.toMutableList().also { it[i] = v to it[i].second } }
        fun setTo(i: Int, v: String) { pairs = pairs.toMutableList().also { it[i] = it[i].first to v } }
        Surface(
            color = MaterialTheme.colorScheme.surfaceVariant,
            shape = RoundedCornerShape(11.dp),
            border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(13.dp), verticalArrangement = Arrangement.spacedBy(11.dp)) {
                Eyebrow(if (pairs.size > 1) stringResource(R.string.teach_many) else stringResource(R.string.teach_one), size = 10f, tracking = 0.1)
                pairs.forEachIndexed { i, (from, to) ->
                    if (i > 0) Box(Modifier.fillMaxWidth().height(1.dp).background(MaterialTheme.colorScheme.outline.copy(alpha = 0.5f)))
                    TeachField(stringResource(R.string.teach_when_i_say), from, { setFrom(i, it) }, "distil")
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(Modifier.weight(1f)) { TeachField(stringResource(R.string.teach_write), to, { setTo(i, it) }, "DistilWhisper") }
                        if (pairs.size > 1) {
                            Text(stringResource(R.string.action_remove), fontFamily = Mulish, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.clip(RoundedCornerShape(8.dp))
                                    .clickable { pairs = pairs.filterIndexed { idx, _ -> idx != i }.ifEmpty { listOf("" to "") } }
                                    .padding(8.dp, 18.dp))
                        }
                    }
                }
                Text(stringResource(R.string.action_add_another), fontFamily = Mulish, fontWeight = FontWeight.SemiBold, fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable { pairs = pairs + ("" to "") }.padding(6.dp, 4.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier.clip(RoundedCornerShape(20.dp)).background(MaterialTheme.colorScheme.primary)
                            .clickable { onSave(pairs) }.padding(18.dp, 9.dp),
                    ) {
                        Text(stringResource(R.string.action_save), fontFamily = Mulish, fontWeight = FontWeight.SemiBold, fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onPrimary)
                    }
                    Text(stringResource(R.string.action_cancel), fontFamily = Mulish, fontWeight = FontWeight.Medium, fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.clip(RoundedCornerShape(20.dp)).clickable(onClick = onCancel).padding(14.dp, 9.dp))
                }
            }
        }
    }

    /**
     * Inline editor for a past dictation's kept text. Primary mode renders the sentence
     * with each word individually tappable — tap a mis-transcribed word and fix just that
     * word in place (no retyping the rest). A "full text" fallback exposes the whole string
     * for bigger changes. On save the caller updates the stored entry and teaches the fix.
     */
    @Composable
    private fun EditForm(
        entry: DictationEntry,
        onSave: (String, List<Pair<String, String>>) -> Unit,
        onCancel: () -> Unit,
    ) {
        val cs = MaterialTheme.colorScheme
        val wordRe = remember { Regex("[\\p{L}\\p{N}'’.@/-]+") }
        var working by remember(entry.id) { mutableStateOf(entry.after) }
        var fullText by remember(entry.id) { mutableStateOf(false) }
        var editIdx by remember(entry.id) { mutableStateOf<Int?>(null) }
        var draft by remember(entry.id) { mutableStateOf("") }
        val pairs = remember(entry.id) { mutableStateListOf<Pair<String, String>>() }

        val tokens = remember(working) { wordRe.findAll(working).toList() }

        Surface(
            color = MaterialTheme.colorScheme.surfaceVariant,
            shape = RoundedCornerShape(11.dp),
            border = androidx.compose.foundation.BorderStroke(1.dp, cs.outline),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(13.dp), verticalArrangement = Arrangement.spacedBy(11.dp)) {
                Eyebrow(if (fullText) "Edit full text" else stringResource(R.string.tap_word_to_fix), size = 10f, tracking = 0.1)

                if (fullText) {
                    Surface(
                        color = cs.surface, shape = RoundedCornerShape(8.dp),
                        border = androidx.compose.foundation.BorderStroke(1.dp, cs.outline),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Box(Modifier.padding(11.dp, 9.dp)) {
                            BasicTextField(
                                value = working, onValueChange = { working = it },
                                textStyle = MaterialTheme.typography.bodyLarge.copy(
                                    fontFamily = Mulish, fontSize = 15.sp, lineHeight = 22.sp, color = cs.onSurface,
                                ),
                                cursorBrush = SolidColor(cs.primary),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                } else {
                    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
                    val annotated = buildAnnotatedString {
                        append(working)
                        editIdx?.let { i ->
                            tokens.getOrNull(i)?.let { m ->
                                addStyle(SpanStyle(color = cs.primary, fontWeight = FontWeight.Bold), m.range.first, m.range.last + 1)
                            }
                        }
                    }
                    Text(
                        annotated,
                        fontFamily = Mulish, fontSize = 15.sp, lineHeight = 22.sp, color = cs.onSurface,
                        onTextLayout = { layout = it },
                        modifier = Modifier.fillMaxWidth().pointerInput(tokens) {
                            detectTapGestures { pos ->
                                val lr = layout ?: return@detectTapGestures
                                val off = lr.getOffsetForPosition(pos)
                                val idx = tokens.indexOfFirst { off >= it.range.first && off <= it.range.last + 1 }
                                if (idx >= 0) { editIdx = idx; draft = tokens[idx].value }
                            }
                        },
                    )

                    if (editIdx != null) {
                        val original = tokens.getOrNull(editIdx!!)?.value ?: ""
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("Fix “$original”", fontFamily = Mulish, fontSize = 11.sp, color = cs.onSurfaceVariant)
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Surface(
                                    color = cs.surface, shape = RoundedCornerShape(8.dp),
                                    border = androidx.compose.foundation.BorderStroke(1.dp, cs.outline),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Box(Modifier.padding(11.dp, 9.dp)) {
                                        BasicTextField(
                                            value = draft, onValueChange = { draft = it }, singleLine = true,
                                            textStyle = MaterialTheme.typography.bodyLarge.copy(
                                                fontFamily = Mulish, fontSize = 14.sp, color = cs.onSurface,
                                            ),
                                            cursorBrush = SolidColor(cs.primary),
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                    }
                                }
                                Text(
                                    stringResource(R.string.action_set), fontFamily = Mulish, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, color = cs.primary,
                                    modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable {
                                        val i = editIdx
                                        val m = i?.let { tokens.getOrNull(it) }
                                        val fixed = draft.trim()
                                        if (m != null && fixed.isNotEmpty() && !fixed.equals(m.value, ignoreCase = true)) {
                                            pairs.add(m.value to fixed)
                                            working = working.replaceRange(m.range, fixed)
                                        }
                                        editIdx = null
                                    }.padding(10.dp, 8.dp),
                                )
                                Text(
                                    stringResource(R.string.action_cancel), fontFamily = Mulish, fontSize = 13.sp, color = cs.onSurfaceVariant,
                                    modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable { editIdx = null }.padding(8.dp, 8.dp),
                                )
                            }
                        }
                    }
                }

                Text(
                    if (fullText) stringResource(R.string.fix_words) else stringResource(R.string.edit_full_text),
                    fontFamily = Mulish, fontWeight = FontWeight.SemiBold, fontSize = 12.sp, color = cs.primary,
                    modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable { fullText = !fullText; editIdx = null }.padding(6.dp, 4.dp),
                )

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier.clip(RoundedCornerShape(20.dp)).background(cs.primary)
                            .clickable { onSave(working, pairs.toList()) }.padding(18.dp, 9.dp),
                    ) {
                        Text(stringResource(R.string.action_save), fontFamily = Mulish, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, color = cs.onPrimary)
                    }
                    Text(
                        stringResource(R.string.action_cancel), fontFamily = Mulish, fontWeight = FontWeight.Medium, fontSize = 13.sp, color = cs.onSurfaceVariant,
                        modifier = Modifier.clip(RoundedCornerShape(20.dp)).clickable(onClick = onCancel).padding(14.dp, 9.dp),
                    )
                }
            }
        }
    }

    @Composable
    private fun TeachField(label: String, value: String, onChange: (String) -> Unit, placeholder: String) {
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(label, fontFamily = Mulish, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Surface(
                color = MaterialTheme.colorScheme.surface,
                shape = RoundedCornerShape(8.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Box(Modifier.padding(11.dp, 9.dp)) {
                    if (value.isEmpty()) {
                        Text(placeholder, fontFamily = Mulish, fontSize = 14.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f))
                    }
                    BasicTextField(
                        value = value,
                        onValueChange = onChange,
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyLarge.copy(
                            fontFamily = Mulish, fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurface,
                        ),
                        cursorBrush = androidx.compose.ui.graphics.SolidColor(MaterialTheme.colorScheme.primary),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }

    @Composable
    private fun MetaChip(label: String, dot: Boolean = false) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(MaterialTheme.colorScheme.surfaceVariant).padding(8.dp, 3.dp),
        ) {
            if (dot) Box(Modifier.size(4.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary))
            Text(label, fontFamily = PlexMono, fontSize = 9.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }

    @Composable
    private fun HistoryOffCard(onOpen: () -> Unit) {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.fillMaxWidth().clickable(onClick = onOpen),
        ) {
            Row(Modifier.padding(20.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Box(Modifier.size(46.dp).clip(CircleShape).background(SunsetBrush), contentAlignment = Alignment.Center) {
                    Icon(painterResource(R.drawable.ic_aperture), null, tint = MarkCream, modifier = Modifier.size(26.dp))
                }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(R.string.home_history_off), fontFamily = Mulish, fontWeight = FontWeight.SemiBold, fontSize = 15.sp,
                        color = MaterialTheme.colorScheme.onSurface)
                    Text(stringResource(R.string.home_history_off_body),
                        fontFamily = Mulish, fontSize = 12.5.sp, lineHeight = 18.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }

    @Composable
    private fun EmptyHistoryCard() {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surface,
            border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.fillMaxWidth().padding(36.dp), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(stringResource(R.string.home_no_history), fontFamily = Mulish, fontWeight = FontWeight.SemiBold, fontSize = 15.sp,
                    color = MaterialTheme.colorScheme.onSurface)
                Text(stringResource(R.string.home_no_history_body), fontFamily = Mulish, fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }

    @Composable
    private fun Eyebrow(text: String, size: Float = 11f, tracking: Double = 0.1, modifier: Modifier = Modifier) {
        Text(
            text.uppercase(),
            modifier = modifier,
            fontFamily = PlexMono,
            fontSize = size.sp,
            letterSpacing = tracking.em,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            // Same guard as [StatCell], for the same reason. Measured on a Pixel 7 at 360dp
            // with the font scale at 1.3 — an ordinary "large text" setting, not an extreme
            // one — the ON-DEVICE chip label broke into "ON-D / EVIC / E". An uppercase
            // monospaced word has no break opportunity Compose is willing to respect, so
            // without this it is split mid-word rather than given less room.
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }

    // ---------------- nav ----------------

    private fun openTalk() {
        startActivity(
            Intent(this, RewriteActivity::class.java)
                .putExtra(RewriteActivity.EXTRA_AUTO_RECORD, true),
        )
    }

    private fun openSettings() {
        startActivity(Intent(this, SettingsActivity::class.java))
    }

    private fun copyToClipboard(text: String) {
        val cb = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cb.setPrimaryClip(ClipData.newPlainText("dictation", text))
    }

    /**
     * Second line of defence behind [BootReceiver]: if the user wants the bubble but it isn't
     * running, start it when they open the app. Covers the cases the boot broadcast misses, which
     * on real devices is most of them — an OEM battery manager killing the service, a force-stop,
     * or an aggressive task-killer. Cheap: a SharedPreferences read and a static check.
     */
    private fun restoreBubbleIfWanted(ctx: Context) {
        if (BubbleService.isRunning) return
        if (!BubblePrefs.enabled(ctx)) return
        if (!SetupUtils.canDrawOverlays(ctx)) return
        try {
            SetupUtils.startBubble(ctx)
        } catch (e: Exception) {
            android.util.Log.w("HomeActivity", "couldn't restore the bubble", e)
        }
    }

    // ---------------- data + formatting ----------------

    private fun loadHome(ctx: Context): HomeData {
        val keep = DictationHistory.keepHistory(ctx)
        val entries = if (keep) DictationHistory.all(ctx) else emptyList()
        val groups = LinkedHashMap<String, MutableList<DictationEntry>>()
        for (e in entries) {
            groups.getOrPut(dayLabel(ctx, e.timestamp)) { mutableListOf() }.add(e)
        }
        // "Unfinished" is derived, never stored: a saved recording with no result that nothing
        // is currently transcribing. After a crash that set is exactly right with no repair.
        val unfinished = if (keep) PendingAudio.unfinished(ctx) else emptyList()
        return HomeData(keep, groups.map { DayGroup(it.key, it.value) }, DictationHistory.stats(ctx), unfinished)
    }

    /**
     * Compact, because this value shares a row with two others and the cell is narrow.
     *
     * `"%,d"` was the bug behind the stats band wrapping to about two characters per line on
     * a Samsung S21 (reported by email, 2026-11): it grows without bound, so a heavy user hit
     * "120,000" — seven glyphs needing ~107dp at 30.sp, in a cell that is ~73dp on a 360dp
     * screen (360 − 36 outer − 40 inner − 66 for two dividers, over three cells). Thousands
     * separators also give the line breaker nothing to break on, so Compose split *inside* the
     * token, one or two characters per line. At Samsung's large font scale it needed ~139dp.
     *
     * Four glyphs is the worst case now ("12.4k", "1.2M"), which fits with room to spare, and
     * it matches [formatSaved], which has always compacted ("1.5h").
     */
    private fun formatWords(n: Long): String = when {
        n < 10_000 -> "%,d".format(n)                      // "9,999" — locale separator is correct
        // 999_500, not 1_000_000: above it, n/1000 rounds to "1000.0" and we would print
        // "1000k" instead of "1M".
        n < 999_500 -> compact(n / 1_000.0) + "k"          // "12.4k", "120k"
        else -> compact(n / 1_000_000.0) + "M"             // "1.2M", "15M"
    }

    /**
     * One decimal place, dropped when it would be a zero, so a round value doesn't spend two
     * glyphs saying ".0".
     *
     * Decided numerically rather than by stripping a ".0" suffix: `"%.1f"` uses the default
     * locale, so in a comma-decimal locale the suffix is ",0" and string matching silently
     * fails — "120,0k" reached the one place on the screen with the least room for it. The
     * locale itself is left alone, because "12,4k" is the correct German rendering; only the
     * decision about whether to show a decimal has to be locale-independent.
     */
    private fun compact(value: Double): String =
        if ((value * 10).roundToLong() % 10L == 0L) "%.0f".format(value) else "%.1f".format(value)

    private fun formatSaved(minutes: Double): String {
        if (minutes < 1) return "0m"
        return if (minutes >= 60) "%.1fh".format(minutes / 60.0) else "${minutes.toInt()}m"
    }

    private fun rateLabel(pct: Int): String = if (pct < 0) "n/a" else "$pct%"

    private fun durationLabel(sec: Int): String = "${sec / 60}:${(sec % 60).toString().padStart(2, '0')}"

    private fun clockTime(ts: Long): String = SimpleDateFormat("h:mm a", Locale.US).format(Date(ts))

    private fun dayLabel(context: Context, ts: Long): String {
        val now = Calendar.getInstance()
        val then = Calendar.getInstance().apply { timeInMillis = ts }
        fun ymd(c: Calendar) = c.get(Calendar.YEAR) * 1000 + c.get(Calendar.DAY_OF_YEAR)
        val diff = ymd(now) - ymd(then)
        return when {
            diff == 0 -> context.getString(R.string.date_today)
            diff == 1 -> context.getString(R.string.date_yesterday)
            diff in 2..6 -> SimpleDateFormat("EEEE", Locale.getDefault()).format(Date(ts))
            else -> SimpleDateFormat("EEEE · MMM d", Locale.getDefault()).format(Date(ts))
        }
    }
}
