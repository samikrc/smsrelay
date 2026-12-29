package com.samikrc.smsrelay

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.ContactsContract
import android.provider.Settings as AndroidSettings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.Image
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedIconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.key
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.samikrc.smsrelay.core.PhoneNumber
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Single activity hosting the app's one screen (spec §5) with two tabs:
 * Settings and History.
 *
 * The Settings tab doubles as the permission-onboarding surface: since the app
 * is useless without RECEIVE_SMS/SEND_SMS and quietly unreliable without the
 * battery-optimization exemption, those prompts are surfaced inline rather than
 * in a separate wizard.
 */
class MainActivity : ComponentActivity() {

    private val repo by lazy { SettingsRepository(applicationContext) }

    /** Inflates the Compose UI and starts the relay service on first launch. */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lifecycleScope.launch {
            if (repo.current().serviceEnabled) {
                RelayService.start(applicationContext)
            }
        }
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    // Survives config changes (rotation) so the splash never replays.
                    var showSplash by rememberSaveable { mutableStateOf(true) }
                    LaunchedEffect(Unit) {
                        delay(SPLASH_DURATION_MILLIS)
                        showSplash = false
                    }
                    if (showSplash) SplashContent() else RelayApp(repo)
                }
            }
        }
    }
}

/** How long the branded splash stays up before the main UI appears. */
private const val SPLASH_DURATION_MILLIS = 2000L

/**
 * Branded splash: launcher artwork and the app name on the icon's background
 * color, visually continuing the Android 12+ system splash (theme attrs in
 * themes.xml) for a seamless cold start.
 */
@Composable
fun SplashContent() {
    // The Android 12+ system splash cannot be disabled; instead the icon is
    // rendered here at the same size and position the OS uses (288dp, exact
    // center) so the hand-off is invisible — only the text fades in.
    val textAlpha = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        delay(300)
        textAlpha.animateTo(1f, animationSpec = tween(durationMillis = 400))
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(colorResource(R.color.ic_launcher_background)),
    ) {
        Image(
            painter = painterResource(R.drawable.ic_launcher_foreground),
            contentDescription = null,
            modifier = Modifier.size(288.dp).align(Alignment.Center),
        )
        Text(
            "SMS Relay",
            style = MaterialTheme.typography.headlineMedium,
            color = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier
                .align(Alignment.Center)
                .offset(y = 200.dp)
                .alpha(textAlpha.value),
        )
    }
}

private enum class Tab(val label: String) {
    SETTINGS("Settings"),
    HISTORY("History"),
    PATTERN("Pattern"),
}

/**
 * Root composable: tab row plus the active tab's content.
 *
 * @param repo settings repository shared across tabs
 */
@Composable
fun RelayApp(repo: SettingsRepository) {
    var tab by remember { mutableStateOf(Tab.SETTINGS) }
    // Back from History/Pattern returns to Settings instead of exiting the app
    // (spec §5); Back on Settings itself keeps the default exit behavior.
    BackHandler(enabled = tab != Tab.SETTINGS) { tab = Tab.SETTINGS }
    Scaffold { padding ->
        Column(modifier = Modifier.padding(padding)) {
            TabRow(selectedTabIndex = tab.ordinal) {
                Tab.entries.forEach { t ->
                    Tab(
                        selected = tab == t,
                        onClick = { tab = t },
                        text = { Text(t.label) },
                    )
                }
            }
            when (tab) {
                Tab.SETTINGS -> SettingsTab(repo, onOpenPatternTab = { tab = Tab.PATTERN })
                Tab.HISTORY -> HistoryTab()
                Tab.PATTERN -> PatternTab(repo)
            }
        }
    }
}

