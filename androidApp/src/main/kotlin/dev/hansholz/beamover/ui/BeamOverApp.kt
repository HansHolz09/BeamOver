@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class, ExperimentalFoundationApi::class)

package dev.hansholz.beamover.ui

import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hansholz.beamover.BeamOverEngine
import dev.hansholz.beamover.R
import dev.hansholz.beamover.SharedContent
import dev.hansholz.beamover.diagnostics.Diagnostics
import dev.hansholz.beamover.diagnostics.UiPreview
import dev.hansholz.beamover.transfer.IncomingTransfer
import dev.hansholz.beamover.transfer.Phase
import dev.hansholz.beamover.ui.composer.COMPOSER_ITEM
import dev.hansholz.beamover.ui.composer.Composer
import dev.hansholz.beamover.ui.composer.KeyboardFormatBar
import dev.hansholz.beamover.ui.composer.rememberDraftState
import dev.hansholz.beamover.ui.composer.rememberFormatDock
import dev.hansholz.beamover.ui.drop.DropState
import dev.hansholz.beamover.ui.drop.dropZone
import dev.hansholz.beamover.ui.dust.DustArrival
import dev.hansholz.beamover.ui.dust.DustDeparture
import dev.hansholz.beamover.ui.dust.DustOverlay
import dev.hansholz.beamover.ui.dust.departing
import dev.hansholz.beamover.ui.dust.dustScroll
import dev.hansholz.beamover.ui.dust.rememberDustState
import dev.hansholz.beamover.ui.peers.LocalSendPinDialog
import dev.hansholz.beamover.ui.peers.NearbyDevices
import dev.hansholz.beamover.ui.received.TextSheet
import dev.hansholz.beamover.ui.received.historyEntries
import dev.hansholz.beamover.ui.received.incomingCards
import dev.hansholz.beamover.ui.received.rememberToday
import dev.hansholz.beamover.ui.settings.AppSettings
import dev.hansholz.beamover.ui.settings.EveryoneIndicator
import dev.hansholz.beamover.ui.theme.Appearance
import dev.hansholz.beamover.ui.theme.card
import dev.hansholz.beamover.ui.theme.screen
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BeamOverApp(engine: BeamOverEngine, appearance: Appearance, shared: MutableStateFlow<SharedContent?>) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val readiness = rememberReadiness()
    // Plain collectAsState on purpose: a lifecycle-aware collector pauses while stopped and would miss the stop and start
    // round trip (e.g. the file picker), leaving the scan paused.
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val isForeground = lifecycle.isAtLeast(Lifecycle.State.STARTED)

    DiscoveryEffects(engine, readiness, isForeground)

    val previewPeers by UiPreview.peers.collectAsStateWithLifecycle()
    val previewOutgoing by UiPreview.outgoing.collectAsStateWithLifecycle()
    // The transfers are not read here: their progress would compose all of this anew many times a second (see
    // SteadyState).
    val onLan by engine.lan.onLan.collectAsStateWithLifecycle(false)
    val realPeers by engine.peers.collectAsStateWithLifecycle()
    val peers = previewPeers.ifEmpty { realPeers } // instead of the real ones: nothing can be sent by accident
    val realOutgoing by engine.outgoing.collectAsStateWithLifecycle()
    val outgoing by remember { derivedStateOf { if (previewOutgoing.isEmpty()) realOutgoing else realOutgoing + previewOutgoing } }
    val realIncoming by engine.incoming.collectAsStateWithLifecycle()
    val localSend = engine.localSend
    val lsPeers by localSend.peers.collectAsStateWithLifecycle()
    val lsOutgoing by localSend.outgoing.collectAsStateWithLifecycle()
    val lsIncomingNow by localSend.incoming.collectAsStateWithLifecycle()
    val lsIncoming by remember { derivedStateOf(SteadyCards) { lsIncomingNow } }
    // BeamOver's own routes work without a shared Wi-Fi, so a device that also answers as a LocalSend device is shown
    // once, as itself.
    val localSendPeers = remember(lsPeers, peers) { engine.localSendBesides(lsPeers, peers) }
    val history by engine.history.items.collectAsStateWithLifecycle()
    val previewIncoming by UiPreview.incoming.collectAsStateWithLifecycle()
    val incomingNow by remember { derivedStateOf { if (previewIncoming.isEmpty()) realIncoming else realIncoming + previewIncoming } }
    val incoming by remember { derivedStateOf(SteadyCards) { incomingNow } }
    val previewHistory by UiPreview.history.collectAsStateWithLifecycle()
    val haptics = LocalHaptics.current
    LaunchedEffect(haptics) { haptics.follow(engine) }
    // The lists keep a leaving card for the frame or two its snapshot takes, then drop it while the overlay plays the
    // effect.
    val dust = rememberDustState()
    val arrival = { prefix: String -> { t: IncomingTransfer -> DustArrival("$prefix-${t.sessionId}", t.senderKeys.map { "peer-$it" }) } }
    val shownIncoming = dust.departing(incoming, { "incoming-${it.sessionId}" }, arrival("incoming")) {
        // It flies into its history entry (same id as the session) when that is on screen.
        DustDeparture("incoming-${it.sessionId}", if (it.state.phase == Phase.DONE) it.sessionId else null, felt = !it.state.isFinished)
    }
    val shownLsIncoming = dust.departing(lsIncoming, { "localsend-${it.sessionId}" }, arrival("localsend")) {
        DustDeparture("localsend-${it.sessionId}", if (it.state.phase == Phase.DONE) it.sessionId else null, felt = !it.state.isFinished)
    }
    val shownHistory = dust.departing(if (previewHistory.isEmpty()) history else previewHistory + history, { it.id }) { DustDeparture("history-${it.id}") }
    val glide = rememberGlide(
        shownIncoming.map { "incoming-${it.sessionId}" } + shownLsIncoming.map { "localsend-${it.sessionId}" } + shownHistory.map { "history-${it.id}" },
    )
    val myName by engine.identity.name.collectAsStateWithLifecycle()
    // May move this device's Wi-Fi: hosting a hotspot turns it off on many phones, joining one leaves the home network
    // for a while.
    val transferring by remember {
        derivedStateOf {
            outgoing.values.any { !it.isFinished } || realIncoming.any { it.state.phase != Phase.ASK && !it.state.isFinished }
        }
    }
    // Up here, not in the list item: the grace period must survive the item scrolling out of view.
    val wifiMissing = rememberWifiMissing(readiness.wifiOn, transferring)

    val editor = rememberDraftState()
    val textFirst by engine.settings.textFirst.collectAsStateWithLifecycle()
    val state = rememberHomeState(textFirst)
    val files by engine.selection.files.collectAsStateWithLifecycle()
    val listState = rememberLazyListState()
    val dock = rememberFormatDock(editor, listState) { state.mode == 0 }
    val actions = HomeActions(context, resources, scope, haptics, engine, editor, listState, state)

    val activity = LocalActivity.current
    val drops = remember(activity) { DropState(listState, activity, haptics) }.also { it.onDrop = actions::drop }
    LaunchedEffect(drops, drops.isInside) { if (drops.isInside) drops.scrollAlong() }

    LaunchedEffect(Unit) { engine.textArrived.collect { state.sheetItem = it } }
    LaunchedEffect(Unit) { engine.selection.notices.collect { state.snackbar.showSnackbar(it) } }

    // Both pickers' grants end with this activity; FileSelection persists them.
    val pickDocuments = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { engine.selection.addPicked(it) }
    val pickMedia = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { engine.selection.addPicked(it) }

    val sharedContent by shared.collectAsStateWithLifecycle()
    LaunchedEffect(sharedContent) {
        actions.open(sharedContent ?: return@LaunchedEffect)
        shared.value = null
    }

    val historyState = rememberLazyListState()
    // From 700 dp of window width on, the history gets its own column.
    val windowWidth = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp() }.value
    val forceSingleColumn by Diagnostics.forceSingleColumn.collectAsStateWithLifecycle()
    val wide = windowWidth >= 700f && !forceSingleColumn
    var historyWidth by rememberSaveable { mutableFloatStateOf(380f) }
    // A window that got narrower must not lose the devices' column under the history.
    val maxHistoryWidth = (windowWidth - 360f).coerceAtLeast(280f)
    val shownHistoryWidth = historyWidth.coerceIn(280f, maxHistoryWidth)
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    val historyScrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    // In a low window there would be no line of the text left between the app bar and the format buttons on the keyboard.
    val low = lowWindow()
    LaunchedEffect(dock, low, scrollBehavior, historyScrollBehavior) {
        snapshotFlow { if (low) dock.progress else 0f }.collect { hidden ->
            for (bar in listOf(scrollBehavior.state, historyScrollBehavior.state)) bar.heightOffset = hidden * bar.heightOffsetLimit
        }
    }
    val rules by engine.policy.rules.collectAsStateWithLifecycle()
    val visibility = @Composable {
        Row(verticalAlignment = Alignment.CenterVertically) {
            EveryoneIndicator(
                rules.everyoneUntilMillis,
                onStop = { engine.policy.updateRules { it.copy(everyoneUntilMillis = 0) } },
                onSettings = { state.settingsOpen = true },
                modifier = Modifier.padding(end = 8.dp),
            )
            Box(Modifier.weight(1f, fill = false)) { VisibilityChip(myName, onClick = { state.settingsOpen = true }) }
        }
    }
    // A cutout or the three navigation buttons at the side (landscape) narrow everything, bars included.
    Box(
        Modifier.fillMaxSize().dragAndDropTarget(shouldStartDragAndDrop = drops::accepts, target = drops)
            .background(MaterialTheme.colorScheme.screen)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)),
    ) {
        Scaffold(
            containerColor = MaterialTheme.colorScheme.screen,
            // Drawn above the Scaffold's content, so the cards and the dust pass behind them.
            topBar = {
                if (!wide) BeamOverTopBar(scrollBehavior, visibility)
                else Row {
                    BeamOverTopBar(scrollBehavior, visibility = null, Modifier.weight(1f))
                    TopAppBar(
                        title = {},
                        actions = { visibility(); Spacer(Modifier.width(8.dp)) },
                        expandedHeight = topBarHeight(),
                        colors = barColors(MaterialTheme.colorScheme.historyColumn),
                        scrollBehavior = historyScrollBehavior,
                        modifier = Modifier.width(shownHistoryWidth.dp),
                    )
                }
            },
            // Above the keyboard and the bar on it; the Scaffold itself clears only the navigation bar.
            snackbarHost = { SnackbarHost(state.snackbar, Modifier.consumeWindowInsets(WindowInsets.navigationBars).windowInsetsPadding(dock.insets)) { Toast(it) } },
        ) { padding ->
            Box(Modifier.fillMaxSize()) {
                val contentPadding = remember(padding) { ListPadding(padding) }
                val mainItems: LazyListScope.() -> Unit = {
                    scrollingItem("nearby", dock.platformScroll, glide) { modifier ->
                        Column(modifier) {
                            ReadinessCards(readiness, wifiMissing)
                            NearbyDevices(
                                // The LAN is searched, and its devices are listed, even while Bluetooth is off.
                                visible = readiness.canDiscover || (onLan && readiness.localNetworkAllowed) || peers.isNotEmpty() || localSendPeers.isNotEmpty(),
                                wide, engine, peers, localSendPeers, { outgoing[it] }, { lsOutgoing[it] }, state.sends, dust, drops, actions::send,
                            )
                        }
                    }
                    incomingCards("incoming", shownIncoming, { incomingNow }, rules, dust, glide, engine::answer, engine::cancelIncoming)
                    incomingCards("localsend", shownLsIncoming, { lsIncomingNow }, rules, dust, glide, localSend::answer, localSend::cancelIncoming)
                    scrollingItem(COMPOSER_ITEM, dock.platformScroll, glide) { modifier ->
                        Composer(
                            mode = state.mode, onMode = { state.mode = it }, textFirst = textFirst, editor = editor, dock = dock, files = files,
                            onRemove = { file -> engine.selection.remove(file) },
                            onPickMedia = { actions.pick { pickMedia.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)) } },
                            onPickDocuments = { actions.pick { pickDocuments.launch(arrayOf("*/*")) } },
                            onPaste = actions::paste,
                            onClear = { actions.changeDraft(R.string.snack_text_cleared, "") },
                            dropping = drops.isOverComposer,
                            modifier = modifier.dropZone(drops, recipient = null),
                        )
                    }
                }
                val today = rememberToday()
                val historyItems: LazyListScope.() -> Unit = {
                    historyEntries(shownHistory, wide, today, dust, glide, onOpen = { state.sheetItem = it }, actions)
                }
                if (wide) Row(Modifier.fillMaxSize()) {
                    CompositionLocalProvider(LocalBringIntoViewSpec provides dock.listScroll) { LazyColumn(
                        state = listState,
                        modifier = Modifier.weight(1f).fillMaxHeight().dustScroll(dust).nestedScroll(scrollBehavior.nestedScrollConnection).windowInsetsPadding(dock.insets),
                        contentPadding = contentPadding,
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                        content = mainItems,
                    ) }
                    LazyColumn(
                        state = historyState,
                        modifier = Modifier.width(shownHistoryWidth.dp).fillMaxHeight().background(MaterialTheme.colorScheme.historyColumn)
                            .dustScroll(dust).nestedScroll(historyScrollBehavior.nestedScrollConnection),
                        contentPadding = contentPadding,
                        verticalArrangement = Arrangement.spacedBy(HistoryGap),
                        content = historyItems,
                    )
                } else CompositionLocalProvider(LocalBringIntoViewSpec provides dock.listScroll) { LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize().dustScroll(dust).nestedScroll(scrollBehavior.nestedScrollConnection).windowInsetsPadding(dock.insets),
                    contentPadding = contentPadding,
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    mainItems()
                    historyItems()
                } }
                // Over both columns, so dust can fly from the cards into the history column.
                DustOverlay(dust, covered = padding, Modifier.matchParentSize())
            }
        }
        // Over the edge between the columns, not beside it, so they meet without a strip of another color.
        if (wide) ColumnResizeGrip(
            modifier = Modifier.align(Alignment.TopEnd).padding(end = (shownHistoryWidth - GripWidth / 2).dp),
            onDrag = { delta ->
                historyWidth = (shownHistoryWidth - delta).coerceIn(280f, maxHistoryWidth)
            },
        )
    }

    KeyboardFormatBar(
        dock, editor, columnEnd = if (wide) shownHistoryWidth.dp else 0.dp,
        onPaste = actions::paste, onClear = { actions.changeDraft(R.string.snack_text_cleared, "") },
    )
    state.sheetItem?.let { item ->
        TextSheet(item, onDismiss = { state.sheetItem = null }, onEdit = { actions.editReceived(item) }, tell = actions::tell)
    }
    val pinRequest by localSend.pinRequest.collectAsStateWithLifecycle()
    pinRequest?.let { LocalSendPinDialog(it) }
    if (state.settingsOpen) AppSettings(
        engine, appearance, readiness,
        onForgotten = { scope.launch { state.snackbar.showSnackbar(resources.getString(R.string.snack_devices_forgotten)) } },
        onDismiss = { state.settingsOpen = false },
    )
}

/** An item that is always there. If it scrolls by itself, it has to do so with [scroll] and not like the list. */
private fun LazyListScope.scrollingItem(
    key: String,
    scroll: BringIntoViewSpec,
    glide: FiniteAnimationSpec<IntOffset>?,
    content: @Composable (Modifier) -> Unit,
) = item(key = key) {
    // It never fades out, but with no spec at all the list forgets where the item was, and it glides in from the edge.
    val modifier = Modifier.animateItem(fadeInSpec = null, placementSpec = glide)
    CompositionLocalProvider(LocalBringIntoViewSpec provides scroll) { content(modifier) }
}

private val HistoryGap = 12.dp
internal val ListInset = 8.dp

/** Read only while laying out: the app bar's height can be animated. */
private class ListPadding(private val bars: PaddingValues) : PaddingValues {
    override fun calculateLeftPadding(layoutDirection: LayoutDirection) = 16.dp
    override fun calculateRightPadding(layoutDirection: LayoutDirection) = 16.dp
    override fun calculateTopPadding() = bars.calculateTopPadding() + ListInset
    override fun calculateBottomPadding() = bars.calculateBottomPadding() + 24.dp
}
