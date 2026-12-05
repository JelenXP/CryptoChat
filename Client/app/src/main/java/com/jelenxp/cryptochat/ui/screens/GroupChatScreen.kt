package com.jelenxp.cryptochat.ui.screens

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.graphics.luminance
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.filled.NotificationsOff
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.Groups
import com.jelenxp.cryptochat.chat.MuteStore
import com.jelenxp.cryptochat.chat.DraftStore
import com.jelenxp.cryptochat.chat.GroupUnread
import com.jelenxp.cryptochat.ui.components.GroupMuteDialog
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Reply
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.AddPhotoAlternate
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.NavController
import com.jelenxp.cryptochat.R
import com.jelenxp.cryptochat.chat.ActiveChat
import com.jelenxp.cryptochat.chat.ChatMediaStore
import com.jelenxp.cryptochat.chat.ChatNotifications
import com.jelenxp.cryptochat.chat.GroupChatMessage
import com.jelenxp.cryptochat.chat.GroupChatRepository
import com.jelenxp.cryptochat.chat.GroupMediaStore
import com.jelenxp.cryptochat.chat.GroupMemberNames
import com.jelenxp.cryptochat.chat.GroupStore
import com.jelenxp.cryptochat.chat.GroupSync
import com.jelenxp.cryptochat.data.SettingsRepository
import com.jelenxp.cryptochat.ui.components.AboveAnchorPosition
import com.jelenxp.cryptochat.ui.components.ContactAvatar
import com.jelenxp.cryptochat.ui.components.IncognitoTextField
import com.jelenxp.cryptochat.ui.components.IncognitoTextFieldController
import com.jelenxp.cryptochat.ui.components.ReactionPicker
import com.jelenxp.cryptochat.ui.emoji.EmojiPickerSheet
import com.jelenxp.cryptochat.ui.theme.LocalDesign
import com.jelenxp.cryptochat.viewmodel.GroupsViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Jak daleko se musí bublina odtáhnout, aby se spustila odpověď (stejné jako 1:1). */
private const val GROUP_SWIPE_REPLY_THRESHOLD_PX = 180f

