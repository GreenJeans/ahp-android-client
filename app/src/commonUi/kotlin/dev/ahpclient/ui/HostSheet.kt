package dev.ahpclient.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ahpclient.app.DirectEntry
import dev.ahpclient.app.EmptyDiscovery
import dev.ahpclient.app.HostCatalog
import dev.ahpclient.app.HostEntry
import dev.ahpclient.app.HostList
import dev.ahpclient.app.HostRef
import dev.ahpclient.direct.DirectHost
import dev.ahpclient.direct.HostAddress
import dev.ahpclient.state.ConnState
import dev.ahpclient.state.ConnectionTrouble
import dev.ahpclient.tunnel.DemoAhpHost
import dev.ahpclient.tunnel.TunnelInfo
import kotlinx.coroutines.launch

/** One host in the sheet's list of the others: one of the account's tunnel hosts, or one added by address. */
private sealed interface OtherHost {
    data class Tunnel(val entry: HostEntry) : OtherHost

    data class Direct(val entry: DirectEntry) : OtherHost
}

/**
 * The hosts other than the connected ones as one list, in the order the sheet shows them: tunnel hosts that are online, hosts added by
 * address, then tunnel hosts that are offline. Each group keeps the order the catalog gave it (the last used first).
 */
private fun otherHosts(catalog: HostCatalog, connectedIds: Set<String>): List<OtherHost> {
    val tunnels = (catalog.list as? HostList.Loaded)?.hosts.orEmpty().filter { it.tunnel.tunnelId !in connectedIds }
    return tunnels.filter { it.tunnel.isOnline }.map { OtherHost.Tunnel(it) } +
        catalog.direct.filter { it.host.id !in connectedIds }.map { OtherHost.Direct(it) } +
        tunnels.filterNot { it.tunnel.isOnline }.map { OtherHost.Tunnel(it) }
}

/**
 * Calls [onOffer] once when the hosts sheet should open by itself: nothing is connected, the cold start is not still waiting to connect
 * to the last host ([HostCatalog.autoConnectPending]), the tunnel list has settled, and no host is marked as the last used, so there is
 * nothing to connect to by itself. Never after a host has been connected, and never a second time (a rotation does not repeat it).
 */
@Composable
internal fun OfferHostsOnce(connected: Boolean, catalog: HostCatalog, onOffer: () -> Unit) {
    var offered by rememberSaveable { mutableStateOf(false) }
    val nothingToConnectTo = !connected && !catalog.autoConnectPending && catalog.list !is HostList.Loading &&
        (catalog.list as? HostList.Loaded)?.hosts.orEmpty().none { it.isLastUsed } && catalog.direct.none { it.isLastUsed }
    LaunchedEffect(connected, nothingToConnectTo) {
        if (connected) {
            offered = true
        } else if (nothingToConnectTo && !offered) {
            offered = true
            onOffer()
        }
    }
}

