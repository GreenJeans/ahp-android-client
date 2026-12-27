package dev.ahpclient.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ahpclient.platform.Instant
import dev.ahpclient.platform.instantNow
import dev.ahpclient.state.ActivityState
import dev.ahpclient.state.AskCard
import dev.ahpclient.state.AskLine
import dev.ahpclient.state.AskProgress
import dev.ahpclient.state.AskText
import dev.ahpclient.state.AskWay
import dev.ahpclient.state.ConnState
import dev.ahpclient.state.GateDecision
import dev.ahpclient.state.Inbox
import dev.ahpclient.state.InboxItem
import dev.ahpclient.state.InteractResult
import dev.ahpclient.state.ManageMessages
import dev.ahpclient.state.ManageResult
import dev.ahpclient.state.NeedsYouCopy
import dev.ahpclient.state.RequestRead
import dev.ahpclient.state.SessionFilter
import kotlinx.coroutines.launch

/**
 * Where you are needed, in one place: the sessions waiting on you (what they ask, and for a single tool call that fits the card, or that you
 * have opened to read, the buttons to decide it, an approval behind the phone's device check as everywhere else), and the ones that finished
 * on their own and that you have not read. Tapping a session opens it. [details] holds what each waiting session was read to be waiting for;
 * a session with no words yet, or none, still has a way to open it. The buttons to decide exist only when [canDecide] (the app may act for you); the buttons to mark
 * sessions read only when [manage] is given. While [stale], the list is only what the phone saved last time: it says so, and nothing in it
 * can be decided or marked read, since the host may no longer have those sessions.
 */
@Composable
fun InboxScreen(
    inbox: Inbox,
    details: Map<String, RequestRead?>,
    onBack: () -> Unit,
    onOpen: (String) -> Unit,
    canDecide: Boolean,
    onDecide: suspend (GateDecision, onSending: () -> Unit) -> InteractResult,
    manage: ManageActionsUi?,
    modifier: Modifier = Modifier,
    stale: Boolean = false,
    /** Why nothing can be decided now, by host, for the hosts where that is so (see [AskText.offline]). */
    offline: Map<String, String> = emptyMap(),
    /** Reads one session's request again, when what the card showed turned out not to be what is asked. */
    onReread: suspend (InboxItem) -> Unit = {},
    now: Instant = instantNow(),
    /** "Show host on sessions": each card says which host its session is on. Off, the cards are as they always were. */
    showHost: Boolean = false,
    /** Whether every connected host is online and has sent its own list. Until then an empty inbox says so, not that there are no gates. */
    gatesKnown: Boolean = true,
) {
    val scope = rememberCoroutineScope()
    var notice by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    ScreenScaffold(
        title = "Inbox",
        onBack = onBack,
        titleTag = "inbox_title",
        modifier = modifier,
        actions = { if (stale) UpdatingChip(Modifier.padding(end = 8.dp)) },
    ) {
        if (inbox.isEmpty) {
            EmptyState(
                AppIcons.InboxDuo,
                if (gatesKnown) NeedsYouCopy.gates(0) else NeedsYouCopy.GATES_UNKNOWN,
                modifier = Modifier.testTag("inbox_empty"),
                body = "Sessions that wait for you, and recent ones you have not read, show up here.",
            )
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize().testTag("inbox_list"),
                contentPadding = PaddingValues(horizontal = Design.ScreenPadding, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (notice != null) item(key = "notice") { ManageNotice(notice, "inbox_notice") }
                if (inbox.waiting.isNotEmpty()) {
                    item(key = "waiting_header") {
                        Column {
                            SectionHeader(NeedsYouCopy.gates(inbox.gateCount), Modifier.testTag("inbox_waiting_header"))
                            inbox.orderText?.let {
                                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("inbox_order"))
                            }
                        }
                    }
                    items(inbox.waiting, key = { "w:" + it.row.resource }) { item ->
                        WaitingCard(
                            item = item,
                            read = details[item.row.resource],
                            loaded = details.containsKey(item.row.resource),
                            now = now,
                            canDecide = canDecide,
                            offline = item.row.hostId?.let(offline::get) ?: if (stale) AskText.offline(ConnState.Online, stale = true) else null,
                            onOpen = onOpen,
                            onDecide = onDecide,
                            onReread = onReread,
                            showHost = showHost,
                        )
                    }
                }
                if (inbox.finished.isNotEmpty()) {
                    item(key = "finished_header") {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            SectionHeader("Finished, not read", Modifier.weight(1f).testTag("inbox_finished_header"))
                            if (manage != null && inbox.finished.size > 1) {
                                TextButton(
                                    enabled = !busy && !stale,
                                    onClick = {
                                        scope.launch {
                                            busy = true
                                            notice = null
                                            // One after the other: a refusal stops the rest and is said, so nothing is half done unseen.
                                            for (finished in inbox.finished) {
                                                val result = manage.setRead(finished.row.resource, true)
                                                if (result !is ManageResult.Done) {
                                                    notice = ManageMessages.describe(result)
                                                    break
                                                }
                                            }
                                            busy = false
                                        }
                                    },
                                    modifier = Modifier.heightIn(min = 48.dp).testTag("inbox_mark_all"),
                                ) { Text("Mark all read") }
                            }
                        }
                    }
                    items(inbox.finished, key = { "f:" + it.row.resource }) { item -> FinishedCard(item, manage, stale, onOpen, showHost) }
                }
            }
        }
    }
}