/**
 * Skupinová konverzace — záměrně STEJNÁ jako 1:1 [ChatScreen]: bubliny, oddělovače dnů,
 * reakce, odpovědi, VÝBĚROVÝ REŽIM (dlouhý stisk → výběr + plovoucí paleta reakcí + akční
 * lišta: odpovědět / upravit / kopírovat / smazat), úprava, mazání pro všechny i u sebe,
 * fullscreen fotka, hledání a skok na konec. Navíc jen jméno odesílatele nad příchozí
 * bublinou (LOKÁLNÍ jméno kontaktu má přednost) a systémové řádky „X se připojil". Příjem
 * obstarává služba; obrazovka jen přenačítá.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GroupChatScreen(groupId: String, navController: NavController, groupsViewModel: GroupsViewModel) {
    val ctx = LocalContext.current
    val groups by groupsViewModel.groups.collectAsState()
    val group = groups.find { it.groupId == groupId }

    if (group == null) {
        LaunchedEffect(groupId) { navController.popBackStack() }
        return
    }

    var messages by remember { mutableStateOf(emptyList<GroupChatMessage>()) }
    var names by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var loaded by remember { mutableStateOf(false) } // proti bliku „no messages yet" před 1. načtením
    // Klíč skupiny ve sdílených úložištích (koncept, ztlumení) - jako id kontaktu u 1:1.
    val chatKey = remember(groupId) { GroupUnread.chatKey(groupId) }
    // Koncept přežije odchod z konverzace i restart (jako 1:1): seed z paměťové cache,
    // async dorovnání a debounced ukládání níž.
    var input by remember { mutableStateOf(DraftStore.cachedDraft(chatKey) ?: "") }
    var userTouchedInput by remember { mutableStateOf(false) }
    var draftLoaded by remember { mutableStateOf(false) }
    // Ovladač vstupu pro SYNCHRONNÍ vyprázdnění po odeslání (jako 1:1) - async `input = ""`
    // jinak sežere prvních 1-2 písmena další zprávy.
    val composerController = remember { IncognitoTextFieldController() }
    var menuOpen by remember { mutableStateOf(false) }
    var attachMenu by remember { mutableStateOf(false) }
    var showLeaveDialog by remember { mutableStateOf(false) }
    var emojiPickerFor by remember { mutableStateOf<String?>(null) } // msgId s otevřeným plným emoji pickerem
    var replyTo by remember { mutableStateOf<GroupChatMessage?>(null) }
    var highlightedId by remember { mutableStateOf<String?>(null) } // krátce zvýrazněná po skoku z citace
    var selectedIds by remember { mutableStateOf<Set<String>>(emptySet()) } // výběrový režim (jako 1:1)
    var editing by remember { mutableStateOf<GroupChatMessage?>(null) }     // upravovaná zpráva
    var draftBeforeEdit by remember { mutableStateOf<String?>(null) }        // rozepsaný koncept před úpravou
    var searchMode by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var fullscreenImagePath by remember { mutableStateOf<String?>(null) }
    var pendingDelete by remember { mutableStateOf<List<GroupChatMessage>?>(null) }
    var deliveryInfoFor by remember { mutableStateOf<String?>(null) } // msgId zprávy s otevřeným info o doručení
    var stickToBottom by rememberSaveable { mutableStateOf(true) } // přežije rotaci/proces (jako 1:1)
    // Nepřečtené v okamžiku otevření → čára „Nové zprávy" (jako 1:1).
    var unreadAtOpen by remember { mutableStateOf(0) }
    // Čas poslední zprávy, kterou uživatel viděl u dna → počet nových pod skokem na konec.
    var seenUpTo by remember { mutableStateOf(Long.MAX_VALUE) }
    var mutedUntil by remember { mutableStateOf<Long?>(null) }
    var muteLevel by remember { mutableStateOf(MuteStore.Level.EXCEPT_MENTIONS) }
    var showMuteDialog by remember { mutableStateOf(false) }

    val messageFailed = stringResource(R.string.chat_message_failed)
    val imageFailed = stringResource(R.string.chat_image_failed)
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()

    LaunchedEffect(groupId) {
        val draft = withContext(Dispatchers.IO) { DraftStore(ctx).get(chatKey) }
        if (draft.isNotEmpty() && input.isEmpty() && !userTouchedInput) input = draft
        draftLoaded = true
        mutedUntil = withContext(Dispatchers.IO) { MuteStore.mutedUntil(ctx, chatKey) }
        muteLevel = withContext(Dispatchers.IO) { MuteStore.level(ctx, chatKey) }
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    val clipboard = LocalClipboardManager.current
    val density = LocalDensity.current
    val bottomTolerancePx = remember(density) { with(density) { 48.dp.roundToPx() } }

    // V hledání se seznam zúží na shody a zploští (bez oddělovačů dnů), jako 1:1.
    val visibleMessages = if (searchMode) GroupChatScreenLogic.filterMessages(messages, searchQuery) else messages
    val rows = remember(visibleMessages, searchMode, unreadAtOpen) {
        if (searchMode) visibleMessages.map { GroupChatRows.Row.Msg(it) } else GroupChatRows.build(visibleMessages, unreadAtOpen)
    }
    // Index pro dohledání citace + prořezání výběru/odpovědi/úpravy, když cíl zmizí (jako 1:1).
    val byMsgId = remember(messages) { GroupChatScreenLogic.msgIdIndex(messages) }
    LaunchedEffect(messages) {
        replyTo = GroupChatScreenLogic.survivingReply(messages, replyTo)
        selectedIds = GroupChatScreenLogic.survivingIds(messages, selectedIds)
        if (editing != null && !GroupChatScreenLogic.survivingEdit(messages, editing?.msgIdHex)) {
            input = draftBeforeEdit ?: ""; draftBeforeEdit = null; editing = null
        }
    }

    // Ukládej koncept debounced (400 ms), ne během úpravy (input pak nese text upravované zprávy).
    LaunchedEffect(input, draftLoaded) {
        if (!draftLoaded) return@LaunchedEffect
        delay(400)
        if (editing != null) return@LaunchedEffect
        withContext(Dispatchers.IO) { DraftStore(ctx).set(chatKey, input) }
    }
    // Časované ztlumení po vypršení zhasne indikátor (jako 1:1).
    LaunchedEffect(mutedUntil) {
        val until = mutedUntil ?: return@LaunchedEffect
        if (until == MuteStore.INDEFINITE) return@LaunchedEffect
        val remaining = until - System.currentTimeMillis()
        if (remaining > 0) {
            delay(remaining)
            withContext(Dispatchers.IO) { MuteStore.unmute(ctx, chatKey) }
            mutedUntil = null
        }
    }
    val muted = com.jelenxp.cryptochat.chat.isMutedAt(mutedUntil, System.currentTimeMillis())

    // Je seznam „u dna"? Řídí skok-na-konec i auto-sledování nových zpráv.
    val atBottom by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()
            ChatScreenLogic.isAtBottom(
                lastVisibleIndex = last?.index,
                lastVisibleItemEnd = (last?.offset ?: 0) + (last?.size ?: 0),
                totalItems = info.totalItemsCount,
                viewportEnd = info.viewportEndOffset,
                tolerancePx = bottomTolerancePx
            )
        }
    }
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }.collect { scrolling -> if (!scrolling) stickToBottom = atBottom }
    }
    // U dna = všechno viděno; počítadlo na tlačítku skoku ukáže jen novější příchozí.
    LaunchedEffect(atBottom, messages) {
        if (atBottom) seenUpTo = messages.maxOfOrNull { it.timestamp } ?: 0L
    }
    val newBelow = GroupChatScreenLogic.newIncomingSince(messages, seenUpTo)

    // Na popředí: potlač notifikaci a přenačítej historii + jména (příjem dělá služba).
    LaunchedEffect(groupId) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            ActiveChat.currentGroupId = groupId
            ChatNotifications.cancelGroupMessage(ctx, groupId)
            // Otevřeno = přečteno; počet si zapamatuj pro čáru „Nové zprávy".
            withContext(Dispatchers.IO) {
                val u = GroupUnread.get(ctx, groupId)
                if (u > 0) unreadAtOpen = u
                GroupUnread.markRead(ctx, groupId)
            }
            // Příjem dělá JEN služba - zajisti, že běží a hned rozjede smyčku téhle skupiny
            // (jako 1:1; dřív skupina sama službu nebudila, audit skupin bod 16).
            val urls = SettingsRepository(ctx).getRelayUrls()
            if (com.jelenxp.cryptochat.chat.TorManager.anyOnion(urls)) {
                withContext(Dispatchers.IO) { com.jelenxp.cryptochat.chat.TorController.ensureStarted(ctx) }
            }
            com.jelenxp.cryptochat.chat.TorForegroundService.ensureRunning(ctx)
            try {
                while (true) {
                    val snapshot = withContext(Dispatchers.IO) {
                        val fresh = GroupStore(ctx).getGroup(groupId) ?: group
                        GroupChatRepository(ctx).getMessages(groupId) to GroupMemberNames.resolvedNames(ctx, fresh)
                    }
                    messages = snapshot.first
                    names = snapshot.second
                    loaded = true
                    delay(1500)
                }
            } finally {
                ActiveChat.currentGroupId = null
            }
        }
    }

    // Drž se u dna při novém řádku — jen když u dna jsme a nehledáme (jako 1:1).
    LaunchedEffect(rows.size, searchMode) {
        if (stickToBottom && !searchMode && rows.isNotEmpty()) listState.animateScrollToItem(rows.lastIndex, SCROLL_BOTTOM_OFFSET)
    }

    fun reload() {
        scope.launch { messages = withContext(Dispatchers.IO) { GroupChatRepository(ctx).getMessages(groupId) } }
    }

    // Skok na citovanou zprávu: doroluj na řádek a krátce zvýrazni (jako 1:1). Nedrž dno,
    // ať keeper zprávu hned nestrhne zpět dolů.
    fun jumpToMessage(target: GroupChatMessage) {
        val idx = rows.indexOfFirst { it is GroupChatRows.Row.Msg && it.message.msgIdHex == target.msgIdHex }
        if (idx < 0) return
        stickToBottom = false
        scope.launch {
            listState.animateScrollToItem(idx)
            highlightedId = target.msgIdHex
            delay(1500)
            if (highlightedId == target.msgIdHex) highlightedId = null
        }
    }

    fun cancelEditing() {
        if (editing == null) return // není co rušit → nesahej na rozepsaný text (audit groups-4)
        input = draftBeforeEdit ?: ""; draftBeforeEdit = null; editing = null
    }

    fun startEditing(m: GroupChatMessage) {
        if (editing == null) draftBeforeEdit = input // při přepnutí edit→edit neztrať původní koncept (audit groups-7)
        editing = m
        input = m.text
        replyTo = null
        selectedIds = emptySet()
        searchMode = false
    }

    fun sendCurrent() {
        val text = input.trim()
        if (text.isEmpty()) return
        val ed = editing
        if (ed != null) { // odeslání ÚPRAVY
            // Jako 1:1: obnov rozepsaný koncept (draftBeforeEdit), ne zahoď ho - to dělá
            // cancelEditing (dřív se koncept po uložení úpravy tiše ztratil, audit).
            cancelEditing()
            scope.launch {
                val url = SettingsRepository(ctx).getRelayUrl()
                withContext(Dispatchers.IO) { GroupSync.sendEdit(ctx, group, ed.msgIdHex, text, url, System.currentTimeMillis()) }
                reload()
            }
            return
        }
        // SYNCHRONNÍ vyprázdnění (ne async `input = ""`) - viz IncognitoTextFieldController.
        composerController.clear()
        input = ""
        unreadAtOpen = 0 // po vlastní odpovědi už čára „Nové zprávy" nedává smysl
        val reply = replyTo?.msgIdHex
        replyTo = null // optimisticky zavři náhled odpovědi
        scope.launch {
            val url = SettingsRepository(ctx).getRelayUrl()
            val r = withContext(Dispatchers.IO) {
                DraftStore(ctx).clear(chatKey) // okamžitě, ne až po debounce
                GroupSync.sendText(ctx, group, text, url, System.currentTimeMillis(), reply)
            }
            reload()
            if (r.sent == 0 && r.failed > 0) Toast.makeText(ctx, messageFailed, Toast.LENGTH_LONG).show()
        }
    }

    // Reakce (emoji, prázdné = zrušení). OPTIMISTICKY hned v UI (než dojde na server),
    // reload smyčka pak stav dorovná; síť běží na pozadí.
    fun react(targetMsgId: String, emoji: String) {
        messages = messages.map { m ->
            if (m.msgIdHex != targetMsgId) m
            else m.copy(reactions = if (emoji.isEmpty()) m.reactions - group.myMemberId else m.reactions + (group.myMemberId to emoji))
        }
        scope.launch {
            val url = SettingsRepository(ctx).getRelayUrl()
            withContext(Dispatchers.IO) { GroupSync.sendReaction(ctx, group, targetMsgId, emoji, url, System.currentTimeMillis()) }
        }
    }

    fun retry(m: GroupChatMessage) {
        scope.launch {
            val url = SettingsRepository(ctx).getRelayUrl()
            withContext(Dispatchers.IO) {
                GroupChatRepository(ctx).setStatus(groupId, m.msgIdHex, GroupChatMessage.Status.SENDING)
                GroupSync.resend(ctx, group, m.msgIdHex, url, System.currentTimeMillis())
            }
            reload()
        }
    }

    fun deleteForEveryone(list: List<GroupChatMessage>) {
        selectedIds = emptySet()
        scope.launch {
            val url = SettingsRepository(ctx).getRelayUrl()
            withContext(Dispatchers.IO) {
                for (m in list) GroupSync.sendDeleteForEveryone(ctx, group, m.msgIdHex, url, System.currentTimeMillis())
            }
            reload()
        }
    }

    fun deleteForMe(list: List<GroupChatMessage>) {
        selectedIds = emptySet()
        scope.launch {
            withContext(Dispatchers.IO) { for (m in list) GroupChatRepository(ctx).deleteForMe(groupId, m.msgIdHex) }
            reload()
        }
    }

    fun copySelected() {
        val text = GroupChatScreenLogic.copyText(messages, selectedIds)
        if (text.isNotBlank()) {
            clipboard.setText(AnnotatedString(text))
            Toast.makeText(ctx, R.string.chat_copied, Toast.LENGTH_SHORT).show()
        }
        selectedIds = emptySet()
    }

    fun sendImage(uri: Uri) {
        val reply = replyTo?.msgIdHex
        replyTo = null
        scope.launch {
            val jpeg = withContext(Dispatchers.IO) { ChatMediaStore.compress(ctx, uri) }
            if (jpeg == null) { // dřív tiché selhání - uživatel nevěděl, proč se fotka neposlala
                Toast.makeText(ctx, imageFailed, Toast.LENGTH_LONG).show()
                return@launch
            }
            val url = SettingsRepository(ctx).getRelayUrl()
            val r = withContext(Dispatchers.IO) {
                val path = GroupMediaStore.save(ctx, groupId, jpeg)
                GroupSync.sendImage(ctx, group, jpeg, path, url, System.currentTimeMillis(), reply)
            }
            reload()
            if (r.sent == 0 && r.failed > 0) Toast.makeText(ctx, messageFailed, Toast.LENGTH_LONG).show()
        }
    }

    val fileFailed = stringResource(R.string.chat_file_failed)
    fun sendFile(uri: Uri) {
        val reply = replyTo?.msgIdHex
        replyTo = null
        scope.launch {
            val url = SettingsRepository(ctx).getRelayUrl()
            // Nahrání (až 25 MB přes Tor) běží mimo UI; zpráva se v historii objeví hned
            // jako „Odesílá se" a periodický reload ji dorovná.
            val r = withContext(Dispatchers.IO) { GroupSync.sendFile(ctx, group, uri, url, System.currentTimeMillis(), reply) }
            reload()
            if (r == null) Toast.makeText(ctx, fileFailed, Toast.LENGTH_LONG).show()
            else if (r.sent == 0 && r.failed > 0) Toast.makeText(ctx, messageFailed, Toast.LENGTH_LONG).show()
        }
    }
    val fileLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) sendFile(uri)
    }

    val requestFailed = stringResource(R.string.group_file_request_failed)
    fun requestFile(m: GroupChatMessage) {
        val sender = m.senderMemberIdHex ?: return
        scope.launch {
            val url = SettingsRepository(ctx).getRelayUrl()
            val ok = withContext(Dispatchers.IO) { GroupSync.requestFile(ctx, group, m.msgIdHex, sender, url, System.currentTimeMillis()) }
            reload()
            if (!ok) Toast.makeText(ctx, requestFailed, Toast.LENGTH_LONG).show()
        }
    }

    val galleryLauncher = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) sendImage(uri)
    }

    // Fotoaparát (jako 1:1). rememberSaveable: systém může při focení proces zabít a bez
    // uložení by se pořízená fotka po návratu tiše zahodila.
    var cameraUri by rememberSaveable { mutableStateOf<Uri?>(null) }
    val cameraLauncher = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val u = cameraUri
        if (ok && u != null) sendImage(u)
    }
    fun launchCamera() {
        val u = com.jelenxp.cryptochat.ui.util.AvatarStore.newCameraOutputUri(ctx) ?: return
        cameraUri = u
        cameraLauncher.launch(u)
    }
    val cameraPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) launchCamera()
    }
    fun onCameraClick() {
        if (androidx.core.content.ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.CAMERA)
            == android.content.pm.PackageManager.PERMISSION_GRANTED
        ) launchCamera() else cameraPermLauncher.launch(android.Manifest.permission.CAMERA)
    }

    // Systémové zpět postupně zavírá režimy (hledání → úprava → výběr → odpověď), jako 1:1.
    BackHandler(enabled = searchMode || editing != null || selectedIds.isNotEmpty() || replyTo != null) {
        when {
            searchMode -> { searchMode = false; searchQuery = "" }
            editing != null -> cancelEditing()
            selectedIds.isNotEmpty() -> selectedIds = emptySet()
            else -> replyTo = null
        }
    }

    // @zmínky: vkládá se ROSTER jméno (vidí ho všichni stejně), zvýrazňují se roster i lokální jména.
    val rosterNames = remember(group.rosterBytesBase64) { group.otherMembers().map { it.displayName }.filter { it.isNotBlank() } }
    val mentionNames = remember(rosterNames, names) { (rosterNames + names.values).distinct() }
    val myMentionNames = remember(group.rosterBytesBase64) {
        listOfNotNull(group.members().firstOrNull { it.memberIdHex == group.myMemberId }?.displayName?.takeIf { it.isNotBlank() })
    }
    val mentionQuery = if (editing == null) com.jelenxp.cryptochat.chat.GroupMentions.pendingQuery(input) else null
    val mentionSuggestions = remember(mentionQuery, rosterNames) {
        mentionQuery?.let { com.jelenxp.cryptochat.chat.GroupMentions.suggestions(it, rosterNames) } ?: emptyList()
    }

    val selectedMsgs = messages.filter { it.msgIdHex in selectedIds }
    val single = selectedMsgs.singleOrNull()

    Scaffold(
        topBar = {
            when {
                selectedIds.isNotEmpty() -> SelectionTopBar(
                    count = selectedIds.size,
                    canReply = single != null && !single.deleted,
                    canEdit = single != null && GroupChatScreenLogic.canEdit(single),
                    canCopy = GroupChatScreenLogic.copyText(messages, selectedIds).isNotBlank(),
                    onClose = { selectedIds = emptySet() },
                    // Zavři hledání jako 1:1 - náhled odpovědi i composer jsou za `if (!searchMode)`,
                    // jinak by po odpovědi z výběru během hledání zůstaly skryté (audit).
                    onReply = { cancelEditing(); single?.let { replyTo = it }; selectedIds = emptySet(); searchMode = false; searchQuery = "" },
                    onEdit = { single?.let { startEditing(it) } },
                    onCopy = { copySelected() },
                    onDelete = { pendingDelete = selectedMsgs; selectedIds = emptySet() },
                    onInfo = if (single != null && single.outgoing && !single.deleted) {
                        { deliveryInfoFor = single.msgIdHex; selectedIds = emptySet() }
                    } else null
                )
                searchMode -> SearchTopBar(searchQuery, { searchQuery = it }, { searchMode = false; searchQuery = "" })
                else -> TopAppBar(
                    navigationIcon = {
                        IconButton(onClick = { navController.popBackStack() }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.content_desc_back))
                        }
                    },
                    title = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.clickable { navController.navigate("group_detail/$groupId") }
                        ) {
                            ContactAvatar(name = group.name, avatarPath = group.avatarPath, size = 32.dp)
                            Column(modifier = Modifier.padding(start = 10.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        group.name, style = MaterialTheme.typography.titleMedium, maxLines = 1,
                                        overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false)
                                    )
                                    if (muted) {
                                        Icon(
                                            Icons.Default.NotificationsOff,
                                            contentDescription = stringResource(R.string.muted_content_desc),
                                            modifier = Modifier.padding(start = 4.dp).size(16.dp),
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                                Text(
                                    stringResource(R.string.group_member_count, group.members().size),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    },
                    actions = {
                        IconButton(onClick = { menuOpen = true }) {
                            Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.menu_more))
                        }
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.chat_search_hint)) },
                                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                                onClick = { menuOpen = false; searchQuery = ""; searchMode = true }
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(if (muted) R.string.menu_unmute else R.string.menu_mute)) },
                                leadingIcon = {
                                    Icon(if (muted) Icons.Default.NotificationsActive else Icons.Default.NotificationsOff, contentDescription = null)
                                },
                                onClick = {
                                    menuOpen = false
                                    if (muted) {
                                        scope.launch {
                                            withContext(Dispatchers.IO) { MuteStore.unmute(ctx, chatKey) }
                                            mutedUntil = null
                                        }
                                    } else showMuteDialog = true
                                }
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.group_open_detail)) },
                                leadingIcon = { Icon(Icons.Default.Groups, contentDescription = null) },
                                onClick = { menuOpen = false; navController.navigate("group_detail/$groupId") }
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(if (group.isEnded) R.string.group_delete else R.string.group_leave)) },
                                onClick = { menuOpen = false; showLeaveDialog = true }
                            )
                        }
                    }
                )
            }
        }
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                if (loaded && rows.isEmpty()) {
                    Box(modifier = Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
                        Text(
                            stringResource(if (searchMode) R.string.chat_search_no_results else R.string.group_empty_messages),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                    }
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
                        // Těsné mezery v bloku jednoho odesílatele, větší mezi bloky (padding v bublině).
                        verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.Bottom)
                    ) {
                        items(rows, key = { it.key }) { row ->
                            when (row) {
                                is GroupChatRows.Row.Day -> ChatDayDivider(row.epochDay)
                                is GroupChatRows.Row.Unread -> UnreadDividerRow()
                                is GroupChatRows.Row.Msg -> {
                                    val m = row.message
                                    if (m.isSystem) {
                                        GroupSystemRow(m, myMemberId = group.myMemberId)
                                    } else {
                                        val quote = GroupChatScreenLogic.resolveQuote(m, byMsgId)
                                        val quotedAuthor = when {
                                            quote.message == null -> ""
                                            quote.message.outgoing -> stringResource(R.string.chat_reply_you)
                                            else -> quote.message.senderMemberIdHex?.let { names[it] }
                                                ?: stringResource(R.string.group_reply_member)
                                        }
                                        GroupMessageBubble(
                                            message = m,
                                            senderName = m.senderMemberIdHex?.let { names[it] },
                                            firstInRun = row.firstInRun,
                                            lastInRun = row.lastInRun,
                                            myMemberId = group.myMemberId,
                                            quoted = quote.message,
                                            quotedMissing = quote.missing,
                                            quotedAuthor = quotedAuthor,
                                            highlighted = m.msgIdHex == highlightedId,
                                            highlightQuery = if (searchMode) searchQuery else "",
                                            selected = m.msgIdHex in selectedIds,
                                            selectionMode = selectedIds.isNotEmpty(),
                                            showReactionPicker = selectedIds == setOf(m.msgIdHex),
                                            onReact = { emoji -> react(m.msgIdHex, emoji); selectedIds = emptySet() },
                                            onMore = { emojiPickerFor = m.msgIdHex; selectedIds = emptySet() },
                                            onReplySwipe = { if (!m.deleted) { replyTo = m; selectedIds = emptySet(); cancelEditing() } },
                                            onQuoteClick = { quote.message?.let { jumpToMessage(it) } },
                                            onSelect = { selectedIds = selectedIds + m.msgIdHex },
                                            onTapInSelection = { selectedIds = GroupChatScreenLogic.toggleSelection(selectedIds, m.msgIdHex) },
                                            onDismissReactions = { selectedIds = emptySet() },
                                            onRetry = { retry(m) },
                                            onImageClick = { m.mediaPath?.let { fullscreenImagePath = it } },
                                            onRequestFile = { requestFile(m) },
                                            mentionNames = mentionNames,
                                            myNames = myMentionNames
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                if (!atBottom && !searchMode && rows.isNotEmpty()) {
                    JumpToBottomButton(
                        count = newBelow,
                        onClick = { scope.launch { listState.animateScrollToItem(rows.lastIndex, SCROLL_BOTTOM_OFFSET); stickToBottom = true } },
                        modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp)
                    )
                }
            }

            if (group.isEnded) {
                // Skončená skupina: místo psaní vysvětlení (historie zůstává ke čtení).
                Surface(color = MaterialTheme.colorScheme.surfaceVariant, modifier = Modifier.fillMaxWidth()) {
                    Text(
                        stringResource(
                            if (group.endedReason == com.jelenxp.cryptochat.chat.GroupEnd.DISBANDED) R.string.group_ended_disbanded
                            else R.string.group_ended_removed
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().padding(16.dp)
                    )
                }
            } else if (!searchMode) {
                // Nad vstupem: náhled ÚPRAVY (přednost) nebo ODPOVĚDI — sdílené s 1:1.
                if (editing != null) {
                    EditPreviewBar(summary = editing!!.text, onCancel = { cancelEditing() })
                } else replyTo?.let { r ->
                    val author = if (r.outgoing) stringResource(R.string.chat_reply_you)
                    else r.senderMemberIdHex?.let { names[it] } ?: stringResource(R.string.group_reply_member)
                    ReplyPreviewBar(author = author, summary = groupQuotedSummary(r), onCancel = { replyTo = null })
                }
                // Našeptávač @zmínek nad vstupem (klepnutí doplní „@Jméno ").
                if (mentionSuggestions.isNotEmpty()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        mentionSuggestions.forEach { name ->
                            androidx.compose.material3.SuggestionChip(
                                onClick = { input = com.jelenxp.cryptochat.chat.GroupMentions.complete(input, name) },
                                label = { Text("@$name") }
                            )
                        }
                    }
                }
                // Vstupní řádek — sdílený rám; skupina zatím dodá jen galerii (a jen mimo úpravu).
                MessageComposerRow(
                    input = input,
                    onInputChange = { if (it != input) userTouchedInput = true; input = it },
                    hint = stringResource(R.string.chat_input_hint),
                    inputEnabled = true,
                    sendEnabled = input.isNotBlank(),
                    onSend = { sendCurrent() },
                    leading = if (editing == null) { // fotku nelze přiložit k úpravě
                        {
                            Box {
                                IconButton(onClick = { attachMenu = true }) {
                                    Icon(Icons.Default.AddPhotoAlternate, contentDescription = stringResource(R.string.content_desc_attach))
                                }
                                DropdownMenu(expanded = attachMenu, onDismissRequest = { attachMenu = false }) {
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.attach_camera)) },
                                        leadingIcon = { Icon(Icons.Default.PhotoCamera, contentDescription = null) },
                                        onClick = { attachMenu = false; onCameraClick() }
                                    )
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.attach_gallery)) },
                                        leadingIcon = { Icon(Icons.Default.PhotoLibrary, contentDescription = null) },
                                        onClick = {
                                            attachMenu = false
                                            galleryLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.attach_file)) },
                                        leadingIcon = { Icon(Icons.Default.AttachFile, contentDescription = null) },
                                        onClick = { attachMenu = false; fileLauncher.launch(arrayOf("*/*")) }
                                    )
                                }
                            }
                        }
                    } else null,
                    controller = composerController
                )
            }
        }
    }

    if (showMuteDialog) {
        GroupMuteDialog(
            initialLevel = muteLevel,
            onPick = { until, level ->
                showMuteDialog = false
                muteLevel = level
                scope.launch {
                    withContext(Dispatchers.IO) { MuteStore.mute(ctx, chatKey, until, level) }
                    mutedUntil = until
                }
            },
            onDismiss = { showMuteDialog = false }
        )
    }

    if (showLeaveDialog) {
        AlertDialog(
            onDismissRequest = { showLeaveDialog = false },
            title = { Text(stringResource(if (group.isEnded) R.string.group_delete else R.string.group_leave)) },
            text = { Text(stringResource(groupLeaveConfirmText(group))) },
            confirmButton = {
                TextButton(onClick = {
                    showLeaveDialog = false
                    groupsViewModel.deleteGroup(groupId)
                    navController.popBackStack()
                }) { Text(stringResource(if (group.isEnded) R.string.group_delete else R.string.group_leave)) }
            },
            dismissButton = { TextButton(onClick = { showLeaveDialog = false }) { Text(stringResource(android.R.string.cancel)) } }
        )
    }

    // Potvrzení mazání — sdílené s 1:1: když jsou VŠECHNY vybrané moje, nabídne i „pro všechny".
    pendingDelete?.let { toDelete ->
        DeleteMessagesDialog(
            canDeleteForEveryone = GroupChatScreenLogic.canDeleteForEveryone(toDelete),
            onDeleteForEveryone = { pendingDelete = null; deleteForEveryone(toDelete) },
            onDeleteForMe = { pendingDelete = null; deleteForMe(toDelete) },
            onDismiss = { pendingDelete = null }
        )
    }

    // Komu moje zpráva došla („doručeno 3 z 5" + seznam členů). Data se čtou živě z
    // `messages`, takže se dialog sám aktualizuje, jak přicházejí doručenky.
    deliveryInfoFor?.let { mid ->
        val msg = messages.firstOrNull { it.outgoing && it.msgIdHex == mid }
        if (msg == null) {
            deliveryInfoFor = null
        } else {
            val info = GroupChatScreenLogic.deliveryInfo(msg, group.otherMembers().map { it.memberIdHex }.toSet(), names)
            AlertDialog(
                onDismissRequest = { deliveryInfoFor = null },
                title = { Text(stringResource(R.string.group_delivery_title, info.delivered, info.total)) },
                text = {
                    if (info.rows.isEmpty()) {
                        Text(stringResource(R.string.group_delivery_nobody))
                    } else androidx.compose.foundation.lazy.LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(info.rows, key = { it.memberIdHex }) { row ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                SenderAvatar(row.name.ifEmpty { "?" }, senderColorFor(row.memberIdHex))
                                Text(
                                    row.name.ifEmpty { stringResource(R.string.group_reply_member) },
                                    modifier = Modifier.weight(1f).padding(start = 10.dp),
                                    maxLines = 1, overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    stringResource(
                                        when (row.state) {
                                            GroupChatScreenLogic.Delivery.DELIVERED -> R.string.group_delivery_delivered
                                            GroupChatScreenLogic.Delivery.PENDING -> R.string.group_delivery_pending
                                            GroupChatScreenLogic.Delivery.LEFT -> R.string.group_delivery_left
                                        }
                                    ),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (row.state == GroupChatScreenLogic.Delivery.DELIVERED) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                },
                confirmButton = { TextButton(onClick = { deliveryInfoFor = null }) { Text(stringResource(android.R.string.ok)) } }
            )
        }
    }

    // Plný emoji picker pro reakci (otevřený z „+" v paletě) — stejná komponenta jako 1:1.
    emojiPickerFor?.let { targetId ->
        EmojiPickerSheet(
            onPick = { emoji -> react(targetId, emoji); emojiPickerFor = null },
            onDismiss = { emojiPickerFor = null }
        )
    }

    // Fotka přes celou obrazovku (stejný prohlížeč jako 1:1).
    fullscreenImagePath?.let { path ->
        FullscreenImageViewer(path, onDismiss = { fullscreenImagePath = null })
    }
}

/**
 * Bublina skupinové zprávy — vizuálně a chováním SHODNÁ s 1:1: asymetrický roh, moje =
 * `accent.bubble`, cizí = `surfaceVariant`, textové fajfky, citace nad obsahem, swipe→odpověď,
 * dvojklik→👍, dlouhý stisk→výběr (+ plovoucí paleta reakcí u jediné vybrané), náhrobek u
 * smazané, „upraveno" u upravené, zvýraznění hledaného. Navíc jméno odesílatele nad příchozí.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun GroupMessageBubble(
    message: GroupChatMessage,
    senderName: String?,
    firstInRun: Boolean,
    lastInRun: Boolean,
    myMemberId: String,
    quoted: GroupChatMessage?,
    quotedMissing: Boolean,
    quotedAuthor: String,
    highlighted: Boolean,
    highlightQuery: String,
    selected: Boolean,
    selectionMode: Boolean,
    showReactionPicker: Boolean,
    onReact: (String) -> Unit,
    onMore: () -> Unit,
    onReplySwipe: () -> Unit,
    onQuoteClick: () -> Unit,
    onSelect: () -> Unit,
    onTapInSelection: () -> Unit,
    onDismissReactions: () -> Unit,
    onRetry: () -> Unit,
    onImageClick: () -> Unit,
    onRequestFile: () -> Unit = {},
    mentionNames: Collection<String> = emptyList(),
    myNames: Collection<String> = emptyList(),
) {
    val outgoing = message.outgoing
    val deleted = message.deleted
    val myReaction = message.reactions[myMemberId]

    val haptics = LocalHapticFeedback.current
    val highlightBg by animateColorAsState(
        targetValue = if (highlighted) MaterialTheme.colorScheme.primary.copy(alpha = 0.16f) else Color.Transparent,
        label = "groupQuoteHighlight"
    )
    var dragX by remember(message.msgIdHex) { mutableFloatStateOf(0f) }
    var dragging by remember(message.msgIdHex) { mutableStateOf(false) }
    val offsetX by animateFloatAsState(targetValue = dragX, animationSpec = if (dragging) snap() else spring(), label = "groupSwipeReply")
    var passedThreshold by remember(message.msgIdHex) { mutableStateOf(false) }

    val rowBg = if (selected) MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f) else highlightBg

    val senderColor = senderColorFor(message.senderMemberIdHex)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = if (firstInRun) 6.dp else 0.dp)
            .background(rowBg)
            .padding(vertical = 1.dp)
    ) {
        // Jméno jen nad PRVNÍ zprávou bloku a v barvě odesílatele (jako běžné messengery).
        if (!outgoing && firstInRun) {
            Text(
                senderName ?: stringResource(R.string.group_reply_member),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = senderColor,
                modifier = Modifier.padding(start = SENDER_AVATAR_SIZE + 8.dp + 12.dp, bottom = 2.dp)
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .offset { IntOffset(offsetX.roundToInt(), 0) }
                .pointerInput(message.msgIdHex, deleted) {
                    if (deleted) return@pointerInput
                    detectHorizontalDragGestures(
                        onDragStart = { dragging = true },
                        onDragEnd = {
                            if (dragX >= GROUP_SWIPE_REPLY_THRESHOLD_PX) onReplySwipe()
                            passedThreshold = false; dragging = false; dragX = 0f
                        },
                        onDragCancel = { passedThreshold = false; dragging = false; dragX = 0f }
                    ) { change, dragAmount ->
                        change.consume()
                        val next = (dragX + dragAmount * 0.6f).coerceIn(0f, GROUP_SWIPE_REPLY_THRESHOLD_PX * 1.3f)
                        if (!passedThreshold && next >= GROUP_SWIPE_REPLY_THRESHOLD_PX) {
                            passedThreshold = true
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        }
                        dragX = next
                    }
                },
            horizontalArrangement = if (outgoing) Arrangement.End else Arrangement.Start,
            verticalAlignment = Alignment.Bottom
        ) {
            // Avatar odesílatele u POSLEDNÍ zprávy bloku (u ostatních jen místo, ať bubliny lícují).
            if (!outgoing) {
                if (lastInRun) SenderAvatar(senderName ?: "?", senderColor)
                else Spacer(Modifier.width(SENDER_AVATAR_SIZE))
                Spacer(Modifier.width(8.dp))
            }
            Box {
                ChatBubbleContent(
                    outgoing = outgoing,
                    deleted = deleted,
                    status = message.status.toBubbleStatus(),
                    text = message.text,
                    timestampMillis = message.timestamp,
                    editedAt = message.editedAt,
                    highlightQuery = highlightQuery,
                    quoted = if (quoted != null || quotedMissing) {
                        { accent, tColor ->
                            ChatQuotedBlock(
                                author = quotedAuthor,
                                summary = quoted?.let { groupQuotedSummary(it) } ?: "",
                                missing = quotedMissing,
                                accent = accent,
                                textColor = tColor,
                                onClick = onQuoteClick
                            )
                        }
                    } else null,
                    media = if (message.kind == GroupChatMessage.Kind.IMAGE || message.kind == GroupChatMessage.Kind.FILE) {
                        { tColor -> GroupAttachment(message, tColor, onRequestFile) }
                    } else null,
                    tapOpensMedia = message.kind == GroupChatMessage.Kind.IMAGE && message.mediaPath != null,
                    onLongPress = { haptics.performHapticFeedback(HapticFeedbackType.LongPress); onSelect() },
                    onTapInSelection = if (selectionMode) onTapInSelection else null,
                    // Double-tap přes sdílenou (testovanou) logiku jako 1:1: jakoukoli
                    // moji reakci sundá, jinak přidá výchozí - NE „přepiš na 👍" (audit).
                    onDoubleTap = if (!selectionMode && !deleted) {
                        { onReact(ChatScreenLogic.doubleTapReaction(myReaction) ?: "") }
                    } else null,
                    onImageClick = onImageClick,
                    onRetry = onRetry,
                    mentionNames = mentionNames,
                    myNames = myNames
                )
                if (showReactionPicker && !deleted) {
                    Popup(
                        popupPositionProvider = remember(outgoing) { AboveAnchorPosition(alignEnd = outgoing) },
                        onDismissRequest = onDismissReactions,
                        // NEfokusovatelný (jako 1:1): fokusovatelný Popup je dotykově modální a
                        // spolkl by kliky na akční lištu (Upravit/Smazat) i dlouhý stisk další
                        // bubliny. (Audit 2026-08-03-groups-3, high.) Paleta se schová změnou výběru.
                        properties = PopupProperties(focusable = false)
                    ) {
                        ReactionPicker(
                            // Stejná paleta jako 1:1 (pod testem isValidEmoji) - dřív měla
                            // skupina vlastní list, který se lišil v jednom emoji (audit).
                            emojis = ChatScreenLogic.QUICK_REACTIONS,
                            mine = myReaction,
                            onPick = { onReact(ChatScreenLogic.toggledReaction(myReaction, it) ?: "") },
                            onMore = onMore
                        )
                    }
                }
            }
        }
        if (message.reactions.isNotEmpty() && !deleted) {
            Row {
                if (!outgoing) Spacer(Modifier.width(SENDER_AVATAR_SIZE + 8.dp))
                ChatReactionChips(message.reactions.values.toList(), outgoing)
            }
        }
    }
}

private val SENDER_AVATAR_SIZE = 28.dp

/** Paleta barev jmen odesílatelů (světlý / tmavý motiv), čitelná na obou podkladech. */
private val SENDER_COLORS_LIGHT = listOf(
    Color(0xFFC2185B), Color(0xFF7B1FA2), Color(0xFF3949AB), Color(0xFF0277BD),
    Color(0xFF00796B), Color(0xFF558B2F), Color(0xFFE65100), Color(0xFF6D4C41),
)
private val SENDER_COLORS_DARK = listOf(
    Color(0xFFF48FB1), Color(0xFFCE93D8), Color(0xFF9FA8DA), Color(0xFF81D4FA),
    Color(0xFF80CBC4), Color(0xFFC5E1A5), Color(0xFFFFCC80), Color(0xFFBCAAA4),
)

/** Stálá barva člena (podle memberId) v paletě aktuálního motivu. */
@Composable
private fun senderColorFor(memberIdHex: String?): Color {
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val palette = if (dark) SENDER_COLORS_DARK else SENDER_COLORS_LIGHT
    return palette[GroupChatRows.senderColorIndex(memberIdHex, palette.size)]
}

/** Malý kruhový avatar odesílatele: iniciála na barvě člena. */
@Composable
private fun SenderAvatar(name: String, color: Color) {
    Box(
        modifier = Modifier.size(SENDER_AVATAR_SIZE).clip(CircleShape).background(color.copy(alpha = 0.22f)),
        contentAlignment = Alignment.Center
    ) {
        Text(
            name.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "?",
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Bold,
            color = color
        )
    }
}

/** Krátký popis skupinové zprávy pro citaci (u fotky/náhrobku není text) — jako 1:1 `quotedSummary`. */
@Composable
private fun groupQuotedSummary(message: GroupChatMessage): String = when {
    message.deleted -> stringResource(R.string.chat_message_deleted)
    message.kind == GroupChatMessage.Kind.IMAGE -> stringResource(R.string.chat_reply_photo)
    message.kind == GroupChatMessage.Kind.FILE -> "📎 " + message.text.ifBlank { stringResource(R.string.chat_reply_file) }
    else -> message.text
}

/**
 * Příloha ve skupině (fotka/soubor) podle [GroupChatScreenLogic.attachmentState]:
 * hotová fotka se ukáže, hotový soubor jde klepnutím otevřít, jinak stav stahování
 * nebo vypršení s tlačítkem „Požádat o znovu odeslání".
 */
@Composable
private fun GroupAttachment(message: GroupChatMessage, textColor: Color, onRequestFile: () -> Unit) {
    val ctx = LocalContext.current
    val state = GroupChatScreenLogic.attachmentState(message)
    val isImage = message.kind == GroupChatMessage.Kind.IMAGE
    if (isImage && (state == GroupChatScreenLogic.Attachment.READY || state == GroupChatScreenLogic.Attachment.MISSING)) {
        GroupImage(message.mediaPath)
        return
    }
    val size = message.file?.size?.takeIf { it > 0 }?.let { android.text.format.Formatter.formatShortFileSize(ctx, it) }
    val title = if (isImage) stringResource(R.string.chat_reply_photo) else message.text.ifBlank { stringResource(R.string.chat_reply_file) }
    val path = message.mediaPath
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier
            .widthIn(max = 260.dp)
            .then(
                if (state == GroupChatScreenLogic.Attachment.READY && path != null) Modifier.clickable {
                    ChatMediaStore.openFile(ctx, path, message.file?.mime?.ifBlank { null })
                } else Modifier
            )
    ) {
        Icon(
            if (isImage) Icons.Default.Image else Icons.Default.InsertDriveFile,
            contentDescription = null, tint = textColor, modifier = Modifier.size(30.dp)
        )
        Column {
            Text(title, color = textColor, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            val sub = when (state) {
                GroupChatScreenLogic.Attachment.DOWNLOADING -> stringResource(R.string.group_file_downloading)
                GroupChatScreenLogic.Attachment.EXPIRED -> stringResource(R.string.group_file_expired)
                GroupChatScreenLogic.Attachment.REQUESTED -> stringResource(R.string.group_file_requested)
                else -> null
            }
            val line = listOfNotNull(size, sub).joinToString(" · ")
            if (line.isNotEmpty()) {
                Text(line, color = textColor.copy(alpha = 0.7f), style = MaterialTheme.typography.labelSmall)
            }
            if (state == GroupChatScreenLogic.Attachment.DOWNLOADING) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
            }
            if (state == GroupChatScreenLogic.Attachment.EXPIRED) {
                TextButton(onClick = onRequestFile, contentPadding = PaddingValues(horizontal = 0.dp)) {
                    Text(stringResource(R.string.group_file_request))
                }
            }
        }
    }
}

