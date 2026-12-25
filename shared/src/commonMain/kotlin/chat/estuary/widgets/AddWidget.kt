package chat.estuary.widgets

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.graphics.vector.group
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.estuary.app.LocalApp
import chat.estuary.core.CoreException
import chat.estuary.core.GalleryGroup
import chat.estuary.core.GalleryWidget
import chat.estuary.core.userMessage
import chat.estuary.resources.*
import chat.estuary.ui.common.AppPopup
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource

/** What the "Add widget" pop-up shows. */
private sealed interface AddPage {
    /** The widgets of Estuary's site to pick from. */
    data object Gallery : AddPage

    /** What one of them is, before it's added. */
    data class About(val widget: GalleryWidget) : AddPage

    /** Any web page, by its address. */
    data object ByAddress : AddPage
}

/**
 * Adding a widget to the room: one of those Estuary's site offers (asked for as this opens), or
 * any web page by its address. [onAdd] adds it and calls back with what went wrong, if anything.
 */
@Composable
fun AddWidgetSheet(onDismiss: () -> Unit, onAdd: (url: String, name: String, done: (String?) -> Unit) -> Unit) {
    val app = LocalApp.current
    var page by remember { mutableStateOf<AddPage>(AddPage.Gallery) }
    var groups by remember { mutableStateOf<List<GalleryGroup>?>(null) }
    var unavailable by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(attempt) {
        try {
            groups = app.core.get().widgetGallery()
        } catch (e: CoreException) {
            unavailable = e.userMessage()
        }
    }
    var search by remember { mutableStateOf("") }
    // Where the list was, for coming back to it from a widget.
    val gridState = rememberLazyGridState()
    AppPopup(onDismissRequest = onDismiss) {
        when (val shown = page) {
            AddPage.Gallery -> Gallery(
                groups = groups,
                unavailable = unavailable,
                onRetry = {
                    unavailable = null
                    attempt++
                },
                search = search,
                onSearch = { search = it },
                gridState = gridState,
                onPick = { page = AddPage.About(it) },
                onByAddress = { page = AddPage.ByAddress },
            )
            is AddPage.About -> AboutWidget(shown.widget, onBack = { page = AddPage.Gallery }, onDismiss = onDismiss, onAdd = onAdd)
            AddPage.ByAddress -> ByAddress(onBack = { page = AddPage.Gallery }, onDismiss = onDismiss, onAdd = onAdd)
        }
    }
}

@Composable
private fun ColumnScope.Gallery(
    groups: List<GalleryGroup>?,
    unavailable: String?,
    onRetry: () -> Unit,
    search: String,
    onSearch: (String) -> Unit,
    gridState: androidx.compose.foundation.lazy.grid.LazyGridState,
    onPick: (GalleryWidget) -> Unit,
    onByAddress: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Text(
        stringResource(Res.string.widget_add),
        style = MaterialTheme.typography.titleLarge,
        modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
    )
    if (groups.orEmpty().sumOf { it.widgets.size } > SEARCH_FROM) {
        OutlinedTextField(
            value = search,
            onValueChange = onSearch,
            placeholder = { Text(stringResource(Res.string.widget_gallery_search)) },
            leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp).padding(bottom = 8.dp),
        )
    }
    val found = remember(groups, search) { groups.orEmpty().matching(search) }
    when {
        unavailable != null -> Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 16.dp),
        ) {
            Text(
                stringResource(Res.string.widget_gallery_failed, unavailable),
                color = colors.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            TextButton(onClick = onRetry) { Text(stringResource(Res.string.widget_retry)) }
        }
        groups == null -> Box(Modifier.fillMaxWidth().height(160.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        found.isEmpty() -> Text(
            stringResource(Res.string.widget_gallery_none),
            color = colors.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(24.dp),
        )
        else -> LazyVerticalGrid(
            columns = GridCells.Adaptive(minSize = 92.dp),
            state = gridState,
            contentPadding = PaddingValues(horizontal = 16.dp),
            modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
        ) {
            found.forEach { group ->
                item(span = { GridItemSpan(maxLineSpan) }, contentType = "title") {
                    Text(
                        group.title,
                        style = MaterialTheme.typography.labelLarge,
                        color = colors.primary,
                        modifier = Modifier.padding(start = 8.dp, top = 12.dp, bottom = 4.dp).semantics { heading() },
                    )
                }
                items(group.widgets, contentType = { "widget" }) { widget -> GalleryTile(widget) { onPick(widget) } }
            }
        }
    }
    HorizontalDivider(Modifier.padding(top = 8.dp))
    ListItem(
        leadingContent = { Icon(Icons.Default.Add, contentDescription = null) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.clickable(onClick = onByAddress).padding(horizontal = 8.dp),
    ) { Text(stringResource(Res.string.widget_add_by_address)) }
}

/** The widgets with every word of [search] in their title or description, in their groups. */
internal fun List<GalleryGroup>.matching(search: String): List<GalleryGroup> {
    val words = search.trim().split(' ').filter { it.isNotEmpty() }
    if (words.isEmpty()) return filter { it.widgets.isNotEmpty() }
    return mapNotNull { group ->
        val widgets = group.widgets.filter { widget ->
            words.all { widget.title.contains(it, ignoreCase = true) || widget.about.contains(it, ignoreCase = true) }
        }
        if (widgets.isEmpty()) null else group.copy(widgets = widgets)
    }
}

@Composable
private fun GalleryTile(widget: GalleryWidget, onClick: () -> Unit) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 8.dp),
    ) {
        GalleryIcon(widget, 48)
        Text(
            widget.title,
            style = MaterialTheme.typography.labelMedium,
            textAlign = TextAlign.Center,
            minLines = 2,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 6.dp),
        )
    }
}