/**
 * The hosts, in a sheet from the bottom over the side menu: the ones connected (with a way to leave each), every other host to connect or
 * switch to with one tap, a way to add a host by its address, and, with no GitHub sign-in, a way to sign in. [onRefresh] is called when the
 * sheet opens and by the button in its header. A tap on a host calls [onConnectHost] (or [onSwitch] when [onConnectHost] is null),
 * Disconnect calls [onDisconnectHost] (or [onDisconnect]), and Manage hosts calls [onManageHosts], and each then calls [onDismiss].
 *
 * [catalog] is what the controller lists; [connectedHost] and [connection] are null with nothing connected. A failed tunnel list is
 * said in place of the tunnel hosts and leaves the hosts added by address. [onAddHost] returns why a host could not be added, or null
 * when it was; null here hides the add button. [onSignIn] null hides the sign-in row (nothing to start it from).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HostSheet(
    catalog: HostCatalog,
    connectedHost: HostRef?,
    connection: ConnState?,
    onDismiss: () -> Unit,
    onRefresh: () -> Unit,
    onSwitch: (HostRef) -> Unit,
    onDisconnect: () -> Unit,
    onManageHosts: () -> Unit,
    modifier: Modifier = Modifier,
    onAddHost: (suspend (name: String, address: String, token: String) -> String?)? = null,
    onSignIn: (() -> Unit)? = null,
    /** All currently connected hosts with their connection states; defaults to [connectedHost] paired with [connection]. */
    connectedHosts: List<Pair<HostRef, ConnState?>> = emptyList(),
    /** Connects an additional host concurrently; falls back to [onSwitch] when null. */
    onConnectHost: ((HostRef) -> Unit)? = null,
    /** Disconnects a specific host by id; falls back to [onDisconnect] when null. */
    onDisconnectHost: ((String) -> Unit)? = null,
    /** Connects to the built-in interactive demo workspace. */
    onTryDemo: (() -> Unit)? = null,
    /** Per-host controls drawn inside each connected host's card (the automations master switch, its notification switches); nothing by default. */
    hostControls: @Composable (HostRef) -> Unit = {},
    /** Changes a saved direct host in place (null token = keep it): returns why not, or null when saved. Null hides the edit action. */
    onEditHost: (suspend (DirectHost, String, String, String?) -> String?)? = null,
    /** Whether a token is saved for the direct host with that id, for the edit form to say so. */
    hasToken: suspend (String) -> Boolean = { false },
) {
    var adding by rememberSaveable { mutableStateOf(false) }
    var editingId by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { onRefresh() }
    val activeHosts: List<Pair<HostRef, ConnState?>> = when {
        connectedHosts.isNotEmpty() -> connectedHosts
        connectedHost != null -> listOf(connectedHost to connection)
        else -> emptyList()
    }
    val connectedIds = activeHosts.map { it.first.id }.toSet()
    val others = otherHosts(catalog, connectedIds)
    val card = MaterialTheme.colorScheme.surfaceContainerHigh
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    // A tap that ends the sheet slides it away as a swipe or the scrim does, and only then takes it out of the composition.
    val close: () -> Unit = { scope.launch { sheetState.hide() }.invokeOnCompletion { if (!sheetState.isVisible) onDismiss() } }
    // With a host connected and no sign-in to see its tunnel hosts, the sheet says why there are none, rather than leave the person to guess.
    val hasConnected = activeHosts.isNotEmpty()
    val signInHint = hasConnected && catalog.list == HostList.NotSignedIn && onSignIn == null
    // With more than one account signed in, each tunnel host says whose it is; an account that is signed out or failed says so on its own.
    val showAccounts = catalog.accounts.count { it.signedIn } > 1
    val accountProblems = catalog.accounts.filter { it.problem != null }
    val signedOutHosts = catalog.signedOutHosts.filter { it.tunnel.tunnelId !in connectedIds }
    val listing = others.isNotEmpty() || signInHint || catalog.list is HostList.Loading || catalog.list is HostList.Failed || catalog.list == HostList.Empty ||
        accountProblems.isNotEmpty() || signedOutHosts.isNotEmpty()
    val pickHost: (HostRef) -> Unit = onConnectHost ?: onSwitch
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        // The handle is itself a control (it expands and collapses the sheet), so it is drawn wide enough to be a 48 dp target.
        dragHandle = { BottomSheetDefaults.DragHandle(width = 48.dp) },
        // The sheet reaches under the navigation bar; the content below keeps clear of it, so nothing sits behind the gesture bar.
        contentWindowInsets = { WindowInsets(0, 0, 0, 0) },
        modifier = modifier.testTag("host_sheet"),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(horizontal = 24.dp).padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Hosts", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f).semantics { heading() })
                IconButton(onClick = onRefresh, modifier = Modifier.testTag("refresh_hosts")) { Icon(AppIcons.Refresh, contentDescription = "Refresh hosts") }
            }
            if (activeHosts.size > 1) SectionHeader("Connected (${activeHosts.size})")
            activeHosts.forEach { (host, conn) ->
                val disconnectOne: () -> Unit = {
                    if (onDisconnectHost != null) onDisconnectHost(host.id) else onDisconnect()
                    if (activeHosts.size <= 1) close()
                }
                // With more than one connected, the one shown is marked, and a tap on another brings it to the front without reconnecting.
                val shown = host.id == connectedHost?.id
                val focus: (() -> Unit)? = if (activeHosts.size > 1 && !shown) ({ pickHost(host); close() }) else null
                ConnectedCard(host, conn, disconnectOne, color = card, onFocus = focus, shown = shown && activeHosts.size > 1, controls = { hostControls(host) })
            }
            // The heading is drawn only with something under it; with a host connected and nothing else to show, a plain line says so.
            if (listing) Column(verticalArrangement = Arrangement.spacedBy(Design.Gap)) {
                if (hasConnected) SectionHeader("Other hosts")
                when (val list = catalog.list) {
                    HostList.Loading -> Busy("Looking for hosts…", Modifier.padding(8.dp).testTag("hosts_loading"))
                    is HostList.Failed -> ErrorText(list.message, Modifier.padding(horizontal = 16.dp, vertical = 8.dp).testTag("hosts_error"))
                    HostList.Empty -> {
                        EmptyHostsNote(catalog.signedInAs, Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                        NewToThis(Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                    }
                    is HostList.Loaded, HostList.NotSignedIn -> {}
                }
                accountProblems.forEach { account ->
                    Text(
                        "${account.login ?: "GitHub"}: ${account.problem}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (account.signedIn) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp).testTag("account_problem_${account.login}"),
                    )
                }
                if (signInHint) {
                    Text(
                        "Not signed in to GitHub, so your VS Code hosts are not listed. Disconnect from this host, then sign in from Settings.",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).testTag("sign_in_hint"),
                    )
                }
                others.forEachIndexed { index, other ->
                    val shape = connectedShape(index, others.size)
                    when (other) {
                        is OtherHost.Tunnel -> HostRow(other.entry, shape, { pickHost(HostRef.Tunnel(it)); close() }, color = card, showAccount = showAccounts)
                        is OtherHost.Direct -> DirectRow(
                            other.entry, shape, { pickHost(HostRef.Direct(it)); close() }, onRemove = null, color = card,
                            onEdit = onEditHost?.let { { editingId = other.entry.host.id } },
                        )
                    }
                }
                if (signedOutHosts.isNotEmpty()) {
                    SectionHeader("Signed out")
                    signedOutHosts.forEachIndexed { index, entry -> SignedOutHostRow(entry, connectedShape(index, signedOutHosts.size), color = card) }
                }
            } else if (hasConnected && !(catalog.list == HostList.NotSignedIn && onSignIn != null)) {
                Text("No other hosts.", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).testTag("no_other_hosts"))
            }
            if (onAddHost != null) {
                OutlinedButton(onClick = { adding = true }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("add_host")) {
                    Icon(AppIcons.Add, contentDescription = null, modifier = Modifier.padding(end = 8.dp))
                    Text("Add a host by address")
                }
            }
            if (onTryDemo != null && catalog.direct.none { it.host.url == DemoAhpHost.URL }) {
                OutlinedButton(
                    onClick = { onTryDemo(); close() },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("try_demo_from_hosts"),
                ) {
                    Text("Try demo workspace")
                }
            }
            if (catalog.list == HostList.NotSignedIn && onSignIn != null) {
                TileCard(
                    onClick = onSignIn,
                    onClickLabel = "Sign in with GitHub",
                    color = card,
                    modifier = Modifier.heightIn(min = 56.dp).testTag("sign_in_from_hosts"),
                ) {
                    Text("Sign in with GitHub to see your VS Code hosts", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(horizontal = 16.dp, vertical = 16.dp))
                }
            }
            TextButton(onClick = { onManageHosts(); close() }, modifier = Modifier.align(Alignment.End).heightIn(min = 48.dp).testTag("manage_hosts")) { Text("Manage hosts") }
        }
    }
    if (adding && onAddHost != null) {
        AddHostDialog(onDismiss = { adding = false }, onAdd = onAddHost, onAdded = { adding = false })
    }
    val editing = editingId?.let { id -> catalog.direct.firstOrNull { it.host.id == id }?.host }
    if (editing != null && onEditHost != null) {
        EditHostDialog(editing, hasToken, onDismiss = { editingId = null }, onSave = onEditHost, onSaved = { editingId = null })
    }
}

