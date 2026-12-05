package dev.nkmason.openncmc

import android.content.Intent
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.IsoDep
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.text.KeyboardOptions
import androidx.lifecycle.lifecycleScope
import dev.nkmason.openncmc.nfc.BalanceReader
import dev.nkmason.openncmc.nfc.IsoDepHandler
import dev.nkmason.openncmc.nfc.toHex
import dev.nkmason.openncmc.ui.theme.OpenNCMCTheme
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val handler = IsoDepHandler()
    private val reader = BalanceReader(handler)
    private var nfcAdapter: NfcAdapter? = null
    private val screenMode = mutableStateOf(ScreenMode.READ)
    private val rechargeAmount = mutableStateOf("")

    private val readerCallback = NfcAdapter.ReaderCallback { tag ->
        onTagDiscovered(tag)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        nfcAdapter = NfcAdapter.getDefaultAdapter(this)
        setContent {
            OpenNCMCTheme {
                AppRoot(
                    handler = handler,
                    screenMode = screenMode,
                    rechargeAmount = rechargeAmount,
                    onViewBalance = { triggerRead() },
                    onRecharge = { triggerRecharge() }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        nfcAdapter?.enableReaderMode(
            this,
            readerCallback,
            NfcAdapter.FLAG_READER_NFC_A or
                    NfcAdapter.FLAG_READER_NFC_B or
                    NfcAdapter.FLAG_READER_NFC_F or
                    NfcAdapter.FLAG_READER_NFC_V,
            null
        ) ?: handler.info("No NFC adapter available")
    }

    override fun onPause() {
        super.onPause()
        nfcAdapter?.disableReaderMode(this)
    }

    private fun onTagDiscovered(tag: Tag) {
        val iso = IsoDep.get(tag) ?: run {
            handler.info("Tag has no IsoDep tech: ${tag.techList.joinToString()}")
            return
        }
        handler.attach(iso)
        lifecycleScope.launch {
            when (screenMode.value) {
                ScreenMode.READ -> reader.readBalance(iso)
                ScreenMode.RECHARGE -> {
                    val paise = parseAmountToPaise(rechargeAmount.value)
                    if (paise == null || paise <= 0) {
                        handler.info("Enter a valid recharge amount (e.g. 1 or 1.50)")
                    } else {
                        reader.recharge(iso, paise)
                    }
                }
            }
        }
    }

    private fun triggerRead() {
        val iso = handler.isoDep
        if (iso == null) {
            handler.info("Tap a card first")
            return
        }
        lifecycleScope.launch { reader.readBalance(iso) }
    }

    private fun triggerRecharge() {
        val iso = handler.isoDep
        if (iso == null) {
            handler.info("Tap a card first")
            return
        }
        val paise = parseAmountToPaise(rechargeAmount.value)
        if (paise == null || paise <= 0) {
            handler.info("Enter a valid amount (e.g. 1 or 1.50)")
            return
        }
        lifecycleScope.launch { reader.recharge(iso, paise) }
    }
}

enum class ScreenMode { READ, RECHARGE }

/** Parse "101" / "101.05" / "0.5" -> paise Long. Returns null on bad input. */
fun parseAmountToPaise(s: String): Long? {
    val t = s.trim()
    if (t.isEmpty()) return null
    val parts = t.split(".")
    if (parts.size > 2) return null
    val rupees = parts[0].toLongOrNull() ?: return null
    if (rupees < 0) return null
    val paise = if (parts.size == 2) {
        val p = parts[1]
        if (p.isEmpty() || p.length > 2) return null
        p.padEnd(2, '0').toIntOrNull() ?: return null
    } else 0
    return rupees * 100 + paise
}

@Composable
private fun AppRoot(
    handler: IsoDepHandler,
    screenMode: MutableState<ScreenMode>,
    rechargeAmount: MutableState<String>,
    onViewBalance: () -> Unit,
    onRecharge: () -> Unit
) {
    val logs by handler.logs.collectAsState()
    val result by handler.result.collectAsState()
    val rechargeResult by handler.rechargeResult.collectAsState()
    val listState = rememberLazyListState()
    val context = LocalContext.current

    LaunchedEffect(logs.size) {
        if (logs.isNotEmpty()) listState.animateScrollToItem(logs.lastIndex)
    }

    Scaffold(modifier = Modifier.fillMaxSize()) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            // Mode toggle
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(
                    selected = screenMode.value == ScreenMode.READ,
                    onClick = { screenMode.value = ScreenMode.READ },
                    label = { Text("Read") }
                )
                FilterChip(
                    selected = screenMode.value == ScreenMode.RECHARGE,
                    onClick = { screenMode.value = ScreenMode.RECHARGE },
                    label = { Text("Recharge") }
                )
            }

            // Top content — swaps by mode
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                when (screenMode.value) {
                    ScreenMode.READ -> ReadTop(
                        result = result,
                        logs = logs,
                        onViewBalance = onViewBalance,
                        onShare = { shareLogs(context, logs) },
                        onClear = { handler.clearLogs() }
                    )

                    ScreenMode.RECHARGE -> RechargeTop(
                        rechargeAmount = rechargeAmount,
                        rechargeResult = rechargeResult,
                        onRecharge = onRecharge,
                        logs = logs,
                        onShare = { shareLogs(context, logs) },
                        onClear = { handler.clearLogs() }
                    )
                }
            }

            HorizontalDivider()

            // Shared APDU log panel
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .background(MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    Text(
                        text = "APDU Transceive Log",
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize()
                    ) {
                        items(logs, key = { it.id }) { entry ->
                            LogRow(entry)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReadTop(
    result: BalanceReader.Result?,
    logs: List<IsoDepHandler.LogEntry>,
    onViewBalance: () -> Unit,
    onShare: () -> Unit,
    onClear: () -> Unit
) {
    Text(
        text = result?.card?.appLabel ?: "Open NCMC",
        style = MaterialTheme.typography.headlineSmall,
        fontWeight = FontWeight.SemiBold
    )
    Spacer(Modifier.height(8.dp))
    Text(
        text = result?.let { formatBalance(it) } ?: "Tap card, then View Balance",
        style = MaterialTheme.typography.headlineMedium,
        fontWeight = FontWeight.Bold,
        color = if (result?.balanceMinorUnits != null) MaterialTheme.colorScheme.primary
        else MaterialTheme.colorScheme.outline
    )
    Spacer(Modifier.height(16.dp))
    Button(onClick = onViewBalance, modifier = Modifier.fillMaxWidth()) {
        Text("View Balance")
    }
    Spacer(Modifier.height(12.dp))
    result?.card?.let { CardDetails(it) }
    result?.transactions?.let { txns ->
        if (txns.isNotEmpty()) {
            Spacer(Modifier.height(12.dp))
            TransactionHistory(txns)
        }
    }
    Spacer(Modifier.height(8.dp))
    LogControlsRow(logs, onShare, onClear)
}

@Composable
private fun RechargeTop(
    rechargeAmount: MutableState<String>,
    rechargeResult: BalanceReader.RechargeResult?,
    onRecharge: () -> Unit,
    logs: List<IsoDepHandler.LogEntry>,
    onShare: () -> Unit,
    onClear: () -> Unit
) {
    Text(
        text = "Recharge",
        style = MaterialTheme.typography.headlineSmall,
        fontWeight = FontWeight.SemiBold
    )
    Spacer(Modifier.height(8.dp))
    Text(
        text = "Enter amount, then tap card",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.outline
    )
    Spacer(Modifier.height(12.dp))
    OutlinedTextField(
        value = rechargeAmount.value,
        onValueChange = { rechargeAmount.value = it },
        label = { Text("Amount (₹)") },
        placeholder = { Text("e.g. 1 or 1.50") },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        modifier = Modifier.fillMaxWidth()
    )
    Spacer(Modifier.height(12.dp))
    Button(onClick = onRecharge, modifier = Modifier.fillMaxWidth()) {
        Text("Recharge on tap")
    }
    Spacer(Modifier.height(12.dp))
    rechargeResult?.let { RechargeResultCard(it) }
    Spacer(Modifier.height(8.dp))
    LogControlsRow(logs, onShare, onClear)
}

@Composable
private fun RechargeResultCard(r: BalanceReader.RechargeResult) {
    val color = when {
        r.approved -> MaterialTheme.colorScheme.primary
        r.stage == BalanceReader.RechargeStage.STAGE_1_PENDING -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.error
    }
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(
                text = r.message,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = color
            )
            Spacer(Modifier.height(6.dp))
            val rows = buildList {
                add("Amount" to formatPaise(r.amountPaise))
                r.balanceBeforePaise?.let { add("Balance before" to formatPaise(it)) }
                r.balanceAfterPaise?.let { add("Balance after" to formatPaise(it)) }
                r.cid?.let { add("CID" to "%02X".format(it)) }
                r.atc?.let { add("ATC" to it.toString()) }
                add("Approved" to if (r.approved) "yes" else "no")
                add("Stage" to if (r.stage == BalanceReader.RechargeStage.STAGE_1_PENDING) "1/2 — tap again" else "complete")
            }
            rows.forEach { (label, value) -> DetailRow(label, value) }
        }
    }
}

@Composable
private fun LogControlsRow(
    logs: List<IsoDepHandler.LogEntry>,
    onShare: () -> Unit,
    onClear: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = "${logs.size} log entries",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.outline
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(enabled = logs.isNotEmpty(), onClick = onShare) { Text("Share") }
            OutlinedButton(onClick = onClear) { Text("Clear") }
        }
    }
}

