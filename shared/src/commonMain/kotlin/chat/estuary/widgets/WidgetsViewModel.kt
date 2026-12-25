package chat.estuary.widgets

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import chat.estuary.core.ChatRef
import chat.estuary.core.CoreException
import chat.estuary.core.CoreHolder
import chat.estuary.core.EstuaryCore
import chat.estuary.core.IntegrationPolicy
import chat.estuary.core.NetworkKind
import chat.estuary.core.RoomWidget
import chat.estuary.core.WidgetClient
import chat.estuary.core.WidgetKind
import chat.estuary.core.WidgetListener
import chat.estuary.core.WidgetSession
import chat.estuary.core.WidgetsListener
import chat.estuary.core.userMessage
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** A room's widgets: now, then after every change. */
fun EstuaryCore.widgetsFlow(chat: ChatRef): Flow<List<RoomWidget>> = callbackFlow {
    val handle = matrixWatchWidgets(chat, object : WidgetsListener {
        override fun onWidgets(widgets: List<RoomWidget>) {
            trySend(widgets)
        }
    })
    awaitClose { handle.cancel(); handle.close() }
}.conflate()

/** The widget open in a chat, and where it's shown. */
data class OpenWidget(
    val widget: RoomWidget,
    val mode: WidgetMode,
    /** Where Back from full screen goes. */
    val returnMode: WidgetMode,
    /** `null` while it starts. */
    val page: WidgetPage? = null,
    /** Its address with the placeholders filled in (Open in browser). */
    val url: String? = null,
    val error: String? = null,
    /** Its site refuses to be shown inside other pages: offered in the browser instead. */
    val refused: Boolean = false,
    /** Pinned, it's in the chat's top bar's place too, for more room. */
    val coversTopBar: Boolean = false,
)

/** How a button of a widget's dialog looks (the widget API's kinds). */
enum class DialogButtonKind { Primary, Secondary, Warning, Danger, Link }

/** A button of a widget's dialog: pressing it tells the dialog's page. */
data class DialogButton(val id: String, val label: String, val kind: DialogButtonKind, val enabled: Boolean)

/**
 * A page the open widget shows in a dialog over the chat (a modal widget: Neochoice's poll
 * form). It runs as a widget of its own ([widget], `modal_<opener's id>`, as in Element),
 * asking its questions as any does; [title] and [buttons] are the opener's.
 */
data class OpenDialog(
    val widget: RoomWidget,
    val title: String?,
    val buttons: List<DialogButton>,
    /** `null` while it starts. */
    val page: WidgetPage? = null,
    val error: String? = null,
)

/** The widget API's button that only closes the dialog. */
internal const val DIALOG_CLOSE_BUTTON = "m.close"

/** What the opener is told when the user closes the dialog. */
internal const val DIALOG_EXITED = """{"m.exited":true}"""

/** At most this many buttons, as Element shows. */
private const val MAX_DIALOG_BUTTONS = 3