/**
 * Settings tab (spec §5): service toggle, whitelist management, trigger
 * keyword, window duration, OTP pattern list, permission status.
 *
 * @param repo settings repository used for all reads and writes
 * @param onOpenPatternTab switches to the Pattern tab — the only route to
 *        adding a new detection pattern (spec §4.3)
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsTab(repo: SettingsRepository, onOpenPatternTab: () -> Unit) {
    val scope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current
    var loaded by remember { mutableStateOf<Settings?>(null) }
    val settings = loaded ?: Settings()
    var verificationTarget by remember { mutableStateOf<WhitelistEntry?>(null) }
    val provenSenders by repo.provenSenders.collectAsStateWithLifecycle(emptySet())

    LaunchedEffect(Unit) {
        repo.settings.collectLatest { loaded = it }
    }

    PermissionOnboarding()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Relay service", modifier = Modifier.weight(1f))
            Switch(
                checked = settings.serviceEnabled,
                onCheckedChange = { enabled ->
                    scope.launch {
                        repo.setServiceEnabled(enabled)
                        if (enabled) {
                            RelayService.start(context)
                        } else {
                            RelayController.instance.onServiceDisabled(context)
                            RelayService.stop(context)
                        }
                    }
                },
            )
        }

        HorizontalDivider()
        Text("Whitelisted numbers", style = MaterialTheme.typography.titleMedium)
        Text(
            "Only these numbers can open a relay window. Entries come from your contacts, " +
                "never typed — a mistyped digit could misdirect an OTP.",
            style = MaterialTheme.typography.bodySmall,
        )
        // Android exposes no API to detect whether RCS is actually enabled —
        // the IMS APIs report carrier-IMS state, not Google Messages' over-the-top
        // RCS, and are permission-locked regardless. So instead of detection, the
        // warning stays up until the user explicitly confirms they complied (spec §2.2).
        if (!settings.rcsWarningDismissed) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Triggers must arrive as plain SMS — apps cannot read RCS chat messages (Google Messages " +
                            "chat features). On THIS phone: Google Messages → " +
                            "Settings → RCS chats → off. Senders then fall back to SMS automatically.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    OutlinedButton(onClick = { scope.launch { repo.dismissRcsWarning() } }) {
                        Text("Done — RCS is off on this phone")
                    }
                }
            }
        }
        var editContact by remember { mutableStateOf<WhitelistEntry?>(null) }
        val existingPatternIds = settings.otpPatterns.map { it.id }.toSet()
        settings.whitelist.sortedBy { it.number }.forEach { entry ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (entry.number !in provenSenders) {
                    OutlinedIconButton(onClick = { verificationTarget = entry }) {
                        Icon(Icons.Default.Check, contentDescription = "Verify")
                    }
                    Spacer(modifier = Modifier.width(4.dp))
                }
                Column(modifier = Modifier.weight(1f)) {
                    if (entry.name.isNotBlank()) {
                        Text(entry.name, style = MaterialTheme.typography.bodyMedium)
                        Text(
                            entry.number,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                        )
                    } else {
                        Text(entry.number, fontFamily = FontFamily.Monospace)
                    }
                    val assignedLabels = settings.otpPatterns
                        .filter { it.id in entry.subscribedPatternIds }
                        .map { it.label.ifBlank { "(unnamed)" } }
                    if (assignedLabels.isNotEmpty()) {
                        // Tonal pills, deliberately not button-shaped: these are
                        // tags showing assigned banks, not actions.
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            assignedLabels.forEach { label ->
                                Surface(
                                    color = MaterialTheme.colorScheme.secondaryContainer,
                                    shape = RoundedCornerShape(6.dp),
                                ) {
                                    Text(
                                        label,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                    )
                                }
                            }
                        }
                    } else {
                        Text(
                            "Edit to assign Bank OTP relay",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFFFF5252),
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
                OutlinedIconButton(onClick = { editContact = entry }) {
                    Icon(Icons.Default.Edit, contentDescription = "Edit subscriptions")
                }
                OutlinedIconButton(onClick = { scope.launch { repo.removeFromWhitelist(entry.number) } }) {
                    Icon(Icons.Default.Delete, contentDescription = "Delete contact")
                }
            }
        }
        editContact?.let { target ->
            ContactEditDialog(
                entry = target,
                patterns = settings.otpPatterns,
                onDismiss = { editContact = null },
                onSave = { ids ->
                    scope.launch { repo.setSubscriptions(target.number, ids) }
                    editContact = null
                },
            )
        }
        verificationTarget?.let { target ->
            key(target) {
                VerifyTriggerCard(
                    entry = target,
                    triggerKeyword = settings.triggerKeyword,
                    onClose = { verificationTarget = null },
                )
            }
        }
        // System contact picker: the returned row URI carries a temporary read
        // grant, so the number AND the display name can be read without
        // requesting READ_CONTACTS.
        val contactPicker = rememberLauncherForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) { result ->
            if (result.resultCode == Activity.RESULT_OK) {
                val picked = result.data?.data?.let { uri ->
                    context.contentResolver.query(
                        uri,
                        arrayOf(
                            ContactsContract.CommonDataKinds.Phone.NUMBER,
                            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                        ),
                        null, null, null,
                    )?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            (cursor.getString(0) ?: "") to (cursor.getString(1) ?: "")
                        } else null
                    }
                }
                if (picked != null && picked.first.isNotBlank()) {
                    scope.launch { repo.addToWhitelist(picked.first, picked.second) }
                }
            }
        }
        OutlinedButton(onClick = {
            contactPicker.launch(
                Intent(
                    Intent.ACTION_PICK,
                    ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                )
            )
        }) { Text("Pick from contacts") }

        HorizontalDivider()
        Text("Trigger keyword (case-insensitive)", style = MaterialTheme.typography.titleMedium)
        Text(
            "The exact message (case-insensitive) that opens a relay window.",
            style = MaterialTheme.typography.bodySmall,
        )
        // Keyed on "settings loaded" rather than on the stored value: keying on the
        // value would reset the field mid-edit every time the user's own keystroke
        // is persisted (the stored form is trimmed, so typing "OTP please" broke).
        var keyword by remember(loaded != null) { mutableStateOf(settings.triggerKeyword) }
        val keywordValid = SettingsRepository.isValidTriggerKeyword(keyword)
        OutlinedTextField(
            value = keyword,
            onValueChange = {
                keyword = it
                // Invalid input is shown but never saved — the previous valid
                // keyword stays in effect (spec §5).
                if (SettingsRepository.isValidTriggerKeyword(it)) {
                    scope.launch { repo.setTriggerKeyword(it) }
                }
            },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            isError = !keywordValid,
            supportingText = {
                if (!keywordValid) Text("Must be a single word — no spaces")
            },
        )

        Text("Window duration (minutes)", style = MaterialTheme.typography.titleMedium)
        Text(
            "How long a window stays open after a trigger. One OTP is relayed per window, " +
                "then it closes — a new OTP needs a new trigger.",
            style = MaterialTheme.typography.bodySmall,
        )
        var minutes by remember(loaded != null) {
            mutableStateOf((settings.windowDurationMillis / 60000).toString())
        }
        val minutesValid = minutes.toLongOrNull()
            ?.let { SettingsRepository.isValidWindowDuration(it * 60 * 1000) } == true
        OutlinedTextField(
            value = minutes,
            onValueChange = {
                minutes = it
                it.toLongOrNull()?.let { m ->
                    if (SettingsRepository.isValidWindowDuration(m * 60 * 1000)) {
                        scope.launch { repo.setWindowDuration(m * 60 * 1000) }
                    }
                }
            },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            isError = !minutesValid,
            supportingText = {
                if (!minutesValid) {
                    Text("Enter whole minutes between 2 and 14 (must be > 1 and < 15)")
                }
            },
        )

        HorizontalDivider()
        Text("OTP detection patterns", style = MaterialTheme.typography.titleMedium)
        Text(
            "A message is treated as an OTP when it matches any entry. Rows are read-only; " +
                "use the edit action for deliberate changes.",
            style = MaterialTheme.typography.bodySmall,
        )
        if (settings.otpPatterns.isEmpty()) {
            Text(
                "No patterns configured — no SMS will ever be detected as an OTP. " +
                    "Trigger acks warn the requester accordingly.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        // Index of the pattern being edited, null = no dialog open. Adding new
        // patterns happens only in the Pattern tab (spec §4.3).
        var patternDialog by remember { mutableStateOf<Int?>(null) }
        settings.otpPatterns.forEachIndexed { index, entry ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    if (entry.label.isNotBlank()) {
                        Text(entry.label, style = MaterialTheme.typography.bodyMedium)
                    }
                    Text(
                        entry.pattern,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                    )
                }
                OutlinedIconButton(onClick = { patternDialog = index }) {
                    Icon(Icons.Default.Edit, contentDescription = "Edit pattern")
                }
                OutlinedIconButton(onClick = { scope.launch { repo.removeOtpPattern(index) } }) {
                    Icon(Icons.Default.Delete, contentDescription = "Delete pattern")
                }
            }
        }
        OutlinedButton(onClick = onOpenPatternTab) { Text("Add pattern") }

        patternDialog?.let { index ->
            val editing = settings.otpPatterns.getOrNull(index)
            if (editing != null) {
                PatternEditDialog(
                    title = "Edit OTP pattern",
                    initialLabel = editing.label,
                    initialPattern = editing.pattern,
                    onDismiss = { patternDialog = null },
                    onSave = { label, pattern ->
                        scope.launch { repo.updateOtpPattern(index, label, pattern) }
                        patternDialog = null
                    },
                )
            } else {
                patternDialog = null
            }
        }

        EngineStatusCard()
    }
}

/**
 * Live status line: whether a window is currently open and when it expires.
 */