@Composable
private fun CardDetails(card: BalanceReader.CardInfo) {
    val rows = buildList {
        card.pan?.let { add("Card Number" to it) }
        card.expiryMmYy?.let { add("Expiry" to it) }
        card.effectiveYyyyMmDd?.let { add("Effective" to it) }
        card.currencyCode?.let { add("Currency" to currencyName(it)) }
        card.country?.let { add("Country" to it) }
        card.serviceCode?.let { add("Service Code" to it) }
        card.appVersion?.let { add("App Version" to it) }
        card.aid?.let { add("AID" to it) }
    }
    if (rows.isEmpty()) return
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            rows.forEachIndexed { i, (label, value) ->
                DetailRow(label, value)
                if (i < rows.lastIndex) {
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f),
                        modifier = Modifier.padding(vertical = 4.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun DetailRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Medium
        )
    }
}

@Composable
private fun TransactionHistory(txns: List<BalanceReader.TxnEntry>) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(
                text = "Transaction History",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.height(6.dp))
            txns.forEachIndexed { i, t ->
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = t.dateYyyyMmDd ?: "—",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = "ID ${t.txnId ?: "—"}",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text(
                        text = t.amountBestEffort?.let { "₹$it" } ?: "—",
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace
                    )
                }
                if (i < txns.lastIndex) {
                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f),
                        modifier = Modifier.padding(vertical = 4.dp)
                    )
                }
            }
            Spacer(Modifier.height(4.dp))
            Text(
                text = "Amounts best-effort (log format proprietary, no 9F4F).",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.outline
            )
        }
    }
}