/** Mapování stavu skupinové zprávy na sdílený [BubbleStatus] pro fajfku (jako 1:1). */
private fun GroupChatMessage.Status.toBubbleStatus(): BubbleStatus = when (this) {
    GroupChatMessage.Status.SENDING -> BubbleStatus.SENDING
    GroupChatMessage.Status.SENT -> BubbleStatus.SENT
    GroupChatMessage.Status.DELIVERED -> BubbleStatus.DELIVERED
    GroupChatMessage.Status.FAILED -> BubbleStatus.FAILED
}

/**
 * Systémový řádek (kdo se připojil / byl odebrán) — vycentrovaná pilulka jako
 * oddělovač dne. „Připojili jste se" pro sebe, jinak rozřešené jméno.
 */
@Composable
private fun GroupSystemRow(message: GroupChatMessage, myMemberId: String) {
    val endedReason = com.jelenxp.cryptochat.chat.GroupSystemEvents.endedReasonOf(message, myMemberId)
    val text = when {
        endedReason == com.jelenxp.cryptochat.chat.GroupEnd.DISBANDED -> stringResource(R.string.group_system_disbanded)
        endedReason != null -> stringResource(R.string.group_system_you_removed)
        message.kind == GroupChatMessage.Kind.SYSTEM_JOIN && message.senderMemberIdHex == myMemberId ->
            stringResource(R.string.group_system_you_joined)
        message.kind == GroupChatMessage.Kind.SYSTEM_JOIN ->
            stringResource(R.string.group_system_joined, message.text)
        else -> stringResource(R.string.group_system_left, message.text)
    }
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
        Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surfaceVariant, tonalElevation = 1.dp) {
            Text(
                text,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
            )
        }
    }
}

/**
 * Zobrazení fotky ve skupinové bublině - stejná komponenta jako v 1:1 ([ChatImage]):
 * podvzorkované dekódování (bez OOM), dešifrování at rest, zaoblení, spinner a chybový stav.
 */
@Composable
private fun GroupImage(path: String?) = ChatImage(path)
