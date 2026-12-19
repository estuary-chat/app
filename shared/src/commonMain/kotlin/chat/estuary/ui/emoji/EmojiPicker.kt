package chat.estuary.ui.emoji

import chat.estuary.ui.common.onSecondaryClick
import chat.estuary.ui.common.arrowKeysMoveFocus
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalFocusManager
import chat.estuary.platform.canShowEmoji
import org.jetbrains.compose.resources.DrawableResource
import org.jetbrains.compose.resources.StringResource
import chat.estuary.app.LocalApp
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import org.jetbrains.compose.resources.painterResource
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Search
import androidx.compose.foundation.border
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.KeyboardActionHandler
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import chat.estuary.resources.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.focus.onFocusChanged
import org.jetbrains.compose.resources.stringResource
import chat.estuary.platform.countryNames
import chat.estuary.platform.unicodeName
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import chat.estuary.platform.systemEmojiStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/*
 * The emoji picker: androidx emoji2's emoji lists (kept up to date with each Unicode release, with
 * skin-tone and gender variants), drawn with the phone's own emoji font. Emoji the font can't show
 * are left out. (The library's own picker view draws emoji into small bitmaps and scales them up,
 * which looks blurry.)
 */

/** One emoji and, if it has any, all its versions (skin tones, genders), itself first. */
class EmojiItem(val emoji: String, val variants: List<String>) {
    /** Lowercase words to search by: its Unicode name ("grinning face"), a flag's country. */
    val name: String by lazy { emojiName(emoji) }
}

/**
 * The words an emoji is found by, from Android's Unicode data (no data of our own): the names of
 * its characters, without joiners and skin tones; for a flag, its country in English and in the
 * phone's language.
 */
private fun emojiName(emoji: String): String {
    val points = emoji.codePoints().toArray()
    if (points.size == 2 && points.all { it in 0x1F1E6..0x1F1FF }) {
        val code = points.map { 'A' + (it - 0x1F1E6) }.joinToString("")
        return "flag ${countryNames(code)} $code".lowercase()
    }
    return points
        .filter { it != 0x200D && it != 0xFE0F && it !in 0x1F3FB..0x1F3FF && it != 0x20E3 }
        .mapNotNull { unicodeName(it) }
        .joinToString(" ")
        .lowercase()
}

/** A word typed in the search, as the forms it may take in emoji names. */
private class SearchTerm(val forms: List<String>)

/**
 * The words of [search] as [SearchTerm]s: each word without endings ("smile" and "smiley" find
 * "smiling", "hearts" finds "heart"), plus a few everyday words Unicode names don't use ("lol",
 * "thanks", "happy").
 */
private fun searchTerms(search: String): List<SearchTerm> =
    search.split(' ').filter(String::isNotEmpty).map { word ->
        val stem = stem(word)
        SearchTerm((listOf(stem) + ALIASES[word].orEmpty() + ALIASES[stem].orEmpty()).distinct())
    }

/** [word] without its endings, keeping at least three letters. */
private fun stem(word: String): String {
    var stem = word
    while (true) {
        val suffix = SUFFIXES.firstOrNull { stem.endsWith(it) && stem.length - it.length >= 3 } ?: return stem
        stem = stem.dropLast(suffix.length)
    }
}

private val SUFFIXES = listOf("ing", "ies", "es", "ed", "s", "e", "y")

/** Everyday words (or their stems) and the words emoji names use for them. */
private val ALIASES = mapOf(
    "lol" to listOf("tears of joy", "rolling on the floor"),
    "haha" to listOf("tears of joy", "grinning"),
    "laugh" to listOf("tears of joy", "grinning squinting"),
    "happ" to listOf("smiling", "grinning"),
    "sad" to listOf("frowning", "crying", "disappointed", "pensive"),
    "angry" to listOf("pouting", "steam"),
    "love" to listOf("heart", "kiss"),
    "thank" to listOf("folded hands"),
    "pray" to listOf("folded hands"),
    "please" to listOf("folded hands", "pleading"),
    "ok" to listOf("ok hand", "thumbs up"),
    "yes" to listOf("thumbs up", "check mark"),
    "like" to listOf("thumbs up"),
    "cool" to listOf("sunglasses"),
    "wow" to listOf("astonished", "open mouth"),
    "shock" to listOf("astonished", "screaming"),
    "party" to listOf("confetti"),
    "celebrat" to listOf("party", "confetti"),
    "clap" to listOf("clapping"),
    "sleep" to listOf("zzz"),
    "sick" to listOf("thermometer", "nauseated", "vomiting", "medical mask"),
    "money" to listOf("dollar"),
    "100" to listOf("hundred points"),
)