private fun currencyName(code: String): String = when (code) {
    "356" -> "INR (₹)"
    "840" -> "USD ($)"
    "978" -> "EUR (€)"
    else -> code
}

private fun formatPaise(paise: Long): String = "₹${paise / 100}.${"%02d".format(paise % 100)}"

@Composable
private fun LogRow(entry: IsoDepHandler.LogEntry) {
    if (entry.direction == IsoDepHandler.LogEntry.Direction.EXPLAIN) {
        Text(
            text = "// ${entry.note}",
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 2.dp),
            style = MaterialTheme.typography.labelMedium,
            fontStyle = FontStyle.Italic,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        return
    }
    val color = when (entry.direction) {
        IsoDepHandler.LogEntry.Direction.COMMAND -> Color(0xFF1B5E20)
        IsoDepHandler.LogEntry.Direction.RESPONSE -> Color(0xFF0D47A1)
        IsoDepHandler.LogEntry.Direction.ERROR -> Color(0xFFB71C1C)
        IsoDepHandler.LogEntry.Direction.INFO -> MaterialTheme.colorScheme.onSurfaceVariant
        IsoDepHandler.LogEntry.Direction.EXPLAIN -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val label = when (entry.direction) {
        IsoDepHandler.LogEntry.Direction.COMMAND -> "CMD"
        IsoDepHandler.LogEntry.Direction.RESPONSE -> "RSP"
        IsoDepHandler.LogEntry.Direction.ERROR -> "ERR"
        IsoDepHandler.LogEntry.Direction.INFO -> "INFO"
        IsoDepHandler.LogEntry.Direction.EXPLAIN -> "//"
    }
    val payload = when (entry.direction) {
        IsoDepHandler.LogEntry.Direction.COMMAND -> entry.command
        IsoDepHandler.LogEntry.Direction.RESPONSE -> entry.response
        else -> ByteArray(0)
    }
    val text = if (entry.direction == IsoDepHandler.LogEntry.Direction.INFO ||
        entry.direction == IsoDepHandler.LogEntry.Direction.ERROR ||
        entry.direction == IsoDepHandler.LogEntry.Direction.EXPLAIN
    ) {
        entry.note
    } else {
        payload.toHex()
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = label,
                modifier = Modifier.width(48.dp),
                fontWeight = FontWeight.Bold,
                fontSize = 11.sp,
                color = color,
                fontFamily = FontFamily.Monospace
            )
            if (entry.note.isNotBlank() && entry.direction != IsoDepHandler.LogEntry.Direction.INFO &&
                entry.direction != IsoDepHandler.LogEntry.Direction.ERROR &&
                entry.direction != IsoDepHandler.LogEntry.Direction.EXPLAIN
            ) {
                Text(
                    text = entry.note,
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.outline
                )
            }
        }
        if (text.isNotBlank()) {
            Text(
                text = text,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                color = color
            )
        }
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.2f))
}