/**
 * A host connected to now, and the way to leave it without picking another. With several connected, [shown] marks the one the app
 * shows, and [onFocus], given for each of the others, brings that one to the front: its sessions, terminals and automations.
 */
@Composable
internal fun ConnectedCard(
    host: HostRef,
    connection: ConnState?,
    onDisconnect: () -> Unit,
    color: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    onFocus: (() -> Unit)? = null,
    shown: Boolean = false,
    controls: @Composable () -> Unit = {},
) {
    TileCard(color = color, onClick = onFocus, onClickLabel = onFocus?.let { "Show ${host.name}" }, modifier = Modifier.testTag("connected_host")) {
        Column {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(AppIcons.Host, contentDescription = null)
                Column(Modifier.weight(1f)) {
                    Text(host.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (connection != null) ConnectionLine(connection, address = ConnectionTrouble.addressOf(host))
                    if (shown) Text("Shown now", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary, modifier = Modifier.testTag("connected_host_shown"))
                }
                TextButton(onClick = onDisconnect, modifier = Modifier.heightIn(min = 48.dp).testTag("disconnect")) { Text("Disconnect") }
            }
            // Settings for this host alone (the automations master switch, its notification switches), bound to it whichever host is shown.
            controls()
        }
    }
}

@Composable
internal fun HostRow(
    entry: HostEntry,
    shape: Shape,
    onConnect: (TunnelInfo) -> Unit,
    color: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    /** Says which GitHub account the host belongs to: only with more than one signed in. */
    showAccount: Boolean = false,
) {
    val tunnel = entry.tunnel
    TileCard(
        shape = shape,
        onClick = { onConnect(tunnel) },
        onClickLabel = "Connect to ${tunnel.name}",
        color = color,
        modifier = Modifier.heightIn(min = 56.dp).testTag("host_${tunnel.tunnelId}"),
    ) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(tunnel.name, style = MaterialTheme.typography.titleSmall)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                // Decorative: the word next to it carries the meaning, so colour is never the only cue.
                Box(
                    Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(if (tunnel.isOnline) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline)
                        .clearAndSetSemantics {},
                )
                Text(
                    buildString {
                        append(if (tunnel.isOnline) "Online" else "Offline")
                        append(" · v").append(tunnel.protocolVersion)
                        if (entry.isLastUsed) append(" · last used")
                        if (showAccount && entry.account != null) append(" · ").append(entry.account)
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (!tunnel.isOnline) Text("VS Code is not connected. Try anyway, or turn on Remote Tunnel Access there.", style = MaterialTheme.typography.bodySmall)
        }
    }
}