@Composable
fun EngineStatusCard() {
    // Reactive engine state — updates the instant an SMS changes it. The
    // per-second tick below only drives the countdown while a window is open.
    val state by RelayController.instance.stateFlow.collectAsStateWithLifecycle()
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(state) {
        if (state is com.samikrc.smsrelay.core.RelayEngine.State.WindowOpen) {
            while (true) {
                now = System.currentTimeMillis()
                kotlinx.coroutines.delay(1000)
            }
        }
    }
    val text = when (val s = state) {
        is com.samikrc.smsrelay.core.RelayEngine.State.WindowOpen -> {
            val remaining = ((s.window.expiresAt - now) / 1000).coerceAtLeast(0)
            "Window open — expires in ${remaining / 60}m ${remaining % 60}s"
        }
        is com.samikrc.smsrelay.core.RelayEngine.State.Relaying ->
            "Relaying OTP… (attempt ${s.pending.attempts + 1})"
        else -> "Idle — waiting for trigger"
    }
    Card(modifier = Modifier.fillMaxWidth()) {
        Text(text, modifier = Modifier.padding(12.dp), style = MaterialTheme.typography.bodyMedium)
    }
}

/**
 * Permission onboarding block: SMS + notification runtime permissions, plus the
 * battery-optimization exemption without which relays silently die (spec §6.3).
 */