/** The dialog [opener] asks for in its request's data ([definition], JSON); `null` if it isn't one. */
internal fun parseDialog(opener: RoomWidget, definition: String): OpenDialog? {
    val json = runCatching { Json.parseToJsonElement(definition).jsonObject }.getOrNull() ?: return null
    val url = json["url"]?.jsonPrimitive?.contentOrNull?.trim()
        ?.takeIf { it.startsWith("https://") || it.startsWith("http://") } ?: return null
    val title = json["name"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    val buttons = (json["buttons"] as? JsonArray).orEmpty().mapNotNull { element ->
        val button = element as? JsonObject ?: return@mapNotNull null
        val id = button["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
        val label = button["label"]?.jsonPrimitive?.contentOrNull ?: id
        val kind = when (button["kind"]?.jsonPrimitive?.contentOrNull) {
            "m.primary" -> DialogButtonKind.Primary
            "m.danger" -> DialogButtonKind.Danger
            "m.warning" -> DialogButtonKind.Warning
            "m.link" -> DialogButtonKind.Link
            else -> DialogButtonKind.Secondary
        }
        DialogButton(id, label, kind, enabled = button["disabled"]?.jsonPrimitive?.booleanOrNull != true)
    }.take(MAX_DIALOG_BUTTONS)
    val widget = RoomWidget(
        id = "modal_${opener.id}",
        name = title,
        kind = WidgetKind.CUSTOM,
        widgetType = "m.custom",
        url = url,
        senderId = opener.senderId,
        externalUrl = null,
        integrationManager = null,
    )
    return OpenDialog(widget, title, buttons)
}

/** Something a widget (or opening one) needs the user to answer. */
sealed interface WidgetPrompt {
    val widget: RoomWidget

    /** First time: open it at all? */
    data class Consent(override val widget: RoomWidget) : WidgetPrompt

    /**
     * It asks for these capabilities (those that need asking); [more]: while running, on top of
     * those it has (it starts again with them if they're allowed).
     */
    data class Capabilities(override val widget: RoomWidget, val requested: List<CapabilityInfo>, val more: Boolean = false) : WidgetPrompt

    /** It asks to confirm who the user is (OpenID). */
    data class Identity(override val widget: RoomWidget) : WidgetPrompt

    /**
     * It's a widget of Element's integration manager [manager], which works only once the user is
     * signed in there (with their Matrix ID), accepting its [policies].
     */
    data class Integration(override val widget: RoomWidget, val manager: String, val policies: List<IntegrationPolicy>) : WidgetPrompt
}

/** A request from elsewhere (chat info) to the chat's screen: open a widget, or show the chip again. */
data class WidgetRequest(val chat: ChatRef, val widgetId: String?)

/** Requests for the chat screen, taken by it when it shows ([WidgetsViewModel.take]). */
val widgetRequests = MutableStateFlow<WidgetRequest?>(null)

/**
 * One chat's Matrix room widgets: the list, the chip above the messages, the one
 * open and its place, and the questions it asks. Kept while the chat is in the back stack, so the
 * open widget survives a trip to the chat's info.
 */
class WidgetsViewModel(
    private val holder: CoreHolder,
    val chat: ChatRef,
    val prefs: WidgetPrefs,
) : ViewModel() {

    private val _widgets = MutableStateFlow<List<RoomWidget>>(emptyList())

    /** The widgets the app lists (not Element Call's). */
    val widgets: StateFlow<List<RoomWidget>> = _widgets.asStateFlow()

    private val _chipShown = MutableStateFlow(false)
    val chipShown: StateFlow<Boolean> = _chipShown.asStateFlow()

    private val _open = MutableStateFlow<OpenWidget?>(null)
    val open: StateFlow<OpenWidget?> = _open.asStateFlow()

    private val _prompt = MutableStateFlow<WidgetPrompt?>(null)

    /** Capabilities allowed while a widget ran (asked for midway) and not remembered: by widget id. */
    private val sessionGrants = mutableMapOf<String, List<String>>()
    val prompt: StateFlow<WidgetPrompt?> = _prompt.asStateFlow()

    private val _dataTypes = MutableStateFlow<Set<String>>(emptySet())

    /** The types of messages the room's widgets may read or send, by the user's leave. */
    val dataTypes: StateFlow<Set<String>> = _dataTypes.asStateFlow()

    private fun typesIn(capabilities: Collection<String>): Set<String> =
        capabilities.map(::describeCapability)
            .filter { it.action == CapabilityAction.ReadEvents || it.action == CapabilityAction.SendEvents }
            .mapNotNull { it.eventType }
            .toSet()

    private val _canManage = MutableStateFlow(false)

    /** Whether the user may add and remove the room's widgets (its power levels). */
    val canManage: StateFlow<Boolean> = _canManage.asStateFlow()

    private var running: Running? = null

    private val _dialog = MutableStateFlow<OpenDialog?>(null)

    /** The open widget's dialog, while it shows one. */
    val dialog: StateFlow<OpenDialog?> = _dialog.asStateFlow()

    private var dialogRun: Running? = null

    /** The run of the widget [widgetId]: the open one or its dialog's. */
    private fun runFor(widgetId: String): Running? = listOfNotNull(running, dialogRun).firstOrNull { it.widget.id == widgetId }

    init {
        if (chat.network == NetworkKind.MATRIX) {
            viewModelScope.launch {
                _canManage.value = try {
                    holder.get().matrixCanManageWidgets(chat)
                } catch (_: CoreException) {
                    false
                }
            }
            viewModelScope.launch {
                try {
                    holder.get().widgetsFlow(chat).collect { all ->
                        val listed = all.filter { it.kind != WidgetKind.CALL }
                        _widgets.value = listed
                        _dataTypes.value = typesIn(listed.flatMap { prefs.granted(chat, it) + sessionGrants[it.id].orEmpty() })
                        _chipShown.value = listed.isNotEmpty() && prefs.chipShown(chat, listed)
                        val open = _open.value
                        if (open != null) {
                            val now = listed.firstOrNull { it.id == open.widget.id }
                            // Removed from the room, or moved to another address: closed.
                            if (now == null || now.url != open.widget.url) close()
                        }
                    }
                } catch (_: CoreException) {
                    // Not a room the core has (yet): no widgets.
                }
            }
        }
    }

    /**
     * Opens [widget] in its last place (Jitsi meetings outside, through [openExternal]); asks
     * first the first time.
     */
    fun request(widget: RoomWidget, client: WidgetClient, openLink: (String) -> Unit, openExternal: (String) -> Unit) {
        when (widget.kind) {
            WidgetKind.JITSI -> widget.externalUrl?.let(openExternal)
            WidgetKind.CALL -> Unit
            WidgetKind.CUSTOM -> {
                if (_open.value?.widget?.id == widget.id) return
                if (prefs.trusted(chat, widget)) {
                    start(widget, client, openLink)
                } else {
                    pendingStart = { start(widget, client, openLink) }
                    _prompt.value = WidgetPrompt.Consent(widget)
                }
            }
        }
    }

    private var pendingStart: (() -> Unit)? = null

    fun answerConsent(open: Boolean) {
        val prompt = _prompt.value as? WidgetPrompt.Consent ?: return
        _prompt.value = null
        val start = pendingStart
        pendingStart = null
        if (open) {
            prefs.trust(chat, prompt.widget)
            start?.invoke()
        }
    }

    private fun start(widget: RoomWidget, client: WidgetClient, openLink: (String) -> Unit) {
        close()
        val mode = prefs.mode(chat, widget.id)
        _open.value = OpenWidget(
            widget,
            mode,
            returnMode = if (mode == WidgetMode.Full) WidgetMode.Sheet else mode,
            coversTopBar = prefs.coversTopBar(chat, widget.id),
        )
        val run = Running(widget, client, openLink) { now, listener -> holder.get().matrixOpenWidget(chat, widget.id, now, listener) }
        running = run
        run.job = viewModelScope.launch {
            try {
                widget.integrationManager?.let { manager -> signInAt(run, widget, manager) }
                val session = run.openSession(run.client, run.listener)
                if (running !== run) {
                    session.close()
                    return@launch
                }
                run.bridge.attach(session)
                run.session.complete(session)
                val url = session.url()
                // The page starts at once, the check whether the site lets itself be shown in a
                // frame alongside (a request to it): one that won't would only show the web view's
                // error page, so the page then gives way to the card offering the browser.
                val framing = framingAllowed[url]
                if (framing == false) return@launch refuse(run, url)
                showPage(run, url)
                if (framing == null) {
                    val allowed = session.framingAllowed()
                    framingAllowed[url] = allowed
                    if (!allowed) refuse(run, url)
                }
            } catch (e: CoreException) {
                _open.update { it?.copy(error = e.userMessage()) }
            }
        }
    }

    /**
     * Signs in at Element's integration manager for its widget, once the user agreed (asked once
     * per account, and again when its policies change). Declined, the widget opens without.
     */
    private suspend fun signInAt(run: Running, widget: RoomWidget, manager: String) {
        val core = holder.get()
        if (core.matrixIntegrationSignedIn(chat, manager)) return
        val policies = runCatching { core.matrixIntegrationPolicies(chat, manager) }.getOrDefault(emptyList())
        val accepted = prefs.integrationAccepted(chat, manager)
        val agreed = (accepted != null && policies.all { it.url in accepted }) || run.askIntegration(widget, manager, policies)
        if (!agreed) return
        prefs.acceptIntegration(chat, manager, policies.map { it.url })
        core.matrixIntegrationSignIn(chat, manager, policies.map { it.url })
    }

    fun answerIntegration(allowed: Boolean) {
        val prompt = _prompt.value as? WidgetPrompt.Integration ?: return
        _prompt.value = null
        running?.takeIf { it.widget.id == prompt.widget.id }?.integrationAnswer?.complete(allowed)
    }

    /** What sites said about being shown in a frame, by address (asked once a session). */
    private val framingAllowed = mutableMapOf<String, Boolean>()

    private fun refuse(run: Running, url: String) {
        if (running !== run) return
        run.page?.close()
        run.page = null
        _open.update { it?.takeIf { open -> open.widget.id == run.widget.id }?.copy(page = null, url = url, refused = true) }
    }

    private fun showPage(run: Running, url: String) {
        if (running !== run || run.page != null) return
        val page = createWidgetPage(url, run.bridge, run.openLink)
        run.page = page
        _open.update { it?.takeIf { open -> open.widget.id == run.widget.id }?.copy(page = page, url = url, refused = false) }
    }

    /** Shows the open widget's page although its site refuses frames (it may be wrong). */
    fun showAnyway() {
        val run = running ?: return
        val open = _open.value ?: return
        val url = open.url ?: return
        if (open.refused) showPage(run, url)
    }

    /** Moves the open widget to [mode], remembered for it. */
    fun setMode(mode: WidgetMode) {
        val open = _open.value ?: return
        if (open.mode == mode) return
        prefs.setMode(chat, open.widget.id, mode)
        _open.value = open.copy(
            mode = mode,
            returnMode = if (mode == WidgetMode.Full) open.mode else open.returnMode,
        )
    }

    /** Pinned: over the chat's top bar too, or under it; remembered for the widget. */
    fun setCoversTopBar(covers: Boolean) {
        val open = _open.value ?: return
        prefs.setCoversTopBar(chat, open.widget.id, covers)
        _open.value = open.copy(coversTopBar = covers)
    }

    /** Back from full screen: to where it was before. */
    fun leaveFull() {
        val open = _open.value ?: return
        if (open.mode == WidgetMode.Full) setMode(open.returnMode)
    }

    /** Starts the open widget again from its address. */
    fun reload() {
        val run = running ?: return
        start(run.widget, run.client, run.openLink)
    }

    /** The app looks as [client] says now: the open widget and its dialog are told, if it's news to them. */
    fun themeChanged(client: WidgetClient) = listOfNotNull(running, dialogRun).forEach { it.themeChanged(client) }

    fun close() {
        closeDialog(null)
        val run = running
        running = null
        run?.dispose()
        _open.value = null
        _prompt.update { if (it is WidgetPrompt.Consent) it else null }
    }

    /** Opens the dialog [opener] asks for ([WidgetListener.onOpenModal]): one at a time. */
    private fun openDialog(opener: Running, definition: String) {
        // Element too ignores another while one is open.
        if (running !== opener || dialogRun != null) return
        val dialog = parseDialog(opener.widget, definition) ?: return
        val run = Running(dialog.widget, opener.client, opener.openLink) { now, listener ->
            holder.get().matrixOpenModalWidget(chat, opener.widget.id, definition, now, listener)
        }
        dialogRun = run
        _dialog.value = dialog
        run.job = viewModelScope.launch {
            try {
                val session = run.openSession(run.client, run.listener)
                if (dialogRun !== run) {
                    session.close()
                    return@launch
                }
                run.bridge.attach(session)
                run.session.complete(session)
                val page = createWidgetPage(session.url(), run.bridge, run.openLink, inDialog = true)
                run.page = page
                _dialog.update { it?.takeIf { open -> open.widget.id == dialog.widget.id }?.copy(page = page) }
            } catch (e: CoreException) {
                _dialog.update { it?.copy(error = e.userMessage()) }
            }
        }
    }

    /**
     * Closes the dialog; [data] (JSON) goes to the widget that opened it (`null`: nothing, as
     * it's closing too or started over).
     */
    private fun closeDialog(data: String?) {
        val run = dialogRun ?: return
        dialogRun = null
        run.dispose()
        _dialog.value = null
        _prompt.update { if (it?.widget?.id == run.widget.id) null else it }
        val opener = running ?: return
        if (data == null) return
        viewModelScope.launch {
            val session = runCatching { opener.session.await() }.getOrNull() ?: return@launch
            if (running === opener) session.modalClosed(data)
        }
    }

    /** The user closed the dialog (its close button, Back, a tap beside it). */
    fun dismissDialog() = closeDialog(DIALOG_EXITED)

    /** The user pressed the dialog's button [id]. */
    fun pressDialogButton(id: String) {
        if (id == DIALOG_CLOSE_BUTTON) return dismissDialog()
        val run = dialogRun ?: return
        viewModelScope.launch {
            val session = runCatching { run.session.await() }.getOrNull() ?: return@launch
            if (dialogRun === run) session.buttonClicked(id)
        }
    }

    fun closeChip() {
        prefs.closeChip(chat, _widgets.value)
        _chipShown.value = false
    }

    fun showChip() {
        prefs.showChip(chat)
        _chipShown.value = _widgets.value.isNotEmpty()
    }

    /**
     * The user's answer to a capability request: [granted] of those asked; [remember] it unless
     * the question was just put away (then it's asked again next time).
     */
    fun answerCapabilities(granted: List<String>, remember: Boolean = true) {
        val prompt = _prompt.value as? WidgetPrompt.Capabilities ?: return
        _prompt.value = null
        val asked = prompt.requested.map { it.capability }
        _dataTypes.update { it + typesIn(granted) }
        if (remember) prefs.rememberGrant(chat, prompt.widget, asked, granted)
        val run = runFor(prompt.widget.id) ?: return
        if (prompt.more) {
            if (granted.isEmpty()) return
            sessionGrants[prompt.widget.id] = sessionGrants[prompt.widget.id].orEmpty() + granted
            // Given at once where the core can; else it starts again and gets them when it asks.
            viewModelScope.launch {
                val session = runCatching { run.session.await() }.getOrNull() ?: return@launch
                if (!run.isCurrent() || !session.grantMore(granted)) return@launch
                // A dialog's page starts over in place (a fresh session); the widget from its address.
                if (run === dialogRun) run.page?.reload() else reload()
            }
            return
        }
        run.grant(granted.filter { it in asked } + sessionGrants[prompt.widget.id].orEmpty() + run.silent)
    }

    fun answerIdentity(allowed: Boolean, remember: Boolean = true) {
        val prompt = _prompt.value as? WidgetPrompt.Identity ?: return
        _prompt.value = null
        if (remember) prefs.setIdentity(chat, prompt.widget, allowed)
        runFor(prompt.widget.id)?.answerIdentity(allowed)
    }

    /** Forgets what the open widget was allowed and starts it again (it asks again). */
    fun resetPermissions() {
        val run = running ?: return
        prefs.forgetPermissions(chat, run.widget.id)
        sessionGrants.remove(run.widget.id)
        reload()
    }

    /** Adds the page at [url] to the room; [done] gets why not, or `null` once added. */
    fun add(url: String, name: String, done: (String?) -> Unit) {
        viewModelScope.launch {
            try {
                holder.get().matrixAddWidget(chat, url, name)
                done(null)
            } catch (e: CoreException) {
                done(e.userMessage())
            }
        }
    }

    /** Takes a request from chat info meant for this chat. */
    fun take(request: WidgetRequest, client: WidgetClient, openLink: (String) -> Unit, openExternal: (String) -> Unit) {
        if (request.chat != chat) return
        widgetRequests.compareAndSet(request, null)
        val id = request.widgetId
        if (id == null) {
            showChip()
        } else {
            // The list may still be loading (the chat's screen just came back).
            viewModelScope.launch {
                withTimeoutOrNull(5_000) { _widgets.first { list -> list.any { it.id == id } } }
                    ?.firstOrNull { it.id == id }
                    ?.let { request(it, client, openLink, openExternal) }
            }
        }
    }

    override fun onCleared() {
        close()
    }

    /** One run of a widget (or its dialog's page): its core session, page and bridge. */
    private inner class Running(
        val widget: RoomWidget,
        client: WidgetClient,
        val openLink: (String) -> Unit,
        /** Starts a core session for it. */
        val openSession: suspend (WidgetClient, WidgetListener) -> WidgetSession,
    ) {
        var job: Job? = null

        /** What it's told about the app: as it is now, for when it starts again. */
        var client: WidgetClient = client
            private set

        /** How the app looked when its page got its address. */
        private val opened = client

        fun themeChanged(now: WidgetClient) {
            if (now.looksLike(client)) return
            client = now
            viewModelScope.launch { runCatchingSession { it.themeChanged(now.theme, now.colors) } }
        }

        private fun WidgetClient.looksLike(other: WidgetClient) = theme == other.theme && colors == other.colors

        /** Whether it's still shown: the open widget or its dialog. */
        fun isCurrent() = running === this || dialogRun === this

        fun dispose() {
            job?.cancel()
            page?.close()
            bridge.detach()?.close()
            session.cancel()
        }

        @Volatile
        var session = CompletableDeferred<WidgetSession>()
        val bridge = Bridge { viewModelScope.launch { restart() } }
        var page: WidgetPage? = null

        /** A fresh core session for the same page: the widget started over ([WidgetBridge.restarted]). */
        private fun restart() {
            if (!isCurrent() || page == null) return
            // Its dialog was the old session's.
            if (running === this) closeDialog(null)
            bridge.detach()?.close()
            session.cancel()
            val next = CompletableDeferred<WidgetSession>()
            session = next
            // What the old session asked is no longer asked.
            _prompt.update { if (it != null && it !is WidgetPrompt.Consent && it.widget.id == widget.id) null else it }
            job?.cancel()
            job = viewModelScope.launch {
                try {
                    val fresh = openSession(client, listener)
                    if (!isCurrent() || session !== next) {
                        fresh.close()
                        return@launch
                    }
                    bridge.attach(fresh)
                    next.complete(fresh)
                    // The page kept its address, and with it the looks from back then.
                    if (!client.looksLike(opened)) fresh.themeChanged(client.theme, client.colors)
                } catch (e: CoreException) {
                    if (dialogRun === this@Running) {
                        _dialog.update { it?.copy(error = e.userMessage()) }
                    } else {
                        _open.update { it?.copy(error = e.userMessage()) }
                    }
                }
            }
        }

        /** The user's answer to signing in at Element's integration manager, while asked. */
        var integrationAnswer: CompletableDeferred<Boolean>? = null

        suspend fun askIntegration(widget: RoomWidget, manager: String, policies: List<IntegrationPolicy>): Boolean {
            val answer = CompletableDeferred<Boolean>()
            integrationAnswer = answer
            _prompt.value = WidgetPrompt.Integration(widget, manager, policies)
            return answer.await()
        }

        /** Capabilities granted without asking, from the last request. */
        @Volatile
        var silent: List<String> = emptyList()

        fun grant(capabilities: List<String>) {
            viewModelScope.launch { runCatchingSession { it.grant(capabilities) } }
        }

        fun answerIdentity(allowed: Boolean) {
            viewModelScope.launch { runCatchingSession { it.answerIdentity(allowed) } }
        }

        private suspend fun runCatchingSession(action: (WidgetSession) -> Unit) {
            val session = runCatching { session.await() }.getOrNull() ?: return
            if (isCurrent()) action(session)
        }

        val listener = object : WidgetListener {
            override fun onMessage(message: String) {
                val _ = bridge.messages.trySend(message)
            }

            override fun onCapabilities(requested: List<String>) {
                silent = requested.filter { it == REQUIRES_CLIENT }
                val askable = requested.filter { it != REQUIRES_CLIENT }
                // Allowed while it ran before (asked for midway), not asked for again at the start.
                val extra = sessionGrants[widget.id].orEmpty()
                val remembered = if (askable.isEmpty()) emptyList() else prefs.rememberedGrant(chat, widget, askable)
                if (remembered != null) {
                    grant(remembered + extra + silent)
                } else {
                    _prompt.value = WidgetPrompt.Capabilities(widget, askable.map(::describeCapability))
                }
            }

            override fun onMoreCapabilities(requested: List<String>) {
                val has = prefs.granted(chat, widget) + sessionGrants[widget.id].orEmpty()
                val askable = requested.filter { it != REQUIRES_CLIENT && it !in has }
                if (askable.isEmpty()) return
                _prompt.value = WidgetPrompt.Capabilities(widget, askable.map(::describeCapability), more = true)
            }

            override fun onIdentity() {
                when (val known = prefs.identity(chat, widget)) {
                    null -> _prompt.value = WidgetPrompt.Identity(widget)
                    else -> answerIdentity(known)
                }
            }

            override fun onOpenModal(definition: String) {
                viewModelScope.launch { openDialog(this@Running, definition) }
            }

            override fun onModalButton(button: String, enabled: Boolean) {
                viewModelScope.launch {
                    if (dialogRun !== this@Running) return@launch
                    _dialog.update { open ->
                        open?.copy(buttons = open.buttons.map { if (it.id == button) it.copy(enabled = enabled) else it })
                    }
                }
            }

            override fun onCloseModal(data: String) {
                viewModelScope.launch { if (dialogRun === this@Running) closeDialog(data) }
            }
        }
    }

    /**
     * Between the page and the core session. What the widget sends while there's no session (a new
     * one is on its way after a restart) waits for it.
     */
    private class Bridge(private val onRestart: () -> Unit) : WidgetBridge {
        val messages = Channel<String>(Channel.UNLIMITED)
        private val lock = Any()
        private var session: WidgetSession? = null
        private val waiting = ArrayDeque<String>()

        fun attach(fresh: WidgetSession) = synchronized(lock) {
            session = fresh
            while (waiting.isNotEmpty()) fresh.post(waiting.removeFirst())
        }

        /** Takes the session away, for the caller to close. */
        fun detach(): WidgetSession? = synchronized(lock) { session.also { session = null } }

        override fun fromWidget(message: String) {
            synchronized(lock) {
                val current = session
                if (current != null) {
                    current.post(message)
                } else if (waiting.size < MAX_WAITING) {
                    waiting.addLast(message)
                }
            }
        }

        override fun restarted() = onRestart()

        override val toWidget: Flow<String> = messages.receiveAsFlow()

        private companion object {
            const val MAX_WAITING = 1_000
        }
    }
}