/** Whether every typed word appears (in one of its forms) in [EmojiItem.name]. */
private fun EmojiItem.matches(terms: List<SearchTerm>) = terms.all { term -> term.forms.any { it in name } }

/** How long typing must pause before the search runs (swipe-typing sends many changes). */
private const val SEARCH_DELAY_MS = 200L

/**
 * The search box over emoji (and custom emoji), as slim as the message field. [onQueryChange] gets
 * the text once typing pauses ([SEARCH_DELAY_MS]); clearing it is passed on at once. The box keeps
 * its own text, so typing (and swipe-typing) never waits for the results.
 */
@Composable
fun EmojiSearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    onFocusChange: (Boolean) -> Unit = {},
    /** A hardware keyboard's Enter: the first result (else nothing). */
    onSubmit: (() -> Unit)? = null,
) {
    val state = rememberTextFieldState(query)
    val focusManager = LocalFocusManager.current
    val currentOnSubmit by rememberUpdatedState(onSubmit)
    val currentOnQueryChange by rememberUpdatedState(onQueryChange)
    LaunchedEffect(state) {
        snapshotFlow { state.text.toString() }.collectLatest { text ->
            if (text.isNotBlank()) delay(SEARCH_DELAY_MS)
            currentOnQueryChange(text)
        }
    }
    val colors = MaterialTheme.colorScheme
    val keyboard = LocalSoftwareKeyboardController.current
    BasicTextField(
        state = state,
        textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
        cursorBrush = SolidColor(colors.primary),
        lineLimits = TextFieldLineLimits.SingleLine,
        // The keyboard's search key: done typing, the keyboard goes and the results stay.
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        onKeyboardAction = KeyboardActionHandler { keyboard?.hide() },
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 4.dp)
            .onFocusChanged { onFocusChange(it.isFocused) }
            // A hardware keyboard: Enter picks the first result, ↓ goes down into the emoji.
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (event.key) {
                    Key.Enter, Key.NumPadEnter -> currentOnSubmit?.let { it(); true } ?: false
                    Key.DirectionDown -> focusManager.moveFocus(FocusDirection.Down)
                    else -> false
                }
            },
        decorator = { field ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .heightIn(min = 40.dp)
                    .border(1.dp, colors.outlineVariant, RoundedCornerShape(20.dp))
                    .padding(start = 12.dp, end = 4.dp),
            ) {
                Icon(Icons.Default.Search, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
                Box(Modifier.weight(1f).padding(horizontal = 8.dp), contentAlignment = Alignment.CenterStart) {
                    if (state.text.isEmpty()) {
                        Text(
                            stringResource(Res.string.emoji_search),
                            style = MaterialTheme.typography.bodyLarge,
                            color = colors.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                    field()
                }
                if (state.text.isNotEmpty()) {
                    IconButton(onClick = { state.clearText() }, modifier = Modifier.size(36.dp)) {
                        Icon(
                            Icons.Default.Close,
                            stringResource(Res.string.emoji_search_clear),
                            tint = colors.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        },
    )
}

class EmojiCategory(val name: StringResource, val icon: DrawableResource, val emojis: List<EmojiItem>)

/** The lists (AndroidX emoji picker's data, Apache-2.0, in composeResources/files/emoji), their names and icons. */
private val CATEGORIES = listOf(
    Triple("emotions", Res.string.emoji_category_emotions, Res.drawable.ic_emoji_cat_emotions),
    // The gender-inclusive list (Android 12 and later have these emoji).
    Triple("people_gender_inclusive", Res.string.emoji_category_people, Res.drawable.ic_emoji_cat_people),
    Triple("animals_nature", Res.string.emoji_category_animals_nature, Res.drawable.ic_emoji_cat_nature),
    Triple("food_drink", Res.string.emoji_category_food_drink, Res.drawable.ic_emoji_cat_food),
    Triple("travel_places", Res.string.emoji_category_travel_places, Res.drawable.ic_emoji_cat_travel),
    Triple("activity", Res.string.emoji_category_activity, Res.drawable.ic_emoji_cat_activity),
    Triple("objects", Res.string.emoji_category_objects, Res.drawable.ic_emoji_cat_objects),
    Triple("symbols", Res.string.emoji_category_symbols, Res.drawable.ic_emoji_cat_symbols),
    Triple("flags", Res.string.emoji_category_flags, Res.drawable.ic_emoji_cat_flags),
)

/** The emoji lists, read once per process. */
object EmojiData {
    @kotlin.concurrent.Volatile
    var loaded: List<EmojiCategory>? = null
        private set

    suspend fun load(): List<EmojiCategory> = loaded ?: withContext(Dispatchers.Default) {
        CATEGORIES.map { (file, name, icon) ->
            val emojis = Res.readBytes("files/emoji/$file.csv").decodeToString().lineSequence().mapNotNull { line ->
                val forms = line.split(',').map(String::trim).filter(String::isNotEmpty)
                val base = forms.firstOrNull()?.takeIf(::canShowEmoji) ?: return@mapNotNull null
                val others = forms.drop(1).distinct().filter { it != base && canShowEmoji(it) }
                EmojiItem(base, if (others.isEmpty()) emptyList() else listOf(base) + others)
            }.toList()
            EmojiCategory(name, icon, emojis)
        }.also { categories ->
            val all = categories.flatMap { it.emojis }
            byVersion = buildMap {
                all.forEach { item ->
                    put(item.emoji, item)
                    item.variants.forEach { put(it, item) }
                }
            }
            loaded = categories
        }
    }

    /** Every version of every emoji, to its emoji (for Recent); worked out with the lists, once. */
    @kotlin.concurrent.Volatile
    var byVersion: Map<String, EmojiItem> = emptyMap()
        private set
}

/** At most this many search results. */
private const val MAX_RESULTS = 120

/** The skin tone modifiers, light to dark (U+1F3FB to U+1F3FF). */

private const val VARIATION_SELECTOR = "️"

private fun withoutTones(emoji: String) =
    SKIN_TONES.fold(emoji.replace(VARIATION_SELECTOR, "")) { text, tone -> text.replace(tone, "") }

/**
 * [item] in skin tone [tone] (see [EmojiPrefs.skinTone]): the version that is the same emoji with
 * only that tone (every person in it, for several), or `null` if it has none.
 */
private fun toned(item: EmojiItem, tone: Int): String? {
    if (tone == 0 || item.variants.isEmpty()) return null
    val modifier = SKIN_TONES[tone - 1]
    val plain = withoutTones(item.emoji)
    return item.variants.firstOrNull { version ->
        modifier in version &&
            SKIN_TONES.none { it != modifier && it in version } &&
            withoutTones(version) == plain
    }
}

/** Emoji as the phone's emoji font draws them (no EmojiCompat replacement). */
private val EMOJI_STYLE = TextStyle(fontSize = 28.sp, platformStyle = systemEmojiStyle)

/**
 * Every emoji by category, with Recent first and a row of category icons to jump between them.
 * Tap to pick; long-press one with a dot for its other versions (the choice is remembered).
 */
@Composable
fun EmojiGrid(
    onPick: (String) -> Unit,
    modifier: Modifier = Modifier,
    /** The search, when someone else shows the box (the composer's panel); `null`: a box of its own. */
    query: String? = null,
    /** The row of category icons (left out while the composer's search has the keyboard up). */
    showSections: Boolean = true,
) {
    var ownQuery by rememberSaveable { mutableStateOf("") }
    val search = (query ?: ownQuery).trim().lowercase()
    val categories by produceState(EmojiData.loaded) { value = EmojiData.load() }
    val prefsStore = LocalApp.current.preferences("emoji")
    val prefs = remember { EmojiPrefs(prefsStore) }
    // Taken when the grid opens, so it doesn't reshuffle while picking.
    val shownRecent = remember { prefs.recent() }
    val tone = remember { prefs.skinTone() }
    // Versions chosen in this session (the rest come from prefs, read once).
    val chosen = remember { mutableStateMapOf<String, String>() }
    val saved = remember { prefs.variants() }
    val grid = rememberLazyGridState()
    val scope = rememberCoroutineScope()
    val pick = { emoji: String ->
        prefs.used(emoji)
        onPick(emoji)
    }
    val list = categories
    if (list == null) {
        Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        return
    }
    // Every version of every emoji, to its emoji (for Recent).
    val byVersion = EmojiData.byVersion
    val versionsLabel = stringResource(Res.string.emoji_skin_tones)
    // The names searched by come from ICU, a little slow the first time: look them up early, off
    // the main thread.
    LaunchedEffect(list) {
        withContext(Dispatchers.Default) { list.forEach { category -> category.emojis.forEach { it.name } } }
    }
    // The search runs off the main thread; the last results stay until the new ones are ready.
    val found by produceState<List<EmojiItem>?>(null, list, search) {
        value = if (search.isEmpty()) {
            null
        } else {
            val terms = searchTerms(search)
            withContext(Dispatchers.Default) {
                list.asSequence().flatMap { it.emojis }.filter { it.matches(terms) }.take(MAX_RESULTS).toList()
            }
        }
    }
    // The default-tone version of each emoji, worked out once.
    val tonedOf = remember(list, tone) { HashMap<EmojiItem, String>() }
    // Where each section starts in the grid (its title), for the icons.
    val sections = remember(list, shownRecent) {
        var index = 0
        buildList {
            if (shownRecent.isNotEmpty()) {
                add(Triple(Res.drawable.ic_emoji_cat_recent, Res.string.emoji_category_recent, index))
                index += 1 + shownRecent.size
            }
            list.forEach { category ->
                add(Triple(category.icon, category.name, index))
                index += 1 + category.emojis.size
            }
        }
    }
    val current by remember(sections) {
        derivedStateOf { sections.indexOfLast { it.third <= grid.firstVisibleItemIndex }.coerceAtLeast(0) }
    }
    val colors = MaterialTheme.colorScheme
    val shownOf = { item: EmojiItem ->
        chosen[item.emoji] ?: saved[item.emoji] ?: tonedOf.getOrPut(item) { toned(item, tone) ?: item.emoji }
    }
    Column(modifier) {
        if (query == null) {
            EmojiSearchField(
                ownQuery,
                { ownQuery = it },
                onSubmit = { found?.firstOrNull()?.let { pick(shownOf(it)) } },
            )
        }
        if (search.isNotEmpty()) {
            // Search results instead of the categories.
            val results = found.orEmpty()
            if (found?.isEmpty() == true) {
                Text(
                    stringResource(Res.string.emoji_search_none),
                    color = colors.onSurfaceVariant,
                    modifier = Modifier.padding(16.dp),
                )
            }
            LazyVerticalGrid(
                columns = GridCells.Adaptive(44.dp),
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                modifier = Modifier.weight(1f).arrowKeysMoveFocus(),
            ) {
                itemsIndexed(results, key = { i, _ -> "s$i" }, contentType = { _, _ -> "emoji" }) { _, item ->
                    EmojiCell(
                        shownOf(item),
                        item.variants,
                        onPick = pick,
                        onVariant = { version ->
                            chosen[item.emoji] = version
                            prefs.setVariant(item.emoji, version)
                            pick(version)
                        },
                        versions = versionsLabel,
                    )
                }
            }
            return@Column
        }
        if (showSections) Row(horizontalArrangement = Arrangement.SpaceEvenly, modifier = Modifier.fillMaxWidth()) {
            sections.forEachIndexed { i, (icon, name, start) ->
                IconButton(onClick = { scope.launch { grid.scrollToItem(start) } }, modifier = Modifier.size(40.dp)) {
                    Icon(
                        painterResource(icon),
                        contentDescription = stringResource(name),
                        tint = if (i == current) colors.primary else colors.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
        if (showSections) HorizontalDivider()
        LazyVerticalGrid(
            columns = GridCells.Adaptive(44.dp),
            state = grid,
            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
            modifier = Modifier.weight(1f).arrowKeysMoveFocus(),
        ) {
            fun title(key: String, name: StringResource) = item(key = key, span = { GridItemSpan(maxLineSpan) }, contentType = "title") {
                Text(
                    stringResource(name),
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.onSurfaceVariant,
                    modifier = Modifier.padding(start = 6.dp, top = 10.dp, bottom = 4.dp),
                )
            }
            if (shownRecent.isNotEmpty()) {
                title("recent", Res.string.emoji_category_recent)
                itemsIndexed(shownRecent, key = { i, _ -> "r$i" }, contentType = { _, _ -> "emoji" }) { _, emoji ->
                    // Its other versions too (long-press), found through any of its versions.
                    val item = byVersion[emoji]
                    EmojiCell(
                        emoji,
                        item?.variants.orEmpty(),
                        onPick = pick,
                        onVariant = { version ->
                            if (item != null) {
                                chosen[item.emoji] = version
                                prefs.setVariant(item.emoji, version)
                            }
                            pick(version)
                        },
                        versions = versionsLabel,
                    )
                }
            }
            list.forEachIndexed { c, category ->
                title("c$c", category.name)
                itemsIndexed(category.emojis, key = { i, _ -> "c$c-$i" }, contentType = { _, _ -> "emoji" }) { _, item ->
                    EmojiCell(
                        shownOf(item),
                        item.variants,
                        onPick = pick,
                        onVariant = { version ->
                            chosen[item.emoji] = version
                            prefs.setVariant(item.emoji, version)
                            pick(version)
                        },
                        versions = versionsLabel,
                    )
                }
            }
        }
    }
}

/** One emoji; long-press shows its other versions above it. */
@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
private fun EmojiCell(
    emoji: String,
    variants: List<String>,
    onPick: (String) -> Unit,
    onVariant: (String) -> Unit,
    /** "Other versions" (read once for the grid, not per cell). */
    versions: String,
) {
    var choosing by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val desktop = LocalApp.current.platform.mouseAndKeyboard
    val touch = LocalApp.current.platform.touch
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .aspectRatio(1f)
            .clip(CircleShape)
            // Right-click: the skin tones, as a long press does.
            .onSecondaryClick(if (variants.isNotEmpty()) ({ choosing = true }) else null)
            .combinedClickable(
                onClick = { onPick(emoji) },
                onLongClick = if (!desktop && variants.isNotEmpty()) {
                    { choosing = true }
                } else {
                    null
                },
                onLongClickLabel = if (touch && variants.isNotEmpty()) versions else null,
            )
            .semantics { contentDescription = emoji },
    ) {
        Text(emoji, style = EMOJI_STYLE, maxLines = 1)
        if (desktop && variants.isNotEmpty()) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.align(Alignment.BottomEnd).padding(2.dp).size(16.dp)
                    .background(colors.surfaceContainerHighest, CircleShape)
                    .clickable(onClickLabel = versions) { choosing = true },
            ) {
                Icon(Icons.Default.KeyboardArrowDown, contentDescription = versions, modifier = Modifier.size(14.dp))
            }
        } else if (variants.isNotEmpty()) {
            // Like Gboard: a corner mark for emoji with more versions.
            Box(
                Modifier
                    .align(Alignment.BottomEnd)
                    .padding(5.dp)
                    .size(4.dp)
                    .background(colors.outline, CircleShape),
            )
        }
        if (choosing) {
            Popup(
                popupPositionProvider = AboveAnchor,
                onDismissRequest = { choosing = false },
                properties = PopupProperties(focusable = true),
            ) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = colors.surfaceContainerHighest,
                    shadowElevation = 6.dp,
                    tonalElevation = 3.dp,
                ) {
                    FlowRow(
                        maxItemsInEachRow = 6,
                        modifier = Modifier.padding(6.dp),
                    ) {
                        variants.forEach { version ->
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .size(48.dp)
                                    .clip(CircleShape)
                                    .combinedClickable(onClick = {
                                        choosing = false
                                        onVariant(version)
                                    }),
                            ) {
                                Text(version, style = EMOJI_STYLE, maxLines = 1)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Puts a popup centred above its anchor (below it if there's no room above). */
private object AboveAnchor : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val x = (anchorBounds.center.x - popupContentSize.width / 2)
            .coerceIn(0, (windowSize.width - popupContentSize.width).coerceAtLeast(0))
        val above = anchorBounds.top - popupContentSize.height
        return IntOffset(x, if (above >= 0) above else anchorBounds.bottom)
    }
}
