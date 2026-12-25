package com.samikrc.smsrelay

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings as AndroidSettings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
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
                    RelayApp(repo)
                }
            }
        }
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
                Tab.SETTINGS -> SettingsTab(repo)
                Tab.HISTORY -> HistoryTab()
                Tab.PATTERN -> PatternTab(repo)
            }
        }
    }
}

/**
 * Settings tab (spec §5): service toggle, whitelist management, trigger
 * keyword, window duration, OTP regex with validation, permission status.
 *
 * @param repo settings repository used for all reads and writes
 */
@Composable
fun SettingsTab(repo: SettingsRepository) {
    val scope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current
    var loaded by remember { mutableStateOf<Settings?>(null) }
    var regexError by remember { mutableStateOf(false) }
    val settings = loaded ?: Settings()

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
        settings.whitelist.forEach { number ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(number, modifier = Modifier.weight(1f), fontFamily = FontFamily.Monospace)
                TextButton(onClick = { scope.launch { repo.removeFromWhitelist(number) } }) {
                    Text("Remove")
                }
            }
        }
        var newNumber by remember { mutableStateOf("") }
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = newNumber,
                onValueChange = { newNumber = it },
                label = { Text("Add number") },
                modifier = Modifier.weight(1f),
                singleLine = true,
            )
            TextButton(onClick = {
                scope.launch {
                    repo.addToWhitelist(newNumber)
                    newNumber = ""
                }
            }) { Text("Add") }
        }

        HorizontalDivider()
        Text("Trigger keyword", style = MaterialTheme.typography.titleMedium)
        // Keyed on "settings loaded" rather than on the stored value: keying on the
        // value would reset the field mid-edit every time the user's own keystroke
        // is persisted (the stored form is trimmed, so typing "OTP please" broke).
        var keyword by remember(loaded != null) { mutableStateOf(settings.triggerKeyword) }
        OutlinedTextField(
            value = keyword,
            onValueChange = {
                keyword = it
                scope.launch { repo.setTriggerKeyword(it) }
            },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
        )

        Text("Window duration (minutes)", style = MaterialTheme.typography.titleMedium)
        var minutes by remember(loaded != null) {
            mutableStateOf((settings.windowDurationMillis / 60000).toString())
        }
        OutlinedTextField(
            value = minutes,
            onValueChange = {
                minutes = it
                it.toLongOrNull()?.let { m ->
                    if (m in 1..120) scope.launch { repo.setWindowDuration(m * 60 * 1000) }
                }
            },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
        )

        Text("OTP detection regex", style = MaterialTheme.typography.titleMedium)
        var regex by remember(loaded != null) { mutableStateOf(settings.otpRegexPattern) }
        OutlinedTextField(
            value = regex,
            onValueChange = {
                regex = it
                // Blank is invalid, not a harmless empty pattern: "" matches every
                // message and would relay whatever arrives during a window (spec §4.3).
                val valid = it.isNotBlank() && runCatching { Regex(it) }.isSuccess
                regexError = !valid
                if (valid) scope.launch { repo.setOtpRegex(it) }
            },
            modifier = Modifier.fillMaxWidth(),
            isError = regexError,
            supportingText = {
                if (regexError) Text("Invalid regex — the previous valid one is still in effect")
            },
            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
        )

        EngineStatusCard()
    }
}

/**
 * Live status line: whether a window is currently open and when it expires.
 */
@Composable
fun EngineStatusCard() {
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            now = System.currentTimeMillis()
            kotlinx.coroutines.delay(5000)
        }
    }
    val state = RelayController.instance.currentState()
    val text = when (state) {
        is com.samikrc.smsrelay.core.RelayEngine.State.WindowOpen ->
            "Window open — expires in ${((state.window.expiresAt - now) / 1000).coerceAtLeast(0)}s"
        is com.samikrc.smsrelay.core.RelayEngine.State.Relaying ->
            "Relaying OTP… (attempt ${state.pending.attempts + 1})"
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
            }) { Text("Clear entries older than a week") }
            Spacer(modifier = Modifier.weight(1f))
            TextButton(onClick = { refreshTick++ }) { Text("Refresh") }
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
 * Users paste OTP samples (one per line) and optionally non-OTP messages that
 * must not match. Generation is deterministic and validated — the strictest
 * candidate matching every positive and no negative wins. The result is shown
 * in an editable field with a live match table, and only saved on explicit
 * "Use this pattern".
 *
 * @param repo settings repository — the accepted pattern is written to [Settings.otpRegexPattern]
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
            "Paste a few real OTP messages, one per line. Optionally add messages that must NOT " +
                "match (spam, transaction alerts) to keep the pattern tight.",
            style = MaterialTheme.typography.bodySmall,
        )

        OutlinedTextField(
            value = positives,
            onValueChange = { positives = it; savedMessage = null },
            label = { Text("OTP sample messages (one per line)") },
            modifier = Modifier.fillMaxWidth().height(160.dp),
            textStyle = MaterialTheme.typography.bodySmall,
        )
        OutlinedTextField(
            value = negatives,
            onValueChange = { negatives = it; savedMessage = null },
            label = { Text("Must NOT match (optional, one per line)") },
            modifier = Modifier.fillMaxWidth().height(100.dp),
            textStyle = MaterialTheme.typography.bodySmall,
        )

        Button(onClick = {
            val generated = com.samikrc.smsrelay.core.RegexGenerator.generate(
                positives = positives.lines(),
                negatives = negatives.lines(),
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

            MatchTable(pattern, positives.lines(), negatives.lines())

            if (pattern.isNotBlank()) {
                Button(onClick = {
                    scope.launch {
                        repo.setOtpRegex(pattern)
                        savedMessage = "Pattern saved — it is now used for OTP detection."
                    }
                }) { Text("Use this pattern") }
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
    val regex = remember(pattern) { runCatching { Regex(pattern) }.getOrNull() }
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