@Composable
private fun GalleryIcon(widget: GalleryWidget, size: Int) {
    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.secondaryContainer,
        modifier = Modifier.size(size.dp),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(galleryPainter(widget.icon), contentDescription = null, modifier = Modifier.size((size / 2).dp))
        }
    }
}

@Composable
private fun galleryPainter(path: String?): Painter {
    val vector = remember(path) { path?.let(::siteIcon) }
    return if (vector != null) rememberVectorPainter(vector) else painterResource(Res.drawable.ic_extension)
}

/** An icon of the site's: SVG path data in Material Symbols' box (`0 -960 960 960`); `null` if it can't be read. */
internal fun siteIcon(path: String): ImageVector? = runCatching {
    val nodes = PathParser().parsePathString(path).toNodes()
    ImageVector.Builder(defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = SYMBOL_BOX, viewportHeight = SYMBOL_BOX)
        .group(translationY = SYMBOL_BOX) { addPath(nodes, fill = SolidColor(Color.Black)) }
        .build()
}.getOrNull()

/** What a widget is, trying it out, and adding it. */
@Composable
private fun ColumnScope.AboutWidget(
    widget: GalleryWidget,
    onBack: () -> Unit,
    onDismiss: () -> Unit,
    onAdd: (url: String, name: String, done: (String?) -> Unit) -> Unit,
) {
    val app = LocalApp.current
    val colors = MaterialTheme.colorScheme
    PageTitle(stringResource(Res.string.widget_add), onBack)
    Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(horizontal = 24.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 8.dp)) {
            GalleryIcon(widget, 64)
            Column(Modifier.weight(1f).padding(start = 16.dp)) {
                Text(widget.title, style = MaterialTheme.typography.headlineSmall)
                widget.players?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant) }
            }
        }
        Text(widget.about, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(vertical = 8.dp))
        Text(
            stringResource(Res.string.widget_gallery_note, widgetDomain(widget.address).orEmpty()),
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant,
        )
        widget.page?.let { page ->
            TextButton(onClick = { app.platform.openInBrowser(page) }, contentPadding = PaddingValues(vertical = 8.dp)) {
                Text(stringResource(Res.string.widget_gallery_try))
            }
        }
    }
    AddButtons(ready = true, onDismiss = onDismiss) { done -> onAdd(widget.address, widget.title, done) }
}

/** A web page to add to the room as a widget: its address and, if wanted, a name. */
@Composable
private fun ColumnScope.ByAddress(
    onBack: () -> Unit,
    onDismiss: () -> Unit,
    onAdd: (url: String, name: String, done: (String?) -> Unit) -> Unit,
) {
    var url by remember { mutableStateOf("https://") }
    var name by remember { mutableStateOf("") }
    val web = url.trim().let { (it.startsWith("https://") || it.startsWith("http://")) && widgetDomain(it) != null }
    PageTitle(stringResource(Res.string.widget_add_by_address), onBack)
    Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(horizontal = 24.dp)) {
        OutlinedTextField(
            value = url,
            onValueChange = { url = it },
            label = { Text(stringResource(Res.string.widget_add_address)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = name,
            onValueChange = { name = it },
            label = { Text(stringResource(Res.string.widget_add_name)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        )
        Text(
            stringResource(Res.string.widget_add_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
    AddButtons(ready = web, onDismiss = onDismiss) { done -> onAdd(url.trim(), name.trim(), done) }
}

@Composable
private fun PageTitle(title: String, onBack: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 12.dp)) {
        IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(Res.string.action_back)) }
        Text(title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(start = 4.dp))
    }
}

/** Cancel and Add, with what went wrong above them. */
@Composable
private fun AddButtons(ready: Boolean, onDismiss: () -> Unit, add: (done: (String?) -> Unit) -> Unit) {
    var busy by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    Column(Modifier.padding(horizontal = 24.dp).padding(top = 8.dp, bottom = 16.dp)) {
        failure?.let {
            Text(
                stringResource(Res.string.widget_add_failed, it),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onDismiss) { Text(stringResource(Res.string.action_cancel)) }
            Button(
                enabled = ready && !busy,
                onClick = {
                    busy = true
                    failure = null
                    add { error ->
                        busy = false
                        if (error == null) onDismiss() else failure = error
                    }
                },
            ) { Text(stringResource(Res.string.widget_add_button)) }
        }
    }
}

/** With more widgets than this, there's a search field. */
private const val SEARCH_FROM = 12
private const val SYMBOL_BOX = 960f