@Composable
fun PermissionOnboarding() {
    val context = androidx.compose.ui.platform.LocalContext.current
    val smsPermissions = remember {
        buildList {
            add(android.Manifest.permission.RECEIVE_SMS)
            add(android.Manifest.permission.SEND_SMS)
            if (Build.VERSION.SDK_INT >= 33) add(android.Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    var missing by remember { mutableStateOf(listOf<String>()) }

    fun refresh() {
        missing = smsPermissions.filter {
            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }
    }

    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { refresh() }

    LaunchedEffect(Unit) { refresh() }

    if (missing.isNotEmpty()) {
        Card(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Permissions needed", style = MaterialTheme.typography.titleMedium)
                Text("SMS relay cannot work without: ${missing.joinToString { it.substringAfterLast('.') }}")
                Button(onClick = { launcher.launch(smsPermissions.toTypedArray()) }) {
                    Text("Grant permissions")
                }
            }
        }
        return
    }

    val pm = context.getSystemService(PowerManager::class.java)
    val exempt = pm?.isIgnoringBatteryOptimizations(context.packageName) == true
    if (!exempt) {
        Card(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Battery optimization", style = MaterialTheme.typography.titleMedium)
                Text("Exempt smsrelay from battery optimization, or Android may silently stop relays.")
                OutlinedButton(onClick = {
                    val intent = Intent(
                        AndroidSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:${context.packageName}"),
                    )
                    context.startActivity(intent)
                }) { Text("Exempt app") }
            }
        }
    }
}

/**
 * History tab: relayed SMS entries newest-first, plus the button that clears
 * all entries older than a week.
 */
@Composable
fun HistoryTab() {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    var entries by remember { mutableStateOf(listOf<HistoryStore.Entry>()) }
    var refreshTick by remember { mutableIntStateOf(0) }
    var pruneMessage by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(refreshTick) {
        entries = HistoryStore.readAll(context).reversed()
    }

    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = {
                scope.launch {
                    val removed = HistoryStore.pruneOlderThan(context, 7 * 24 * 60 * 60 * 1000L)
                    pruneMessage = "Removed $removed old entr${if (removed == 1) "y" else "ies"}"
                    refreshTick++
                }
            }) { Text("Clear entries\nolder than a week") }
            Spacer(modifier = Modifier.weight(1f))
            OutlinedButton(onClick = { refreshTick++ }) { Text("Refresh") }
        }
        pruneMessage?.let {
            Text(it, style = MaterialTheme.typography.bodySmall)
        }
        Spacer(modifier = Modifier.height(8.dp))

        if (entries.isEmpty()) {
            Text("No relays yet.", style = MaterialTheme.typography.bodyMedium)
        } else {
            val fmt = remember { SimpleDateFormat("MMM dd HH:mm", Locale.getDefault()) }
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(entries) { entry ->
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Row {
                                Text(
                                    fmt.format(Date(entry.timestamp)),
                                    style = MaterialTheme.typography.labelMedium,
                                )
                                Spacer(modifier = Modifier.weight(1f))
                                Text(
                                    entry.outcome,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (entry.outcome == HistoryStore.Outcome.SENT.name)
                                        MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.error,
                                )
                            }
                            Text(
                                "to …${entry.recipient.takeLast(4)} · from ${entry.originalSender}",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(entry.body, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
    }
}

/**
 * Pattern tab (spec §4.4): derives a detection regex from pasted sample SMSes.
 *
 * Users paste OTP samples (one per line, or blank-line-separated blocks for
 * multi-line messages — spec §4.4) and optionally non-OTP messages that must
 * not match. Generation is deterministic and validated — the strictest
 * candidate matching every positive and no negative wins. The result is shown
 * in an editable field with a live match table, and only added to the pattern
 * list (with an optional label) on explicit "Add to OTP patterns" (spec §4.4).
 *
 * @param repo settings repository — accepted patterns are appended to the list
 */
@Composable
fun PatternTab(repo: SettingsRepository) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    var positives by remember { mutableStateOf("") }
    var negatives by remember { mutableStateOf("") }
    var result by remember { mutableStateOf<com.samikrc.smsrelay.core.RegexGenerator.Result?>(null) }
    var pattern by remember { mutableStateOf("") }
    var savedMessage by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Derive a detection pattern from samples", style = MaterialTheme.typography.titleMedium)
        Text(
            "Paste a few real OTP messages, one per line — or separate messages with a blank " +
                "line to include multi-line messages. Optionally add messages that must NOT " +
                "match (spam, transaction alerts) to keep the pattern tight.",
            style = MaterialTheme.typography.bodySmall,
        )
        Text(
            "This is a local utility, nothing is sent to any server.",
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Bold,
        )

        OutlinedTextField(
            value = positives,
            onValueChange = { positives = it; savedMessage = null },
            label = { Text("OTP sample messages (one per line, or blank-line separated)") },
            modifier = Modifier.fillMaxWidth().height(160.dp),
            textStyle = MaterialTheme.typography.bodySmall,
        )
        OutlinedTextField(
            value = negatives,
            onValueChange = { negatives = it; savedMessage = null },
            label = { Text("Must NOT match (optional; same separation as above)") },
            modifier = Modifier.fillMaxWidth().height(100.dp),
            textStyle = MaterialTheme.typography.bodySmall,
        )

        Button(onClick = {
            val generated = com.samikrc.smsrelay.core.RegexGenerator.generate(
                positives = com.samikrc.smsrelay.core.RegexGenerator.parseSamples(positives),
                negatives = com.samikrc.smsrelay.core.RegexGenerator.parseSamples(negatives),
            )
            result = generated
            pattern = generated.selected?.pattern ?: ""
            savedMessage = null
        }) { Text("Generate pattern") }

        result?.let { r ->
            r.warnings.forEach { warning ->
                Text(warning, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }

            if (r.selected != null) {
                Text("Selected: ${r.selected.strategy}", style = MaterialTheme.typography.labelMedium)
            }

            OutlinedTextField(
                value = pattern,
                onValueChange = { pattern = it; savedMessage = null },
                label = { Text("Pattern (editable)") },
                modifier = Modifier.fillMaxWidth(),
                textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            )

            // Checked state is derived from the pattern itself, so manual edits
            // and the checkbox can never disagree (spec §4.4).
            r.cardLast4?.let { last4 ->
                val lookahead = "(?=.*\\b$last4\\b)"
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = pattern.contains(lookahead),
                        onCheckedChange = { checked ->
                            pattern = if (checked) {
                                com.samikrc.smsrelay.core.RegexGenerator.withCardLast4(pattern, last4)
                            } else {
                                com.samikrc.smsrelay.core.RegexGenerator.withoutCardLast4(pattern, last4)
                            }
                            savedMessage = null
                        },
                    )
                    Text(
                        "Include card's last 4 digits ($last4) in the pattern — useful when you " +
                            "have multiple cards from the same bank",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }

            MatchTable(
                pattern,
                com.samikrc.smsrelay.core.RegexGenerator.parseSamples(positives),
                com.samikrc.smsrelay.core.RegexGenerator.parseSamples(negatives),
            )

            if (pattern.isNotBlank()) {
                var showLabelDialog by remember { mutableStateOf(false) }
                Button(onClick = {
                    if (SettingsRepository.isValidPattern(pattern)) showLabelDialog = true
                }) { Text("Add to OTP patterns") }
                if (showLabelDialog) {
                    var label by remember { mutableStateOf("") }
                    AlertDialog(
                        onDismissRequest = { showLabelDialog = false },
                        title = { Text("Add to OTP patterns") },
                        text = {
                            OutlinedTextField(
                                value = label,
                                onValueChange = { label = it },
                                label = { Text("Label (e.g. HDFC)") },
                                singleLine = true,
                            )
                        },
                        confirmButton = {
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        repo.addOtpPattern(label, pattern)
                                        savedMessage = "Added to OTP patterns — it is now used for detection."
                                    }
                                    showLabelDialog = false
                                },
                                enabled = SettingsRepository.isValidLabel(label),
                            ) { Text("Add") }
                        },
                        dismissButton = {
                            OutlinedButton(onClick = { showLabelDialog = false }) { Text("Cancel") }
                        },
                    )
                }
            }
            savedMessage?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            }

            if (r.attempted.size > 1) {
                Text("Candidates tried (strictest first)", style = MaterialTheme.typography.labelMedium)
                r.attempted.forEach { c ->
                    Text(
                        "${if (c.passes) "✔" else "✘"} ${c.strategy}: " +
                            "${c.positivesMatched}/${c.positivesTotal} positives, " +
                            "${c.falsePositives} false positive(s)",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}

/**
 * Live match table: every pasted sample marked against the current pattern.
 *
 * @param pattern the regex source being previewed; blank or invalid shows a notice
 * @param positives sample lines that should match
 * @param negatives lines that should not match
 */
@Composable
fun MatchTable(pattern: String, positives: List<String>, negatives: List<String>) {
    // Same DOTALL compile as the engine and generator, so the preview matches
    // runtime behavior on multi-line messages (spec §4.1).
    val regex = remember(pattern) {
        runCatching { Regex(pattern, RegexOption.DOT_MATCHES_ALL) }.getOrNull()
    }
    if (regex == null) {
        Text("Pattern is empty or invalid.", style = MaterialTheme.typography.bodySmall)
        return
    }
    val rows = positives.filter { it.isNotBlank() }.map { it to true } +
        negatives.filter { it.isNotBlank() }.map { it to false }
    rows.forEach { (sample, shouldMatch) ->
        val matches = regex.containsMatchIn(sample)
        val ok = matches == shouldMatch
        Text(
            "${if (ok) "✅" else "❌"} ${if (shouldMatch) "match" else "no match"}: ${sample.take(90)}",
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

/**
 * Edit dialog for one existing OTP detection pattern (spec §4.3).
 *
 * The only way patterns are modified: list rows are read-only so accidental
 * edits are impossible. New patterns are added exclusively via the Pattern
 * tab wizard (§4.4). The fields validate live; save stays disabled until the
 * label is non-blank and the regex compiles.
 *
 * @param title dialog heading
 * @param initialLabel label to prefill
 * @param initialPattern regex source to prefill
 * @param onDismiss invoked when the dialog is cancelled or dismissed
 * @param onSave invoked with the trimmed label and validated pattern on confirm
 */
@Composable
fun PatternEditDialog(
    title: String,
    initialLabel: String,
    initialPattern: String,
    onDismiss: () -> Unit,
    onSave: (label: String, pattern: String) -> Unit,
) {
    var label by remember { mutableStateOf(initialLabel) }
    var pattern by remember { mutableStateOf(initialPattern) }
    val valid = SettingsRepository.isValidLabel(label) && SettingsRepository.isValidPattern(pattern)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = label,
                    onValueChange = { label = it },
                    label = { Text("Label (e.g. HDFC)") },
                    isError = label.isNotEmpty() && !SettingsRepository.isValidLabel(label),
                    supportingText = {
                        if (!SettingsRepository.isValidLabel(label)) {
                            Text("A label is required — contacts subscribe by label.")
                        }
                    },
                    singleLine = true,
                )
                OutlinedTextField(
                    value = pattern,
                    onValueChange = { pattern = it },
                    label = { Text("Regex") },
                    isError = pattern.isNotEmpty() && !valid,
                    supportingText = {
                        if (pattern.isEmpty()) {
                            Text("A message matching any pattern is treated as an OTP.")
                        } else if (!valid) {
                            // Blank matches everything (spec §4.3); anything else must compile.
                            Text(if (pattern.isBlank()) "Blank patterns are not allowed" else "Invalid regex")
                        }
                    },
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                )
            }
        },
        confirmButton = {
            OutlinedButton(onClick = { onSave(label, pattern) }, enabled = valid) { Text("Save") }
        },
        dismissButton = {
            OutlinedButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

/**
 * Trigger verification card (spec §5): empirically tests whether triggers from
 * one whitelisted phone arrive as SMS — the property RCS silently breaks and
 * no API can introspect.
 *
 * Instructs the installer to send the trigger keyword from that phone and
 * listens for up to [VERIFY_TIMEOUT_SECONDS]: a window opening (or an in-flight
 * relay extending) under that number's ownership means the full pipeline works.
 * The comparison is against the engine state captured at card creation, so a
 * pre-existing window owned by the same number is not mistaken for success —
 * but a re-trigger of it is, since the replacement window is a new object.
 *
 * @param entry the whitelist entry being verified
 * @param triggerKeyword the active trigger keyword, shown in the instructions
 * @param onClose invoked when the card is dismissed
 */
@Composable
fun VerifyTriggerCard(entry: WhitelistEntry, triggerKeyword: String, onClose: () -> Unit) {
    val engineState by RelayController.instance.stateFlow.collectAsStateWithLifecycle()
    val startSnapshot = remember { RelayController.instance.stateFlow.value }
    var secondsLeft by remember { mutableIntStateOf(VERIFY_TIMEOUT_SECONDS) }
    var attempt by remember { mutableIntStateOf(0) }

    LaunchedEffect(attempt) {
        secondsLeft = VERIFY_TIMEOUT_SECONDS
        while (secondsLeft > 0) {
            kotlinx.coroutines.delay(1000)
            secondsLeft--
        }
    }

    val stateOwner = when (val s = engineState) {
        is com.samikrc.smsrelay.core.RelayEngine.State.WindowOpen -> s.window.owner
        is com.samikrc.smsrelay.core.RelayEngine.State.Relaying -> s.pending.owner
        else -> null
    }
    val verified = engineState != startSnapshot &&
        stateOwner != null &&
        PhoneNumber.matches(stateOwner, entry.number)
    val timedOut = secondsLeft == 0 && !verified

    val label = if (entry.name.isNotBlank()) "${entry.name} (${entry.number})" else entry.number
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            when {
                verified -> {
                    Text(
                        "Verified — the trigger from $label arrived as SMS and opened a window. " +
                            "The full pipeline works for this sender.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    OutlinedButton(onClick = onClose) { Text("Done") }
                }
                timedOut -> {
                    Text(
                        "No trigger arrived within 2 minutes. The message was probably sent as an " +
                            "RCS chat message, which is invisible to apps — check that RCS is off on " +
                            "this phone (Google Messages → Settings → RCS chats), then retry.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    Row {
                        OutlinedButton(onClick = { attempt++ }) { Text("Retry") }
                        OutlinedButton(onClick = onClose) { Text("Dismiss") }
                    }
                }
                else -> {
                    Text(
                        "Now send \"" + triggerKeyword + "\" (nothing else) from $label. " +
                            "Waiting… " + (secondsLeft / 60) + ":" + "%02d".format(secondsLeft % 60),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        "This uses the real pipeline: the window opens for real and the requester receives the ack.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedButton(onClick = onClose) { Text("Cancel") }
                }
            }
        }
    }
}

/** How long the verification card listens for a trigger before timing out. */
private const val VERIFY_TIMEOUT_SECONDS = 120

/**
 * Subscription editor for one whitelisted contact (spec §4.3): a checkbox per
 * OTP pattern, keyed by label. Saving replaces the contact's subscriptions;
 * the contact name and number are read-only here — the name still comes only
 * from the contacts picker.
 *
 * @param entry the contact being edited
 * @param patterns all configured patterns, offered as checkboxes
 * @param onDismiss invoked when the dialog is cancelled or dismissed
 * @param onSave invoked with the selected pattern ids on confirm
 */
@Composable
fun ContactEditDialog(
    entry: WhitelistEntry,
    patterns: List<OTPPattern>,
    onDismiss: () -> Unit,
    onSave: (Set<String>) -> Unit,
) {
    var selected by remember { mutableStateOf(entry.subscribedPatternIds) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Bank OTP relay") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    if (entry.name.isNotBlank()) "${entry.name} — ${entry.number}" else entry.number,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                )
                if (patterns.isEmpty()) {
                    Text(
                        "No patterns configured yet — add some under OTP detection patterns first.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                patterns.forEach { p ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = p.id in selected,
                            onCheckedChange = { checked ->
                                selected = if (checked) selected + p.id else selected - p.id
                            },
                        )
                        Text(p.label.ifBlank { "(unnamed)" }, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        },
        confirmButton = {
            OutlinedButton(onClick = { onSave(selected) }) { Text("Save") }
        },
        dismissButton = {
            OutlinedButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}
