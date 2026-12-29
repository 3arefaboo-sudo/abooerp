package com.abooerp.dataentry.ui.history

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Inventory2
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.Print
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.abooerp.dataentry.data.AuthStorage
import com.abooerp.dataentry.data.LedgerQueueStorage
import com.abooerp.dataentry.data.LedgerRowRemote
import com.abooerp.dataentry.network.ApiService
import com.abooerp.dataentry.printer.BluetoothPrinterManager
import com.abooerp.dataentry.printer.BranchContacts
import com.abooerp.dataentry.printer.ManagerReportPdf
import com.abooerp.dataentry.printer.PrintResult
import com.abooerp.dataentry.printer.ReceiptData
import com.abooerp.dataentry.printer.ReceiptRenderer
import com.abooerp.dataentry.printer.ReceiptSharer
import com.abooerp.dataentry.ui.shift.ShiftViewModel
import com.abooerp.dataentry.ui.shift.TABLET_INTAKE_LINE_LABEL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Browses past daily-ledger rows by date.
 * - For the manager account (`manager_mobile`), loads ALL lines/sessions of the
 *   branch including loaded/posted rows (so transferred rows never vanish when
 *   the office moves them from "استلام تابلت" to "فرع حلب", and past dates like
 *   2026-12-23 show every record).
 * - Tapping any row opens full receipt details with print & PDF share actions
 *   to review errors before dispatch or settlement.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ShipmentHistoryScreen(
    apiService: ApiService,
    authStorage: AuthStorage,
    queueStorage: LedgerQueueStorage,
    printerManager: BluetoothPrinterManager? = null,
    onBack: () -> Unit,
    onLogout: () -> Unit = {},
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val isManager = remember { authStorage.isManager() }
    var selectedUserId by remember { mutableStateOf<String?>(null) }
    var selectedLineLabel by remember { mutableStateOf<String?>(null) }
    var searchQuery by remember { mutableStateOf("") }
    var selectedRow by remember { mutableStateOf<LedgerRowRemote?>(null) }
    var shareMessage by remember { mutableStateOf<String?>(null) }
    var isPrintingReceipt by remember { mutableStateOf(false) }

    // 0 = what this branch entered, 1 = incoming rows headed to this branch's city.
    var tab by remember { mutableIntStateOf(0) }
    val incoming = tab == 1

    // Keep ONE timezone convention: UTC-midnight millis formatted with UTC.
    val dateFormat = remember {
        SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("UTC")
        }
    }
    var selectedDateMillis by remember {
        mutableStateOf(
            SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date()).let { today ->
                dateFormat.parse(today)?.time ?: System.currentTimeMillis()
            },
        )
    }
    var showDatePicker by remember { mutableStateOf(false) }
    var isLoading by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var rows by remember { mutableStateOf<List<LedgerRowRemote>>(emptyList()) }
    var loadedKey by remember { mutableStateOf("") }
    var phonesById by remember { mutableStateOf<Map<String, Pair<String, String>>>(emptyMap()) }
    val scope = rememberCoroutineScope()
    var loadJob by remember { mutableStateOf<Job?>(null) }

    val lineLabels = remember(rows) {
        rows.map { it.lineLabel?.takeIf { l -> l.isNotBlank() } ?: "غير محدد" }
            .groupingBy { it }
            .eachCount()
            .entries
            .sortedByDescending { it.value }
            .map { it.key to it.value }
    }

    val entryUsers = remember(rows) {
        rows.groupBy { it.createdBy ?: "?" }
            .map { (id, list) ->
                Triple(id, list.firstNotNullOfOrNull { it.createdByName } ?: "غير معروف", list.size)
            }
            .sortedBy { it.second }
    }

    val visibleRows = remember(rows, selectedUserId, selectedLineLabel, searchQuery, phonesById) {
        val q = searchQuery.trim().lowercase(Locale.getDefault())
        rows.filter { row ->
            val matchUser = selectedUserId == null || (row.createdBy ?: "?") == selectedUserId
            val rowLine = row.lineLabel?.takeIf { it.isNotBlank() } ?: "غير محدد"
            val matchLine = selectedLineLabel == null || rowLine == selectedLineLabel
            val matchSearch = if (q.isEmpty()) true else {
                val localPhones = phonesById[row.id]
                val haystack = listOfNotNull(
                    row.receiptNo,
                    row.rowNo.toString(),
                    row.senderName,
                    row.receiverName,
                    row.receiverPhone,
                    localPhones?.first,
                    localPhones?.second,
                    row.destination,
                    row.parcelType,
                    row.notes,
                    row.createdByName,
                    row.lineLabel,
                ).joinToString(" ").lowercase(Locale.getDefault())
                haystack.contains(q)
            }
            matchUser && matchLine && matchSearch
        }
    }

    fun load(clearIfKeyChanged: Boolean = true) {
        val branchId = authStorage.getBranchId()
        if (branchId == null) {
            errorMessage = "تعذر تحديد الفرع"
            return
        }
        val dateIso = dateFormat.format(Date(selectedDateMillis))
        val key = "$tab|$dateIso"
        loadJob?.cancel()
        // Keep existing rows on screen when refreshing the same date/tab so
        // switching networks never flashes an empty screen.
        if (clearIfKeyChanged && key != loadedKey) {
            rows = emptyList()
            selectedUserId = null
            selectedLineLabel = null
        }
        loadJob = scope.launch {
            isLoading = true
            errorMessage = null
            try {
                suspend fun fetch() = if (incoming) {
                    apiService.getLedgerRows(
                        branchId = branchId,
                        dateFrom = dateIso,
                        dateTo = dateIso,
                        lineLabel = null,
                        limit = 1000,
                        direction = "incoming",
                        includeLoaded = true,
                    )
                } else if (isManager) {
                    // Manager sees ALL lines (tablet intake + moved/dispatched
                    // lines such as فرع حلب) including loaded/posted rows.
                    apiService.getLedgerRows(
                        branchId = branchId,
                        dateFrom = dateIso,
                        dateTo = dateIso,
                        lineLabel = null,
                        limit = 1000,
                        direction = null,
                        includeLoaded = true,
                    )
                } else {
                    apiService.getLedgerRows(
                        branchId = branchId,
                        dateFrom = dateIso,
                        dateTo = dateIso,
                        lineLabel = TABLET_INTAKE_LINE_LABEL,
                        limit = 500,
                        direction = null,
                        includeLoaded = true,
                    )
                }

                val response = try {
                    fetch()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    delay(800)
                    fetch()
                }
                if (response.success && response.data != null) {
                    rows = response.data.sortedByDescending { it.rowNo }
                    loadedKey = key
                    if (selectedUserId != null && rows.none { (it.createdBy ?: "?") == selectedUserId }) {
                        selectedUserId = null
                    }
                    if (selectedLineLabel != null && rows.none { (it.lineLabel?.takeIf { l -> l.isNotBlank() } ?: "غير محدد") == selectedLineLabel }) {
                        selectedLineLabel = null
                    }
                    phonesById = queueStorage.loadAll()
                        .filter { it.serverId != null && (it.senderPhone.isNotBlank() || it.receiverPhone.isNotBlank()) }
                        .associate { it.serverId!! to (it.senderPhone to it.receiverPhone) }
                } else {
                    errorMessage = response.error ?: "تعذر جلب السجلات"
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                errorMessage = "تعذر الاتصال بالخادم — اضغط تحديث بعد عودة الشبكة"
            } finally {
                if (kotlin.coroutines.coroutineContext[Job] === loadJob) isLoading = false
            }
        }
    }

    LaunchedEffect(Unit) { load() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("سجلات شحنات") },
                navigationIcon = {
                    if (!isManager) {
                        IconButton(onClick = onBack) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "رجوع")
                        }
                    }
                },
                actions = {
                    if (isManager) {
                        IconButton(
                            enabled = visibleRows.isNotEmpty(),
                            onClick = {
                                val employee = if (selectedUserId == null) "كل الموظفين"
                                else visibleRows.firstNotNullOfOrNull { it.createdByName } ?: "موظف"
                                val result = ManagerReportPdf.shareAsPdf(
                                    context = context,
                                    companyName = ShiftViewModel.COMPANY_NAME,
                                    branchLabel = authStorage.getBranchLabel() ?: "-",
                                    employeeName = employee,
                                    dateIso = dateFormat.format(Date(selectedDateMillis)),
                                    rows = visibleRows,
                                )
                                if (result is ManagerReportPdf.Result.Failure) {
                                    shareMessage = result.message
                                }
                            },
                        ) {
                            Icon(Icons.Default.PictureAsPdf, contentDescription = "تصدير PDF / مشاركة واتساب")
                        }
                        IconButton(onClick = onLogout) {
                            Icon(Icons.AutoMirrored.Filled.Logout, contentDescription = "تسجيل الخروج")
                        }
                    }
                },
            )
        },
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedButton(onClick = { showDatePicker = true }, modifier = Modifier.weight(1f)) {
                    Icon(Icons.Default.CalendarMonth, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(dateFormat.format(Date(selectedDateMillis)))
                }
                Button(onClick = { load(clearIfKeyChanged = false) }) { Text("تحديث") }
            }

            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                singleLine = true,
                placeholder = { Text("بحث برقم الإيصال أو الاسم أو الهاتف أو الوجهة...") },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                trailingIcon = {
                    if (searchQuery.isNotEmpty()) {
                        IconButton(onClick = { searchQuery = "" }) {
                            Icon(Icons.Default.Close, contentDescription = "مسح")
                        }
                    }
                },
            )

            TabRow(selectedTabIndex = tab) {
                Tab(selected = tab == 0, onClick = { if (tab != 0) { tab = 0; load() } }, text = { Text("الصادرة (من فرعي)") })
                Tab(selected = tab == 1, onClick = { if (tab != 1) { tab = 1; load() } }, text = { Text("الواردة إلى فرعي") })
            }

            if (!incoming && lineLabels.size > 1) {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    item {
                        FilterChip(
                            selected = selectedLineLabel == null,
                            onClick = { selectedLineLabel = null },
                            label = { Text("كل الخطوط (${rows.size})") },
                        )
                    }
                    items(lineLabels, key = { it.first }) { (label, count) ->
                        FilterChip(
                            selected = selectedLineLabel == label,
                            onClick = { selectedLineLabel = if (selectedLineLabel == label) null else label },
                            label = { Text("$label ($count)") },
                        )
                    }
                }
            }

            if (isManager && !incoming && rows.isNotEmpty()) {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    item {
                        FilterChip(
                            selected = selectedUserId == null,
                            onClick = { selectedUserId = null },
                            label = { Text("كل الموظفين (${rows.size})") },
                        )
                    }
                    items(entryUsers, key = { it.first }) { (id, name, count) ->
                        FilterChip(
                            selected = selectedUserId == id,
                            onClick = { selectedUserId = if (selectedUserId == id) null else id },
                            label = { Text("$name ($count)") },
                        )
                    }
                }
                Spacer(Modifier.height(4.dp))
            }

            if (errorMessage != null && rows.isNotEmpty()) {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                ) {
                    Text(
                        errorMessage!!,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(10.dp),
                    )
                }
            }

            when {
                isLoading && rows.isEmpty() -> Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
                errorMessage != null && rows.isEmpty() -> Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                    Text(errorMessage!!, color = MaterialTheme.colorScheme.error)
                }
                rows.isEmpty() -> Column(
                    modifier = Modifier.fillMaxWidth().padding(32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(Icons.Default.Inventory2, contentDescription = null, modifier = Modifier.size(40.dp), tint = MaterialTheme.colorScheme.outline)
                    Spacer(Modifier.height(10.dp))
                    Text(
                        if (incoming) "لا توجد شحنات واردة إلى فرعك في هذا التاريخ" else "لا توجد سجلات في هذا التاريخ",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                visibleRows.isEmpty() -> Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                    Text("لا توجد نتائج مطابقة للبحث أو الفلتر", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                else -> LazyColumn {
                    item {
                        val totalSum = visibleRows.sumOf { rowTotalUsd(it) }
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                "${visibleRows.size} سطر (اضغط على أي سطر لعرض تفاصيل الإيصال)",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                "${amountText(totalSum)} USD",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                    items(visibleRows, key = { it.id }) { row ->
                        HistoryRowLine(
                            row = row,
                            localPhones = phonesById[row.id],
                            showSourceBranch = incoming,
                            onClick = { selectedRow = row },
                        )
                    }
                }
            }
        }
    }

    selectedRow?.let { row ->
        val localPhones = phonesById[row.id]
        val receiptData = buildHistoryReceiptData(
            row = row,
            localPhones = localPhones,
            authStorage = authStorage,
            fallbackDate = dateFormat.format(Date(selectedDateMillis)),
        )
        ReceiptDetailsDialog(
            row = row,
            receiptData = receiptData,
            isPrinting = isPrintingReceipt,
            onDismiss = { selectedRow = null },
            onSharePdf = {
                val res = ReceiptSharer.shareAsPdf(context, receiptData)
                if (res is ReceiptSharer.ShareResult.Failure) {
                    shareMessage = res.message
                }
            },
            onPrintThermal = {
                val addr = authStorage.getPrinterAddress()
                if (printerManager == null || addr.isNullOrBlank()) {
                    shareMessage = "لا توجد طابعة بلوتوث مرتبطة على هذا الجهاز — يمكنك استخدام زر (مشاركة / طباعة PDF)."
                } else {
                    scope.launch {
                        isPrintingReceipt = true
                        try {
                            val bitmap = ReceiptRenderer.render(receiptData)
                            val result = printerManager.printBitmap(addr, bitmap)
                            shareMessage = if (result is PrintResult.Failure) {
                                result.message
                            } else {
                                "تم إرسال الإيصال إلى الطابعة بنجاح."
                            }
                        } catch (e: Exception) {
                            shareMessage = "تعذرت الطباعة: ${e.message ?: ""}"
                        } finally {
                            isPrintingReceipt = false
                        }
                    }
                }
            },
        )
    }

    shareMessage?.let { message ->
        AlertDialog(
            onDismissRequest = { shareMessage = null },
            confirmButton = { TextButton(onClick = { shareMessage = null }) { Text("حسناً") } },
            text = { Text(message) },
        )
    }

    if (showDatePicker) {
        val pickerState = rememberDatePickerState(initialSelectedDateMillis = selectedDateMillis)
        DatePickerDialog(
            onDismissRequest = { showDatePicker = false },
            confirmButton = {
                TextButton(onClick = {
                    pickerState.selectedDateMillis?.let { selectedDateMillis = it }
                    showDatePicker = false
                    load()
                }) { Text("تم") }
            },
            dismissButton = { TextButton(onClick = { showDatePicker = false }) { Text("إلغاء") } },
        ) {
            DatePicker(state = pickerState)
        }
    }
}

private fun rowTotalUsd(row: LedgerRowRemote): Double =
    (row.collectAmountUsd?.toDoubleOrNull() ?: 0.0) +
        (row.prepaidAmountUsd?.toDoubleOrNull() ?: 0.0) +
        (row.hawalaAmountUsd?.toDoubleOrNull() ?: 0.0) +
        (row.transferServiceFeeUsd?.toDoubleOrNull() ?: 0.0)

private fun buildHistoryReceiptData(
    row: LedgerRowRemote,
    localPhones: Pair<String, String>?,
    authStorage: AuthStorage,
    fallbackDate: String,
): ReceiptData {
    val serverReceiverPhone = row.receiverPhone?.let {
        if (it.startsWith("+963")) "0" + it.removePrefix("+963") else it
    }.orEmpty()
    val dateStr = row.ledgerDate?.take(10)?.takeIf { it.isNotBlank() } ?: fallbackDate
    val timeStr = row.createdAt?.takeLast(8)?.take(5).orEmpty()
    return ReceiptData(
        companyName = ShiftViewModel.COMPANY_NAME,
        branchLabel = row.sourceBranchName?.takeIf { it.isNotBlank() } ?: authStorage.getBranchLabel() ?: "-",
        employeeName = row.createdByName?.takeIf { it.isNotBlank() } ?: authStorage.getEmployeeName() ?: "-",
        dateTime = listOf(dateStr, timeStr).filter { it.isNotBlank() }.joinToString(" "),
        receiptNo = row.receiptNo?.takeIf { it.isNotBlank() } ?: row.rowNo.toString(),
        destination = row.destination ?: "-",
        parcelType = row.parcelType ?: "-",
        parcelCount = row.parcelCount ?: 0,
        weightKg = row.weightKg?.toDoubleOrNull() ?: 0.0,
        senderName = row.senderName ?: "-",
        senderPhone = localPhones?.first.orEmpty(),
        receiverName = row.receiverName ?: "-",
        receiverPhone = serverReceiverPhone.ifBlank { localPhones?.second.orEmpty() },
        collectAmount = row.collectAmountUsd?.toDoubleOrNull() ?: 0.0,
        hawalaAmount = row.hawalaAmountUsd?.toDoubleOrNull() ?: 0.0,
        hawalaFee = row.transferServiceFeeUsd?.toDoubleOrNull() ?: 0.0,
        prepaidAmount = row.prepaidAmountUsd?.toDoubleOrNull() ?: 0.0,
        currencyCode = "USD",
        notes = row.notes.orEmpty(),
        contactNumbers = BranchContacts.forBranch(authStorage.getBranchId()),
        sypRate = authStorage.getSypRate(),
    )
}

@Composable
private fun HistoryRowLine(
    row: LedgerRowRemote,
    localPhones: Pair<String, String>?,
    showSourceBranch: Boolean = false,
    onClick: () -> Unit,
) {
    val receiverPhone = row.receiverPhone?.let {
        if (it.startsWith("+963")) "0" + it.removePrefix("+963") else it
    }.orEmpty().ifBlank { localPhones?.second.orEmpty() }
    val senderPhone = localPhones?.first.orEmpty()
    val statusBadge = when {
        !row.postedShipmentId.isNullOrBlank() -> "مرحّل"
        !row.loadedAt.isNullOrBlank() -> "محمّل"
        else -> null
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    "${row.destination ?: "-"} — ${row.parcelType ?: "-"}",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Bold,
                )
                statusBadge?.let {
                    Text(
                        "[$it]",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.secondary,
                    )
                }
            }
            Text(
                "${row.senderName ?: "-"} → ${row.receiverName ?: "-"}   #${row.receiptNo ?: row.rowNo}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val meta = listOfNotNull(
                row.lineLabel?.takeIf { it.isNotBlank() },
                row.createdByName?.takeIf { it.isNotBlank() },
                if (showSourceBranch && !row.sourceBranchName.isNullOrBlank()) "من: ${row.sourceBranchName}" else null,
            ).joinToString(" • ")
            if (meta.isNotBlank()) {
                Text(
                    meta,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            if (senderPhone.isNotBlank() || receiverPhone.isNotBlank()) {
                Text(
                    "${senderPhone.ifBlank { "-" }} → ${receiverPhone.ifBlank { "-" }}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Column(horizontalAlignment = Alignment.End) {
            Text(
                "${amountText(rowTotalUsd(row))} USD",
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary,
            )
            Text(
                row.createdAt?.takeLast(8)?.take(5) ?: "",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "تفاصيل ›",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.secondary,
            )
        }
    }
    HorizontalDivider()
}

@Composable
private fun ReceiptDetailsDialog(
    row: LedgerRowRemote,
    receiptData: ReceiptData,
    isPrinting: Boolean,
    onDismiss: () -> Unit,
    onSharePdf: () -> Unit,
    onPrintThermal: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("تفاصيل الإيصال #${receiptData.receiptNo}") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                DetailPair("رقم السطر", row.rowNo.toString())
                DetailPair("التاريخ / الوقت", receiptData.dateTime)
                DetailPair("الخط / الكشف", row.lineLabel ?: "-")
                DetailPair("موظف الإدخال", receiptData.employeeName)
                DetailPair("الفرع", receiptData.branchLabel)
                if (!row.driverLabel.isNullOrBlank() || !row.vehicleLabel.isNullOrBlank()) {
                    DetailPair(
                        "السائق / المركبة",
                        listOfNotNull(row.driverLabel, row.vehicleLabel, row.tripNo?.let { "رحلة $it" }).joinToString(" • "),
                    )
                }
                DetailPair(
                    "الحالة",
                    when {
                        !row.postedShipmentId.isNullOrBlank() -> "مرحّل كشحنة"
                        !row.loadedAt.isNullOrBlank() -> "محمّل على بيان"
                        else -> "قيد الدفتر"
                    },
                )
                HorizontalDivider(Modifier.padding(vertical = 4.dp))
                DetailPair("الوجهة", receiptData.destination)
                DetailPair("نوع البضاعة", receiptData.parcelType)
                DetailPair("عدد الطرود", receiptData.parcelCount.toString())
                DetailPair("الوزن (كغ)", amountText(receiptData.weightKg))
                DetailPair("المرسل", receiptData.senderName + if (receiptData.senderPhone.isNotBlank()) " (${receiptData.senderPhone})" else "")
                DetailPair("المستلم", receiptData.receiverName + if (receiptData.receiverPhone.isNotBlank()) " (${receiptData.receiverPhone})" else "")
                HorizontalDivider(Modifier.padding(vertical = 4.dp))
                DetailPair("تحصيل (USD)", "${amountText(receiptData.collectAmount)} USD")
                DetailPair("دفع مسبق (USD)", "${amountText(receiptData.prepaidAmount)} USD")
                DetailPair("حوالة (USD)", "${amountText(receiptData.hawalaAmount)} USD")
                DetailPair("أجرة الحوالة (USD)", "${amountText(receiptData.hawalaFee)} USD")
                DetailPair("الإجمالي", "${amountText(rowTotalUsd(row))} USD")
                if (receiptData.notes.isNotBlank()) {
                    HorizontalDivider(Modifier.padding(vertical = 4.dp))
                    DetailPair("ملاحظات", receiptData.notes)
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onSharePdf) {
                    Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("PDF / واتساب")
                }
                Button(enabled = !isPrinting, onClick = onPrintThermal) {
                    Icon(Icons.Default.Print, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(if (isPrinting) "جارٍ..." else "طباعة")
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("إغلاق") } },
    )
}

@Composable
private fun DetailPair(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.width(12.dp))
        Text(
            value.ifBlank { "-" },
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
        )
    }
}

private fun amountText(amount: Double): String {
    val rounded = "%.2f".format(Locale.US, amount).trimEnd('0').trimEnd('.')
    return if (rounded.isEmpty()) "0" else rounded
}