/**
 * A tunnel host of a GitHub account that is signed out: listed so it does not silently vanish, but not connectable until that account is
 * signed in again (or removed, which takes it away). Nothing about it is tappable.
 */
@Composable
internal fun SignedOutHostRow(entry: HostEntry, shape: Shape, color: Color = MaterialTheme.colorScheme.surfaceContainerLow) {
    TileCard(shape = shape, color = color, modifier = Modifier.heightIn(min = 56.dp).semantics(mergeDescendants = true) {}.testTag("signed_out_host_${entry.tunnel.tunnelId}")) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(entry.tunnel.name, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                "${entry.account ?: "Its account"} is signed out. Sign in again in Settings to connect.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * A host added by address: its name and where it is, with a way to connect to it when [onConnect] is given, to change it when [onEdit]
 * is, and to take it away when [onRemove] is. [connected] marks the one this phone is connected to now.
 */
@Composable
internal fun DirectRow(
    entry: DirectEntry,
    shape: Shape,
    onConnect: ((DirectHost) -> Unit)?,
    onRemove: (() -> Unit)?,
    color: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    connected: Boolean = false,
    onEdit: (() -> Unit)? = null,
) {
    val host = entry.host
    TileCard(
        shape = shape,
        onClick = onConnect?.let { connect -> { connect(host) } },
        onClickLabel = "Connect to ${host.name}",
        color = color,
        modifier = Modifier.heightIn(min = 56.dp).testTag("direct_${host.id}"),
    ) {
        Row(modifier = Modifier.padding(start = 16.dp, end = if (onRemove != null || onEdit != null) 4.dp else 16.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(host.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    buildString {
                        append(host.url.substringAfter("://"))
                        if (host.url.startsWith("ws://")) append(" · not encrypted")
                        if (connected) append(" · connected")
                        if (entry.isLastUsed) append(" · last used")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (onEdit != null) {
                IconButton(onClick = onEdit, modifier = Modifier.size(48.dp).testTag("edit_${host.id}")) {
                    Icon(AppIcons.Edit, contentDescription = "Edit ${host.name}")
                }
            }
            if (onRemove != null) {
                IconButton(onClick = onRemove, modifier = Modifier.size(48.dp).testTag("remove_${host.id}")) {
                    Icon(AppIcons.Clear, contentDescription = "Remove ${host.name}")
                }
            }
        }
    }
}

/**
 * Said when the account's tunnel listing is empty: the conditions a tunnel must meet to be listed, and the account searched when known. It
 * names conditions rather than a cause, because the app cannot tell the causes apart ([EmptyDiscovery]).
 */
@Composable
private fun EmptyHostsNote(signedInAs: String?, modifier: Modifier = Modifier) {
    Column(modifier = modifier.semantics(mergeDescendants = true) {}.testTag("hosts_empty"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(EmptyDiscovery.HEADLINE, style = MaterialTheme.typography.bodyMedium)
        Text(EmptyDiscovery.LEAD, style = MaterialTheme.typography.bodyMedium)
        EmptyDiscovery.conditions(signedInAs).forEachIndexed { index, line ->
            Text("•  $line", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("hosts_empty_condition_$index"))
        }
    }
}

/**
 * Asks for a host's address and token. [onAdd] says why it could not be added, or null when it was; the token is never shown, never kept
 * in the saved state of the screen, and is dropped from here as soon as the dialog closes.
 */
@Composable
internal fun AddHostDialog(onDismiss: () -> Unit, onAdd: suspend (String, String, String) -> String?, onAdded: () -> Unit) {
    HostFormDialog(editing = null, tokenSet = false, onDismiss = onDismiss, onSave = { name, address, token -> onAdd(name, address, token.orEmpty()) }, onSaved = onAdded)
}

/**
 * The same form as [AddHostDialog], filled in with [host]'s name and address, to change that saved host in place. The saved token is
 * never shown: [hasToken] says whether one is set, a token typed here replaces it, and leaving the field empty keeps it. [onSave] gets
 * null for an untouched token and says why the change could not be saved, or null when it was.
 */
@Composable
internal fun EditHostDialog(
    host: DirectHost,
    hasToken: suspend (String) -> Boolean,
    onDismiss: () -> Unit,
    onSave: suspend (DirectHost, String, String, String?) -> String?,
    onSaved: () -> Unit,
) {
    var tokenSet by remember(host.id) { mutableStateOf(false) }
    LaunchedEffect(host.id) { tokenSet = hasToken(host.id) }
    HostFormDialog(editing = host, tokenSet = tokenSet, onDismiss = onDismiss, onSave = { name, address, token -> onSave(host, name, address, token) }, onSaved = onSaved)
}

/** The add form, or with [editing] the edit form of that host. [onSave] gets the token typed, or null for none typed. */
@Composable
private fun HostFormDialog(
    editing: DirectHost?,
    tokenSet: Boolean,
    onDismiss: () -> Unit,
    onSave: suspend (String, String, String?) -> String?,
    onSaved: () -> Unit,
) {
    var name by rememberSaveable(editing?.id) { mutableStateOf(editing?.name.orEmpty()) }
    var address by rememberSaveable(editing?.id) { mutableStateOf(editing?.url.orEmpty()) }
    var token by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        modifier = Modifier.testTag(if (editing == null) "add_host_dialog" else "edit_host_dialog"),
        title = { Text(if (editing == null) "Add a host" else "Edit “${editing.name}”") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "For a host that listens on its own address, such as ahpd. Use the address of the machine it runs on, with the port (${HostAddress.DEFAULT_PORT} unless you changed it). " +
                        "A ws:// address is not encrypted, so it is only accepted for this phone or a private network address.",
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedTextField(
                    value = address, onValueChange = { address = it; error = null }, label = { Text("Address") }, singleLine = true,
                    placeholder = { Text("192.168.1.20:${HostAddress.DEFAULT_PORT}") },
                    // What will be saved and connected to, when that is not exactly what was typed (a bare host gains ws:// and the port).
                    supportingText = HostAddress.finalAddress(address)?.let { final ->
                        { Text("Will connect to $final", modifier = Modifier.testTag("add_host_final_address")) }
                    },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth().testTag("add_host_address"),
                )
                OutlinedTextField(
                    value = name, onValueChange = { name = it }, label = { Text("Name (optional)") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("add_host_name"),
                )
                OutlinedTextField(
                    value = token, onValueChange = { token = it; error = null }, label = { Text("Connection token") }, singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    supportingText = editing?.let {
                        {
                            Text(
                                if (tokenSet) "A token is set. Type a new one to replace it, or leave this empty to keep it." else "No token is set. Type one if the host asks for it.",
                                modifier = Modifier.testTag("edit_host_token_status"),
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth().testTag("add_host_token"),
                )
                error?.let { ErrorText(it, Modifier.testTag("add_host_error")) }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy && address.isNotBlank(),
                onClick = {
                    busy = true
                    scope.launch {
                        val problem = onSave(name, address, token.takeIf { it.isNotBlank() })
                        busy = false
                        if (problem == null) {
                            token = ""
                            onSaved()
                        } else {
                            error = problem
                        }
                    }
                },
                modifier = Modifier.heightIn(min = 48.dp).testTag("add_host_confirm"),
            ) { Text(if (editing == null) "Add" else "Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp).testTag("add_host_cancel")) { Text("Cancel") } },
    )
}