private fun formatBalance(r: BalanceReader.Result): String {
    val minor = r.balanceMinorUnits
    return if (minor != null) formatPaise(minor) + " (ISO ${r.currencyCode ?: "356"})"
    else "Balance unknown (records=${r.recordsRead}, aid=${r.aid})"
}

private fun buildLogText(logs: List<IsoDepHandler.LogEntry>): String {
    val sb = StringBuilder()
    sb.appendLine("# Open NCMC APDU log (${logs.size} entries)")
    for (e in logs) {
        val dir = when (e.direction) {
            IsoDepHandler.LogEntry.Direction.COMMAND -> "CMD"
            IsoDepHandler.LogEntry.Direction.RESPONSE -> "RSP"
            IsoDepHandler.LogEntry.Direction.ERROR -> "ERR"
            IsoDepHandler.LogEntry.Direction.INFO -> "INFO"
            IsoDepHandler.LogEntry.Direction.EXPLAIN -> "//"
        }
        val payload = when (e.direction) {
            IsoDepHandler.LogEntry.Direction.COMMAND -> e.command
            IsoDepHandler.LogEntry.Direction.RESPONSE -> e.response
            else -> ByteArray(0)
        }
        val body = if (e.direction == IsoDepHandler.LogEntry.Direction.INFO ||
            e.direction == IsoDepHandler.LogEntry.Direction.ERROR ||
            e.direction == IsoDepHandler.LogEntry.Direction.EXPLAIN
        ) e.note else payload.toHex()
        sb.append('[').append(dir).append("] ")
        if (e.note.isNotBlank() && e.direction != IsoDepHandler.LogEntry.Direction.INFO &&
            e.direction != IsoDepHandler.LogEntry.Direction.ERROR &&
            e.direction != IsoDepHandler.LogEntry.Direction.EXPLAIN
        ) sb.append(e.note).append(": ")
        sb.appendLine(body)
    }
    return sb.toString()
}

private fun shareLogs(context: android.content.Context, logs: List<IsoDepHandler.LogEntry>) {
    val text = buildLogText(logs)
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_SUBJECT, "Open NCMC APDU log")
        putExtra(Intent.EXTRA_TEXT, text)
    }
    context.startActivity(Intent.createChooser(send, "Share APDU log"))
}