/** The part of a finished card that opens the session: the state, the title and when, and what it did. One item for a screen reader. */
@Composable
private fun CardHeader(item: InboxItem, second: String?, onOpen: (String) -> Unit, modifier: Modifier = Modifier, showHost: Boolean = false) {
    val row = item.row
    val host = row.hostName?.takeIf { showHost }
    val spoken = listOfNotNull(row.title, host?.let { "host $it" }, second, row.whenText.ifEmpty { null }).joinToString(". ")
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clickable(onClickLabel = "Open session", role = Role.Button) { onOpen(row.resource) }
            .padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 8.dp)
            .semantics(mergeDescendants = true) { contentDescription = spoken }.testTag("inbox_header"),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            StateMark(row.state, unread = !row.isRead)
            Text(row.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            if (row.whenText.isNotEmpty()) Text(row.whenText, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (host != null) HostLine(host)
        if (second != null) Text(second, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/**
 * One session that waits on the person, its parts always in the same order: the ask, where it comes from, how long it has waited, what it
 * blocks, the request itself, and the choices. The card goes when the host's list no longer has the session waiting, never because of a tap.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WaitingCard(
    item: InboxItem,
    read: RequestRead?,
    loaded: Boolean,
    now: Instant,
    canDecide: Boolean,
    /** Why nothing can be decided on this session's host now, or null when it can. */
    offline: String?,
    onOpen: (String) -> Unit,
    onDecide: suspend (GateDecision, onSending: () -> Unit) -> InteractResult,
    onReread: suspend (InboxItem) -> Unit,
    showHost: Boolean,
) {
    val scope = rememberCoroutineScope()
    val row = item.row
    val ask = read?.ask
    val here = ask?.way as? AskWay.Here
    var expanded by rememberSaveable(row.resource, here?.toolCallId) { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    // What became of the last decision, and the call it was about: a new request on the same card starts clean.
    var progress by remember { mutableStateOf<AskProgress?>(null) }
    var decidedCall by remember { mutableStateOf<String?>(null) }
    val said = progress?.takeIf { ask == null || here?.toolCallId == decidedCall }
    val whole = ask == null || ask.fits || expanded

    TileCard(shape = RoundedCornerShape(16.dp), modifier = Modifier.testTag("inbox_waiting")) {
        AskHeader(item, ask, loaded, now, onOpen, showHost)
        Column(
            modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            // Never cut: what does not fit is not shown in part, it is behind "Read to decide".
            if (ask != null && whole) ask.details.forEach { AskDetail(it) }
            if (expanded) {
                read?.readAt?.let { Text(AskText.readAt(it), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("inbox_read_at")) }
            }
            val note = when {
                offline != null -> offline
                loaded && ask == null -> AskText.COULD_NOT_READ.takeIf { said?.settled != true }
                here != null && !canDecide -> AskText.ACTING_IS_OFF
                else -> when (val way = ask?.way) {
                    is AskWay.InSession -> way.reason
                    is AskWay.Desk -> AskText.desk(way.reason)
                    else -> null
                }
            }
            if (note != null) Text(note, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("inbox_note"))
            said?.let {
                Text(it.text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("inbox_said").semantics { liveRegion = LiveRegionMode.Polite })
            }
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                when {
                    here != null && canDecide && said?.settled == true -> Unit
                    here != null && canDecide && !whole ->
                        Button(onClick = { expanded = true }, modifier = Modifier.heightIn(min = 48.dp).testTag("inbox_read")) { Text(AskText.READ_TO_DECIDE) }
                    here != null && canDecide -> here.choices.forEach { choice ->
                        val decide = {
                            scope.launch {
                                busy = true
                                decidedCall = here.toolCallId
                                progress = AskProgress.Checking
                                val result = onDecide(GateDecision(here.chat, here.toolCallId, choice.approves, choice.optionId, here.seen)) { progress = AskProgress.Sending }
                                val outcome = AskProgress.of(choice.approves, result)
                                progress = outcome
                                if (outcome.reread) onReread(item)
                                busy = false
                            }
                            Unit
                        }
                        val tag = if (choice.optionId == null) (if (choice.approves) "inbox_approve" else "inbox_deny") else "inbox_option"
                        val enabled = !busy && offline == null
                        if (choice.approves) {
                            Button(onClick = decide, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp).testTag(tag)) { Text(choice.label) }
                        } else {
                            OutlinedButton(onClick = decide, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp).testTag(tag)) { Text(choice.label) }
                        }
                    }
                    // A question, several things at once, a request that could not be read, or a phone that may not act: the session shows it all.
                    loaded || !canDecide -> {
                        val label = (ask?.way as? AskWay.InSession)?.button ?: "Open session"
                        OutlinedButton(onClick = { onOpen(row.resource) }, modifier = Modifier.heightIn(min = 48.dp).testTag("inbox_open")) { Text(label) }
                    }
                }
                if (ask != null) {
                    TextButton(onClick = { expanded = !expanded }, modifier = Modifier.heightIn(min = 48.dp).testTag("inbox_full")) { Text(if (expanded) "Show less" else "Full request") }
                    if (expanded && here != null && canDecide) {
                        TextButton(onClick = { onOpen(row.resource) }, modifier = Modifier.heightIn(min = 48.dp).testTag("inbox_open")) { Text("Open session") }
                    }
                }
            }
        }
    }
}

/** The fixed first four lines of a waiting card: the ask, where it comes from, how long it has waited, and what it blocks. Opens the session. */
@Composable
private fun AskHeader(item: InboxItem, ask: AskCard?, loaded: Boolean, now: Instant, onOpen: (String) -> Unit, showHost: Boolean) {
    val row = item.row
    val headline = ask?.ask ?: if (loaded) row.title else AskText.NOT_READ_YET
    val host = row.hostName?.takeIf { showHost }
    val agent = row.provider.takeIf { it.isNotBlank() }?.let(SessionFilter::harnessLabel)
    val source = listOfNotNull(row.title, ask?.chatTitle, row.workspace ?: row.subtitle, agent).joinToString(" · ")
    val age = AskText.age(item.waitingSince, now)
    val blocks = AskText.blocks(item.blocks)
    val spoken = listOfNotNull(headline, "From $source", host?.let { "host $it" }, age, blocks).joinToString(". ")
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClickLabel = "Open session", role = Role.Button) { onOpen(row.resource) }
            .padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 8.dp)
            .semantics(mergeDescendants = true) { contentDescription = spoken }.testTag("inbox_header"),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            StateMark(row.state, unread = !row.isRead)
            // Short enough for one line on most phones; on a narrow one, or with large text, it wraps rather than being cut.
            Text(headline, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f).testTag("inbox_ask"))
        }
        val quiet = MaterialTheme.colorScheme.onSurfaceVariant
        Text(source, style = MaterialTheme.typography.bodySmall, color = quiet, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("inbox_source"))
        if (host != null) HostLine(host)
        Text(age, style = MaterialTheme.typography.bodySmall, color = quiet, modifier = Modifier.testTag("inbox_age"))
        Text(blocks, style = MaterialTheme.typography.bodySmall, color = quiet, modifier = Modifier.testTag("inbox_blocks"))
    }
}

@Composable
private fun AskDetail(line: AskLine) {
    Column(modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}.testTag("inbox_detail")) {
        Text(line.label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(line.text, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun HostLine(host: String) {
    Text(
        host,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.primary,
        maxLines = 1,
        overflow = TextOverflow.MiddleEllipsis,
        modifier = Modifier.testTag("inbox_host"),
    )
}

@Composable
private fun FinishedCard(item: InboxItem, manage: ManageActionsUi?, stale: Boolean, onOpen: (String) -> Unit, showHost: Boolean = false) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var problem by remember(item.stamp) { mutableStateOf<String?>(null) }
    val row = item.row
    val result = if (row.state == ActivityState.ERROR) "Failed" else "Finished"
    val second = listOfNotNull(result, row.subtitle, row.changes?.text).joinToString(" · ")
    TileCard(shape = RoundedCornerShape(16.dp), modifier = Modifier.testTag("inbox_finished")) {
        CardHeader(item, second = second, onOpen = onOpen, showHost = showHost)
        if (manage != null) {
            TextButton(
                enabled = !busy && !stale,
                onClick = {
                    scope.launch {
                        busy = true
                        val done = manage.setRead(row.resource, true)
                        problem = if (done is ManageResult.Done) null else ManageMessages.describe(done)
                        busy = false
                    }
                },
                modifier = Modifier.padding(start = 8.dp, bottom = 4.dp).heightIn(min = 48.dp).testTag("inbox_mark_read"),
            ) { Text("Mark read") }
        }
        problem?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp).testTag("inbox_problem")) }
    }
}
