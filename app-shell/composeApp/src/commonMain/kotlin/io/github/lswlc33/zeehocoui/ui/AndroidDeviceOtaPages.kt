package io.github.lswlc33.zeehocoui.ui

import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import io.github.lswlc33.zeehocoui.data.AppState
import io.github.lswlc33.zeehocoui.data.AppFailure
import io.github.lswlc33.zeehocoui.data.AppReply
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import io.github.lswlc33.zeehocoui.platform.*
import io.github.lswlc33.zeehocoui.data.text
import io.github.suqi8.coui.kmp.layout.DialogButtonBar
import io.github.suqi8.coui.kmp.layout.DialogButtonBarAction
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.lswlc33.zeehocoui.resources.*
import io.github.suqi8.coui.kmp.basic.*
import io.github.suqi8.coui.kmp.preference.*
import io.github.suqi8.coui.kmp.icon.COUIIcons
import io.github.suqi8.coui.kmp.icon.extended.*
import io.github.suqi8.coui.kmp.theme.COUITheme
import org.jetbrains.compose.resources.stringResource
import org.jetbrains.compose.resources.StringResource
import io.github.lswlc33.zeehocoui.data.AppFeatureIdentity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.time.TimeSource

internal data class DeviceFirmwareMetadata(
    val infoFailed: Boolean,
    val info: JsonObject?,
    val instrumentPackages: List<AndroidDeviceFirmwarePackage>,
    val contentFailed: Boolean,
    val officialPackages: List<AndroidDeviceFirmwarePackage>,
)

internal class DeviceFirmwareCheck(
    private val active: () -> Boolean,
    private val read: suspend (String, Map<String, String>) -> AppReply,
    private val onResult: (String) -> Unit,
) {
    var busy by mutableStateOf(false)
        private set
    var metadata by mutableStateOf<DeviceFirmwareMetadata?>(null)
        private set

    suspend fun check() {
        if (busy || !active()) return
        busy = true; metadata = null
        var code: String? = null
        try {
            val replies = coroutineScope {
                suspend fun metadataRead(id: String) = try { read(id, emptyMap()) }
                catch (_: TimeoutCancellationException) { currentCoroutineContext().ensureActive(); null }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) {
                    if ((failure as? AppFailure)?.code in setOf("STALE", "STALE_RESULT")) throw failure
                    null
                }
                val info = async { metadataRead("ota_info") }; val content = async { metadataRead("ota_content") }
                info.await() to content.await()
            }
            currentCoroutineContext().ensureActive()
            if (!active()) return
            val info = replies.first?.let { androidDevicePayload(it.data) }
            metadata = DeviceFirmwareMetadata(
                replies.first == null, info,
                replies.first?.let { androidDeviceFirmwarePackages(it.data, "fileInfo", "otaFileInfo", "fileInfoList") }
                    .orEmpty().map { pkg -> pkg.copy(version = pkg.version.ifBlank { info?.text("otaVersion", "targetVersion").orEmpty() }) },
                replies.second == null,
                replies.second?.let { androidDeviceFirmwarePackages(it.data, "fileInfoList") }.orEmpty(),
            )
            val version = info?.text("softwareVersion", "currentVersion").orEmpty()
            code = when {
                replies.first == null -> "DEVICE_FIRMWARE_FAILED"
                version.isBlank() -> "DEVICE_FIRMWARE_UNKNOWN"
                else -> when ((read("ota_check_version", mapOf("targetVersion" to version)).data as? JsonPrimitive)?.booleanOrNull) {
                    true -> "DEVICE_FIRMWARE_AVAILABLE"
                    false -> "DEVICE_FIRMWARE_CURRENT"
                    else -> "DEVICE_FIRMWARE_UNKNOWN"
                }
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) {
            val failureCode = (failure as? AppFailure)?.code ?: "DEVICE_REQUEST_FAILED"
            if (failureCode !in setOf("STALE", "STALE_RESULT")) code = failureCode
        } finally { busy = false }
        currentCoroutineContext().ensureActive()
        if (active()) code?.let(onResult)
    }
}

private data class FirmwareDownloadProgress(val received: Long = 0, val bytesPerSecond: Long = 0)

private fun firmwareMiB(bytes: Long): String {
    val tenths = bytes * 10 / (1024 * 1024)
    return "${tenths / 10}.${tenths % 10}"
}

@Composable
internal fun AndroidDeviceFirmwarePage(onBack: () -> Unit, onOpen: (String) -> Unit, modifier: Modifier = Modifier, state: AppState? = null, searchFocus: String? = null) {
    val listState = rememberLazyListState()
    val flashAlpha = rememberSubpageSearchFlashAlpha(searchFocus != null, listState, 0)
    val highlightColor = searchFocusHighlightColor()
    val handle = LocalAndroidDeviceCloud.current
    val model = androidDeviceMeterModel(state)
    val owned = androidDeviceOwnedMeter(state)
    var result by remember(handle, model) { mutableStateOf<String?>(null) }
    val firmwareCheck = remember(handle, model) {
        DeviceFirmwareCheck({ handle?.active() == true }, { endpoint, params ->
            checkNotNull(handle).read(endpoint, params)
        }, { result = it })
    }
    val files = LocalFirmwareFiles.current
    val center = LocalFirmwareCenter.current
    val media = LocalMediaHostPort.current
    val client = remember(media) { media.createFirmwareClient() }
    DisposableEffect(client) { onDispose { client?.close() } }
    val scope = rememberCoroutineScope()
    val sources = center?.sources.orEmpty().filter { it.enabled }
    var selected by remember { mutableStateOf(stockFeedUrl) }
    val source = sources.firstOrNull { it.url == selected }
    val tab = source?.url ?: stockFeedUrl
    var refreshing by remember { mutableStateOf(false) }
    var downloadJob by remember { mutableStateOf<Job?>(null) }
    var downloading by remember { mutableStateOf<AndroidDeviceFirmwarePackage?>(null) }
    var downloadTab by remember { mutableStateOf("") }
    var failure by remember { mutableStateOf<Pair<AndroidDeviceFirmwarePackage, StringResource>?>(null) }
    val progressFlow = remember { MutableStateFlow(FirmwareDownloadProgress()) }
    val progress by progressFlow.collectAsState()

    fun check() {
        if (refreshing || downloading != null) return
        refreshing = true
        result = null
        center?.feeds?.keys?.filter { it.first == model }?.toList()?.forEach { center.feeds.remove(it) }
        center?.lastOfficial = null
        scope.launch {
            try {
                coroutineScope {
                    if (handle != null) launch {
                        firmwareCheck.check()
                        if (handle.active()) firmwareCheck.metadata?.let { center?.lastOfficial = handle.identity to it }
                    }
                    if (client != null && center != null) for (url in listOf(stockFeedUrl) + sources.map { it.url }) launch {
                        val feed = try { client.readFirmwareFeed(url, model) }
                        catch (_: TimeoutCancellationException) { null }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { null }
                        if (handle == null || handle.active()) center.recordFeed(model, url, feed)
                    }
                }
            } finally { refreshing = false }
        }
    }

    LaunchedEffect(center, model) {
        if (center?.checkedModels?.add(model) == true) check()
    }

    fun download(pkg: AndroidDeviceFirmwarePackage, label: String) {
        val page = handle ?: return
        if (center == null || center.downloadInProgress || !page.active() || client == null || files == null) return
        val urls = (listOf(pkg.url) + pkg.mirrors).filter { firmwareHost(it) != null }.distinct()
        if (urls.isEmpty()) return
        center.downloadInProgress = true
        downloadTab = tab
        downloading = pkg
        progressFlow.value = FirmwareDownloadProgress()
        failure = null
        downloadJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val cached = files.cachedFirmware(pkg.name, pkg.sha256)
                if (cached != null) {
                    if (page.active() && center.activeRoute() == "ota") {
                        center.stage(DownloadedFirmware(page.identity, pkg, label, cached))
                        onOpen("ota_push")
                    } else cached.discard()
                    return@launch
                }
                for ((index, url) in urls.withIndex()) {
                    try {
                        var received = 0L
                        var sampled = 0L
                        var tick = TimeSource.Monotonic.markNow()
                        progressFlow.value = FirmwareDownloadProgress()
                        files.saveFirmware(pkg.name.takeIf(firmwareNamePattern::matches) ?: "firmware.bin", pkg.sha256,
                            download = { write ->
                                client.fetchFirmware(url, pkg.sizeBytes, firmwareLimit, requireLength = pkg.sha256.isBlank()) { bytes, count ->
                                    write(bytes, count)
                                    received += count
                                    val elapsed = tick.elapsedNow().inWholeMilliseconds
                                    if (elapsed >= 200 || received == pkg.sizeBytes) {
                                        progressFlow.value = FirmwareDownloadProgress(received, (received - sampled) * 1000 / elapsed.coerceAtLeast(1))
                                        sampled = received
                                        tick = TimeSource.Monotonic.markNow()
                                    }
                                }
                            }, ready = { file ->
                                if (page.active() && center.activeRoute() == "ota") {
                                    center.stage(DownloadedFirmware(page.identity, pkg, label, file))
                                    onOpen("ota_push")
                                } else file.discard()
                            })
                        break
                    } catch (cancelled: CancellationException) {
                        if (cancelled !is TimeoutCancellationException) throw cancelled
                        currentCoroutineContext().ensureActive()
                        if (index == urls.lastIndex) failure = pkg to Res.string.ota_failed
                    } catch (error: Exception) {
                        if (index == urls.lastIndex) failure = pkg to if ((error as? AppFailure)?.code == "DEVICE_PACKAGE_INVALID")
                            Res.string.device_wiring_package_failed else Res.string.ota_failed
                    }
                }
            } finally { downloading = null; center.downloadInProgress = false }
        }
    }

    val metadata = firmwareCheck.metadata ?: center?.lastOfficial?.takeIf { it.first == handle?.identity }?.second
    val installed = metadata?.info?.text("softwareVersion", "currentVersion").orEmpty()
    val stock = center?.feeds?.get(model to stockFeedUrl)
    val feed = center?.feeds?.get(model to tab)
    val official = mergeOfficialFirmware(metadata?.instrumentPackages.orEmpty() + metadata?.officialPackages.orEmpty(), stock?.packages.orEmpty(), model)
    val packages = if (source == null) official else feed?.packages.orEmpty()
    val checked = center?.feeds?.containsKey(model to tab) == true || (source == null && metadata != null)
    val unavailable = if (source != null) feed == null
        else stock == null && (metadata == null || (metadata.infoFailed && metadata.contentFailed))

    CouiPage(title = stringResource(Res.string.device_parity_firmware_title), onBack = { downloadJob?.cancel(); onBack() }, modifier = modifier,
        wide = isWideWindow(), actions = {
            IconButton(onClick = { onOpen("ota_settings") }, enabled = downloading == null) {
                Icon(CouiMaterialSymbols.Settings, stringResource(Res.string.ota_sources), Modifier.size(22.dp))
            }
        }, floatingToolbar = {
            FloatingEditToolbar(visible = true, materialEffect = true) {
                FloatingEditToolbarItem(onClick = ::check, icon = COUIIcons.Refresh,
                    label = stringResource(if (refreshing) Res.string.device_acceptance_fwc_checking else Res.string.device_parity_fwc_check),
                    enabled = !refreshing && downloading == null)
                if (owned) FloatingEditToolbarItem(onClick = { onOpen("ota_push") }, icon = COUIIcons.Layers,
                    label = stringResource(Res.string.ota_local), enabled = downloading == null)
            }
        }) {
        item("firmware_sources") {
            TabRowWithContour(tabs = listOf(stringResource(Res.string.ota_official)) + sources.map { it.name },
                selectedTabIndex = sources.indexOfFirst { it.url == tab } + 1,
                onTabSelected = { selected = sources.getOrNull(it - 1)?.url ?: stockFeedUrl },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 16.dp).searchFocusFlashOverlay(flashAlpha, highlightColor, 14.dp))
        }
        if (refreshing) item("checking") { LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 16.dp)) }
        if (packages.isEmpty() && !refreshing) item("firmware_empty") {
            val text = when {
                model.isBlank() -> Res.string.device_acceptance_fwc_no_vehicle
                !checked -> Res.string.device_parity_firmware_unchecked
                unavailable -> Res.string.ota_feed_failed
                source == null && result == "DEVICE_FIRMWARE_CURRENT" -> Res.string.device_acceptance_fwc_current
                source == null && result == "DEVICE_FIRMWARE_AVAILABLE" -> Res.string.device_acceptance_fwc_no_official_packages
                else -> Res.string.ota_empty
            }
            EmptyState(title = stringResource(text), modifier = Modifier.fillMaxWidth().padding(16.dp))
        }
        packages.forEachIndexed { index, pkg ->
            item("firmware-$tab-$index") {
                val label = when {
                    source != null -> source.name
                    pkg.archive -> stringResource(Res.string.ota_archive)
                    else -> stringResource(Res.string.ota_official)
                }
                val status = when (firmwareVersionStatus(pkg.version, installed)) {
                    FirmwareVersionStatus.New -> Res.string.ota_new
                    FirmwareVersionStatus.Current -> Res.string.ota_current
                    FirmwareVersionStatus.History -> Res.string.ota_history
                    FirmwareVersionStatus.Available -> Res.string.ota_available
                }
                val active = downloadTab == tab && downloading == pkg
                var cached by remember(files, pkg.sha256) { mutableStateOf(false) }
                LaunchedEffect(files, pkg.sha256, refreshing) {
                    cached = false
                    val local = files?.cachedFirmware(pkg.name, pkg.sha256)
                    cached = local != null
                    local?.discard()
                }
                val size = pkg.sizeBytes?.let { stringResource(Res.string.ota_mib, firmwareMiB(it)) }
                Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 16.dp)) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(pkg.version.ifBlank { pkg.name }, style = COUITheme.textStyles.headlineS, fontWeight = FontWeight.SemiBold)
                                val versionLabel = if (status == Res.string.ota_available && active) null else stringResource(status)
                                Text(listOfNotNull(versionLabel, label, size).joinToString(" · "),
                                    color = if (status == Res.string.ota_new) COUITheme.colorScheme.primary else COUITheme.colorScheme.labelSecondary,
                                    style = COUITheme.textStyles.bodyS)
                            }
                            if (active) {
                                IconButton(onClick = { downloadJob?.cancel() }) {
                                    Icon(COUIIcons.Close, stringResource(Res.string.ota_cancel_download), Modifier.size(22.dp))
                                }
                            } else {
                                Button(onClick = { download(pkg, label) }, enabled = owned && !refreshing && downloading == null &&
                                    files != null && client != null && center?.downloadInProgress == false && firmwareHost(pkg.url) != null,
                                    colors = if (status == Res.string.ota_new) ButtonDefaults.buttonColorsPrimary() else ButtonDefaults.buttonColors(),
                                    minWidth = 0.dp, materialBackdrop = false) {
                                    Text(stringResource(if (cached) Res.string.ota_flash_title else Res.string.ota_download))
                                }
                            }
                        }
                        if (active) {
                            val percent = pkg.sizeBytes?.takeIf { it > 0 }?.let { (progress.received * 100 / it).toInt().coerceIn(0, 100) }
                            val received = stringResource(Res.string.ota_mib, firmwareMiB(progress.received))
                            val speed = stringResource(Res.string.ota_speed, firmwareMiB(progress.bytesPerSecond))
                            OtaProgress("$received · $speed", percent)
                        }
                        failure?.takeIf { it.first == pkg }?.let { Text(stringResource(it.second), color = COUITheme.colorScheme.error) }
                        if (pkg.models.isNotEmpty()) Text(pkg.models.joinToString(" / "), color = COUITheme.colorScheme.labelSecondary, style = COUITheme.textStyles.bodyS)
                        if (pkg.notes.isNotBlank()) Text(pkg.notes, style = COUITheme.textStyles.bodyM)
                        if (pkg.testStatus.isNotBlank() && !(pkg.archive && pkg.testStatus == label)) {
                            Text(pkg.testStatus, color = COUITheme.colorScheme.labelSecondary, style = COUITheme.textStyles.bodyS)
                        }
                    }
                }
            }
        }
        item("firmware_toolbar_inset") { Spacer(Modifier.height(84.dp)) }
    }
}

@Composable
internal fun AndroidDeviceFirmwareSourcesPage(onBack: () -> Unit, modifier: Modifier = Modifier, state: AppState? = null) {
    val center = LocalFirmwareCenter.current
    val filesAvailable = LocalFirmwareFiles.current != null
    val media = LocalMediaHostPort.current
    val client = remember(media) { media.createFirmwareClient() }
    DisposableEffect(client) { onDispose { client?.close() } }
    val model = androidDeviceMeterModel(state)
    val scope = rememberCoroutineScope()
    var removal by remember(center) { mutableStateOf<FirmwareSource?>(null) }
    var showEditor by remember { mutableStateOf(false) }
    var editingUrl by remember { mutableStateOf<String?>(null) }
    var draftUrl by remember { mutableStateOf("") }
    var draftName by remember { mutableStateOf("") }
    var refreshingUrl by remember { mutableStateOf<String?>(null) }
    var invalidSource by remember { mutableStateOf(false) }
    val sources = center?.sources.orEmpty()
    val canEdit = filesAvailable && center != null && refreshingUrl == null
    fun edit(source: FirmwareSource?) {
        editingUrl = source?.url
        draftUrl = source?.url.orEmpty()
        draftName = source?.name.orEmpty()
        invalidSource = false
        showEditor = true
    }
    fun refresh(url: String) {
        if (refreshingUrl != null || client == null || center == null) return
        refreshingUrl = url
        scope.launch {
            try {
                val feed = try { client.readFirmwareFeed(url, model) }
                catch (_: TimeoutCancellationException) { null }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { null }
                center.recordFeed(model, url, feed)
            } finally { refreshingUrl = null }
        }
    }
    fun saveSource() {
        val saved = center?.saveSource(editingUrl, draftUrl, draftName)
        if (saved == null) {
            invalidSource = true
            return
        }
        showEditor = false
        if (saved.enabled && (saved.url != editingUrl || draftName.isBlank())) refresh(saved.url)
    }
    CouiPage(title = stringResource(Res.string.ota_sources), onBack = onBack, modifier = modifier,
        actions = {
            IconButton(onClick = { edit(null) }, enabled = canEdit && sources.size < 8) {
                Icon(COUIIcons.Add, stringResource(Res.string.ota_add), Modifier.size(24.dp))
            }
        }, overlays = {
            val pending = removal
            CouiOverlayDialog(show = pending != null, title = stringResource(Res.string.ota_remove),
                summary = stringResource(Res.string.ota_remove_question, pending?.name.orEmpty()),
                onDismissRequest = { removal = null }) {
                DialogButtonBar(
                    negative = DialogButtonBarAction(stringResource(Res.string.ios_cancel), recommended = true) { removal = null },
                    positive = DialogButtonBarAction(stringResource(Res.string.ota_remove),
                        enabled = pending != null && pending in sources && refreshingUrl != pending.url) {
                        if (pending != null && pending in sources && refreshingUrl != pending.url) center?.saveSources(sources - pending)
                        removal = null
                    },
                )
            }
            CouiOverlayDialog(show = showEditor, title = stringResource(if (editingUrl == null) Res.string.ota_add else Res.string.ota_edit),
                onDismissRequest = { showEditor = false }, customContent = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    InputView(value = draftUrl, onValueChange = { if (it.length <= 4096) { draftUrl = it; invalidSource = false } },
                        title = stringResource(Res.string.ota_source), modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp))
                    InputView(value = draftName, onValueChange = {
                        if (it.length <= 60 && it.none(Char::isISOControl)) draftName = it
                    }, title = stringResource(Res.string.ota_tab_name), modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp))
                    if (invalidSource) Text(stringResource(Res.string.ota_add_failed), Modifier.fillMaxWidth().padding(horizontal = 16.dp), color = COUITheme.colorScheme.error, style = COUITheme.textStyles.bodyS)
                }
            }) {
                DialogButtonBar(
                    negative = DialogButtonBarAction(stringResource(Res.string.ios_cancel), onClick = { showEditor = false }),
                    positive = DialogButtonBarAction(stringResource(Res.string.ota_save_source),
                        enabled = canEdit && draftUrl.isNotBlank(), recommended = true, onClick = ::saveSource),
                )
            }
        }) {
        item("built-in") {
            PreferenceCategory(title = stringResource(Res.string.ota_builtin))
            RowsCard { item { BasicComponent(title = stringResource(Res.string.ota_official), summary = stringResource(Res.string.ota_builtin_notice)) } }
        }
        item("user-subscriptions") {
            PreferenceCategory(title = stringResource(Res.string.ota_subscriptions))
            if (sources.isEmpty()) Text(stringResource(Res.string.ota_no_sources), Modifier.padding(horizontal = 24.dp),
                color = COUITheme.colorScheme.labelSecondary, style = COUITheme.textStyles.bodyS)
        }
        sources.forEach { source ->
            item(source.url) {
                val feed = center?.feeds?.get(model to source.url)
                val status = when {
                    refreshingUrl == source.url -> stringResource(Res.string.device_acceptance_fwc_checking)
                    feed != null -> stringResource(Res.string.ota_source_count, feed.packages.size)
                    center?.feeds?.containsKey(model to source.url) == true -> stringResource(Res.string.ota_feed_failed)
                    else -> firmwareHost(source.url).orEmpty()
                }
                RowsCard {
                    item { SwitchPreference(title = source.name, summary = status, checked = source.enabled,
                        onCheckedChange = { enabled -> center?.saveSources(sources.map { if (it.url == source.url) it.copy(enabled = enabled) else it }) }) }
                    item { BasicComponent(title = stringResource(Res.string.ota_edit), enabled = canEdit, onClick = { edit(source) }) }
                    item { BasicComponent(title = stringResource(Res.string.ota_remove), enabled = refreshingUrl != source.url,
                        onClick = { removal = source }) }
                }
            }
        }
    }
}

@Composable
internal fun AndroidDeviceOtaPushPage(
    onBack: () -> Unit, modifier: Modifier = Modifier, state: AppState? = null, identity: AppFeatureIdentity? = null,
    wsFirmware: Boolean = false,
) {
    val model = androidDeviceMeterModel(state)
    val owned = androidDeviceOwnedMeter(state)
    val ae3 = model in setOf("AE3", "AE3PRO", "AE3I", "AE3IPRO")
    val feedback = rememberDevicePageFeedback()
    val host = deviceHostSnapshot()
    val meter = host.meter
    val busy = meter["busy"] == JsonPrimitive(true)
    val connecting = meter["connecting"] == JsonPrimitive(true)
    val linked = meter["connected"] == JsonPrimitive(true)
    val wifiAddress = meter.text("wifiAddress")
    val wifiVersion = meter.text("wifiVersion")
    val wifiNeedsCheck = meter["wifiNeedsCheck"] == JsonPrimitive(true) && wifiVersion.isBlank()
    val hasWifi = wifiAddress.isNotBlank() || wifiNeedsCheck
    val phase = meter.text("phase")
    val readingWifi = phase == "wifi_check"
    val transferring = busy && phase.isNotBlank() && !readingWifi && phase != "verify"
    val listState = rememberLazyListState()
    LaunchedEffect(transferring) { if (transferring) listState.scrollToItem(0) }
    val ready = meter["packageReady"] == JsonPrimitive(true)
    val center = LocalFirmwareCenter.current
    val session = LocalDeviceHostSession.current
    val showTransport = owned && wsFirmware
    var bluetooth by remember(identity, showTransport) { mutableStateOf(false) }
    val defaultPort = (session?.defaultFlashPort ?: 10086).toString()
    var port by remember(identity, defaultPort) { mutableStateOf(defaultPort) }
    val validPort = (port.toIntOrNull() ?: 0) in 1..65535
    val sppAvailable = session?.supportsBluetoothOta == true
    val paired = (meter["pairedMeters"] as? JsonArray)?.mapNotNull { it as? JsonObject }
    var selected by remember(bluetooth, paired) { mutableStateOf("") }
    val peer = paired?.firstOrNull { it.text("id") == selected }
    val canSend = host.foreground && !busy && !connecting && ready
    val canPush = owned && canSend && if (bluetooth) sppAvailable && peer != null else linked && !wifiNeedsCheck
    var downloaded by remember { mutableStateOf<DownloadedFirmware?>(null) }
    var downloadReady by remember { mutableStateOf(false) }
    var importedPackageId by remember { mutableStateOf("") }
    var logsExpanded by remember { mutableStateOf(false) }
    LaunchedEffect(center, identity, session) {
        val pending = center?.take(identity) ?: return@LaunchedEffect
        downloaded = pending
        var accepted = false
        try {
            accepted = owned && session?.loadFirmware(pending.file, pending.pkg.localOnly) == true
            downloadReady = accepted
            importedPackageId = session?.state?.value?.meter?.text("packageId").orEmpty()
            if (!accepted) feedback.notice("DEVICE_PACKAGE_INVALID")
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { feedback.notice((failure as? AppFailure)?.code ?: "DEVICE_PACKAGE_INVALID") }
        finally { if (!accepted) pending.file.discard() }
    }
    val showingDownload = downloaded?.takeIf { !downloadReady || importedPackageId == meter.text("packageId") }
    var review by remember(bluetooth, selected, sppAvailable) { mutableStateOf<AndroidDeviceMeterReview?>(null) }
    var leave by remember { mutableStateOf(false) }
    LaunchedEffect(meter.text("revision"), host.foreground) { if (review?.command?.params?.get("revision") != meter.text("revision") || !host.foreground) review = null }
    fun back() { if (busy && !readingWifi && phase != "verify") leave = true else onBack() }
    val registerBack = LocalFirmwareBackHandler.current
    val latestBack by rememberUpdatedState { back() }
    DisposableEffect(registerBack) {
        registerBack { latestBack() }
        onDispose { registerBack(null) }
    }
    fun offer(action: DeviceHostAction) {
        if (action == DeviceHostAction.MeterBluetoothPush) {
            if (!canPush || !bluetooth || peer == null) return
            review = AndroidDeviceMeterReview(Res.string.ota_spp_send, DeviceHostCommand(action, mapOf(
                "packageId" to meter.text("packageId"), "revision" to meter.text("revision"), "id" to selected, "flash" to "true",
            )), Res.string.ota_spp_confirm, peer.text("name"))
            return
        }
        // Wi-Fi 传完自动请求刷写。
        if (action == DeviceHostAction.MeterFlash && !validPort) return
        val title = if (action == DeviceHostAction.MeterPhoneOta) Res.string.device_parity_cmota_phone_ota else Res.string.device_parity_cmota_flash
        val summary = if (action == DeviceHostAction.MeterPhoneOta) Res.string.device_wiring_phone_confirm else Res.string.device_parity_cmota_confirm_flash
        review = AndroidDeviceMeterReview(title, DeviceHostCommand(action, mapOf("packageId" to meter.text("packageId"),
            "revision" to meter.text("revision"), "flash" to "true") +
            (if (action == DeviceHostAction.MeterFlash) mapOf("port" to port) else emptyMap())), summary)
    }
    CouiPage(title = stringResource(Res.string.ota_flash_title),
        onBack = ::back, modifier = modifier, listState = listState, snackbarHostState = feedback.snackbar,
        overlays = {
            AndroidDeviceMeterReviewDialog(review, feedback) { review = null }
            CouiOverlayDialog(show = leave, title = stringResource(Res.string.device_wiring_leave), summary = stringResource(
                if (phase == "spp_install") Res.string.ota_spp_unknown else Res.string.device_wiring_leave_body), onDismissRequest = { leave = false }) {
                DialogButtonBar(negative = DialogButtonBarAction(stringResource(Res.string.ota_stay), recommended = true) { leave = false },
                    positive = DialogButtonBarAction(stringResource(Res.string.ota_leave)) { leave = false; onBack() })
            }
        }) {
        if (transferring || !busy && (meter.text("result").isNotBlank() || meter.text("error").isNotBlank())) item("progress") {
            Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 16.dp)) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (transferring) {
                        val percent = if (phase == "data") (meter["progress"] as? JsonPrimitive)?.intOrNull?.coerceIn(0, 100) else null
                        OtaProgress(stringResource(when (phase) {
                            "spp_install" -> Res.string.ota_spp_install
                            "spp_verify" -> Res.string.device_acceptance_cmota_phase_verify
                            "port_wait" -> Res.string.device_acceptance_cmota_phase_port_wait
                            "data" -> if (percent == 100) Res.string.device_acceptance_cmota_phase_wait else Res.string.device_acceptance_cmota_phase_data
                            "drain", "trigger" -> Res.string.device_wiring_flash_drain
                            "wait" -> Res.string.device_wiring_flash_wait
                            else -> Res.string.device_acceptance_cmota_phase_connect
                        }), percent)
                        Text(stringResource(Res.string.ota_keep_power), style = COUITheme.textStyles.bodyS, color = COUITheme.colorScheme.labelSecondary)
                    } else {
                        Text(when {
                            meter.text("result") == "spp_unknown" -> stringResource(Res.string.ota_spp_unknown)
                            meter.text("result") == "spp_installing" && meter.text("error").isBlank() ->
                                stringResource(Res.string.ota_spp_installing, meter.text("sppHash"))
                            meter.text("result") == "flash_not_sent" -> stringResource(Res.string.device_wiring_flash_not_sent)
                            meter.text("result") == "flash_unconfirmed" -> stringResource(Res.string.device_wiring_flash_unconfirmed)
                            meter.text("result") == "outcome_unknown" -> stringResource(Res.string.device_wiring_transfer_unknown)
                            meter.text("error").isNotBlank() -> stringResource(deviceNotice(meter.text("error")))
                            meter.text("result") == "flash_no_reply" -> stringResource(Res.string.device_wiring_flash_no_reply)
                            meter.text("result") == "flash_disconnected" -> stringResource(Res.string.device_wiring_flash_disconnected)
                            meter.text("result") == "flash_reply" -> stringResource(Res.string.device_wiring_flash_reply)
                            meter.text("result") == "transferred" -> stringResource(Res.string.device_wiring_transfer_complete)
                            else -> stringResource(Res.string.device_wiring_transfer_unknown)
                        }, style = COUITheme.textStyles.bodyM,
                            color = if (meter.text("error").isNotBlank()) COUITheme.colorScheme.error else COUITheme.colorScheme.labelPrimary)
                    }
                }
            }
        }
        if (showTransport && !transferring) item("transport") {
            SegmentButton(items = listOf(stringResource(Res.string.ota_wifi), stringResource(Res.string.ota_bluetooth)),
                selectedIndex = if (bluetooth) 1 else 0, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 16.dp),
                onSelectedIndexChange = { if (!busy && !connecting) {
                    if (it == 1 && meter["scanning"] == JsonPrimitive(true)) feedback.host(DeviceHostAction.MeterStop, emptyMap())
                    bluetooth = it == 1
                } })
        }
        item("package") {
            val transfer = showingDownload
            val name = transfer?.pkg?.version?.ifBlank { transfer.file.name } ?: meter.text("packageName")
            val bytes = transfer?.file?.bytes ?: meter.text("packageBytes").toLongOrNull()
            val size = bytes?.let { stringResource(Res.string.ota_mib, firmwareMiB(it)) }
            val verification = when {
                phase == "verify" -> Res.string.device_acceptance_cmota_phase_verify
                meter["localOnly"] == JsonPrimitive(true) -> Res.string.device_parity_cmota_ae3_hint
                ready && transfer != null && transfer.pkg.sha256.isNotBlank() -> Res.string.ota_hash_verified
                ready && transfer != null -> Res.string.ota_size_verified
                ready -> Res.string.device_wiring_package_ready
                transfer != null || meter.containsKey("packageReady") -> Res.string.device_wiring_package_failed
                else -> null
            }
            val detail = listOfNotNull(transfer?.source, size, verification?.let { stringResource(it) }).joinToString(" · ")
            RowsCard {
                item { BasicComponent(
                    title = name.ifBlank { stringResource(Res.string.device_parity_cmota_pack) },
                    summary = detail.ifBlank { null },
                    startAction = { Icon(COUIIcons.Layers, null, Modifier.size(24.dp), tint = COUITheme.colorScheme.primary) },
                    endActions = {
                        if (!transferring && (transfer == null || !downloadReady)) Button(
                            onClick = { downloaded = null; feedback.host(DeviceHostAction.MeterPickPackage, emptyMap()) },
                            enabled = owned && !busy, minWidth = 0.dp, materialBackdrop = false,
                        ) { Text(stringResource(Res.string.device_parity_cmota_pick)) }
                    },
                ) }
                if (phase == "verify") item { LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 16.dp)) }
                if (meter.text("targetVersion").isNotBlank()) item { BasicComponent(
                    title = stringResource(Res.string.device_wiring_target), summary = meter.text("targetVersion")) }
            }
        }
        if (bluetooth) item("paired_meters") {
            RowsCard {
                if (!sppAvailable) item { BasicComponent(summary = stringResource(Res.string.ota_spp_unavailable)) }
                else {
                    item { BasicComponent(title = stringResource(Res.string.ota_spp_devices),
                        summary = stringResource(if (paired?.isEmpty() == true) Res.string.ota_spp_empty else Res.string.ota_spp_pair),
                        enabled = !busy && host.foreground, onClick = {
                            feedback.host(DeviceHostAction.MeterBluetoothPeers, emptyMap())
                        }) }
                    paired.orEmpty().forEach { device -> item {
                        RadioButtonPreference(title = device.text("name"), selected = selected == device.text("id"),
                            enabled = !busy && host.foreground, onClick = { selected = device.text("id") })
                    } }
                }
            }
        } else item("connection") {
            val scanning = meter["scanning"] == JsonPrimitive(true)
            val peers = (meter["peers"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
            RowsCard {
                item { BasicComponent(
                    title = stringResource(if (hasWifi) Res.string.device_wiring_wifi_current else Res.string.ota_connection_status),
                    summary = when {
                        hasWifi -> meter.text("wifiName").ifBlank { stringResource(Res.string.device_wiring_wifi_hidden) }
                        linked -> meter.text("peerName").ifBlank { null }
                        else -> null
                    },
                    startAction = { Icon(COUIIcons.SearchDevice, null, Modifier.size(24.dp), tint = COUITheme.colorScheme.primary) },
                    endActions = {
                        Text(stringResource(if (linked) Res.string.device_acceptance_cmota_link_ok else Res.string.device_parity_cmota_link_none),
                            style = COUITheme.textStyles.bodyS,
                            color = if (linked) COUITheme.colorScheme.primary else COUITheme.colorScheme.labelSecondary)
                    },
                ) }
                if (transferring) return@RowsCard
                if (linked && !hasWifi && meter.text("groupOwner").isNotBlank()) item {
                    BasicComponent(title = stringResource(Res.string.device_parity_cmota_owner_addr),
                        summary = meter.text("groupOwner") + " · " + stringResource(Res.string.device_acceptance_cmota_role_client))
                }
                if (hasWifi && wifiAddress.isBlank()) {
                    item { BasicComponent(summary = stringResource(if (meter["wifiOnline"] == JsonPrimitive(true))
                        Res.string.device_wiring_wifi_online else Res.string.device_wiring_wifi_unavailable)) }
                }
                if (wifiAddress.isNotBlank()) {
                    item { BasicComponent(title = stringResource(if (wifiNeedsCheck) Res.string.device_wiring_wifi_candidate else Res.string.device_wiring_wifi_target),
                        summary = stringResource(Res.string.device_wiring_wifi_addresses, meter.text("wifiPhone"), wifiAddress)) }
                    item { BasicComponent(summary = stringResource(when {
                        meter.text("error") == "DEVICE_WIFI_VERSION_FAILED" -> Res.string.device_wiring_wifi_failed
                        meter.text("error") == "DEVICE_WIFI_OPTIONAL_VERSION_FAILED" -> Res.string.device_wiring_wifi_optional_failed
                        wifiVersion.isNotBlank() -> Res.string.device_wiring_wifi_verified
                        meter["wifiNeedsCheck"] == JsonPrimitive(false) -> Res.string.device_wiring_wifi_known
                        else -> Res.string.device_wiring_wifi_hint
                    })) }
                    item { Button(onClick = {
                        feedback.host(DeviceHostAction.MeterDetect, mapOf("wifiOta" to "true", "revision" to meter.text("revision")))
                    }, enabled = owned && !busy && !connecting && host.foreground,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp), materialBackdrop = false,
                        colors = if (wifiNeedsCheck) ButtonDefaults.buttonColorsPrimary() else ButtonDefaults.buttonColors()) {
                        Text(stringResource(if (readingWifi) Res.string.device_wiring_wifi_reading else Res.string.device_wiring_wifi_read))
                    } }
                    if (readingWifi) item { LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) }
                }
                item { Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { feedback.host(DeviceHostAction.MeterScan, emptyMap()) }, enabled = owned && !busy && !connecting,
                        modifier = Modifier.weight(1f), minWidth = 0.dp, materialBackdrop = false,
                        colors = if (hasWifi || linked) ButtonDefaults.buttonColors() else ButtonDefaults.buttonColorsPrimary()) {
                        Text(stringResource(when {
                            scanning -> Res.string.device_wiring_stop_scan
                            hasWifi -> Res.string.device_wiring_wifi_direct
                            linked -> Res.string.device_parity_cmota_scan
                            else -> Res.string.ota_connect
                        }))
                    }
                    if (connecting || scanning || (linked && !hasWifi)) {
                        Button(onClick = { feedback.host(DeviceHostAction.MeterStop, emptyMap()) }, enabled = !busy,
                            modifier = Modifier.weight(1f), minWidth = 0.dp, materialBackdrop = false) {
                            Text(stringResource(if (linked && !connecting) Res.string.device_acceptance_disconnect else Res.string.device_parity_cmota_stop_connect))
                        }
                    }
                } }
                peers.forEach { peer -> item {
                    val connectedThis = peer["connected"] == JsonPrimitive(true)
                    val connectingThis = peer["connecting"] == JsonPrimitive(true)
                    BasicComponent(title = peer.text("name").ifBlank { peer.text("id") },
                        summary = (if (peer.text("name").isBlank()) "" else peer.text("id") + " · ") + stringResource(when {
                            connectedThis -> Res.string.device_acceptance_cmota_peer_connected
                            connectingThis -> Res.string.device_acceptance_cmota_peer_connecting
                            peer["preferred"] == JsonPrimitive(true) -> Res.string.device_acceptance_cmota_peer_car
                            else -> Res.string.device_acceptance_cmota_peer_avail
                        }), endActions = {
                            Button(onClick = {
                                if (connectedThis || connectingThis) feedback.host(DeviceHostAction.MeterStop, emptyMap())
                                else feedback.host(DeviceHostAction.MeterConnect, mapOf("id" to peer.text("id")))
                            }, enabled = owned && !busy, minWidth = 0.dp, materialBackdrop = false,
                                colors = if (connectedThis || connectingThis) ButtonDefaults.buttonColors() else ButtonDefaults.buttonColorsPrimary()) {
                                Text(stringResource(when {
                                    connectedThis -> Res.string.device_acceptance_disconnect
                                    connectingThis -> Res.string.device_parity_cmota_stop_connect
                                    peer["selected"] == JsonPrimitive(true) -> Res.string.device_acceptance_cmota_peer_connect
                                    else -> Res.string.device_acceptance_cmota_peer_pick
                                }))
                            }
                        })
                } }
                if ((!hasWifi && !linked) || peers.isNotEmpty() || connecting || scanning) item { BasicComponent(summary = if (peers.isNotEmpty()) stringResource(Res.string.device_acceptance_cmota_peer_found, peers.size) else stringResource(when {
                    connecting -> Res.string.device_acceptance_cmota_peer_connecting
                    scanning -> Res.string.device_acceptance_cmota_peer_scanning
                    else -> Res.string.device_parity_cmota_peer_none
                })) }
            }
        }
        if (!transferring) item("flash") {
            Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 16.dp)) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(COUIIcons.Info, null, Modifier.size(20.dp), tint = COUITheme.colorScheme.error)
                        Text(stringResource(Res.string.device_parity_cmota_warn_title), style = COUITheme.textStyles.headlineXS,
                            color = COUITheme.colorScheme.error)
                    }
                    Text(stringResource(if (bluetooth) Res.string.ota_spp_warn else Res.string.device_parity_cmota_warn_lines),
                        style = COUITheme.textStyles.bodyM)
                    if (!bluetooth && !busy) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            InputView(value = port, onValueChange = { value ->
                                if (value.length <= 5 && value.all { it in '0'..'9' }) port = value
                            }, title = stringResource(Res.string.ota_flash_port), modifier = Modifier.weight(1f))
                            Button(onClick = { port = defaultPort }, enabled = port != defaultPort, materialBackdrop = false) {
                                Text(stringResource(Res.string.ota_port_reset))
                            }
                        }
                        if (!validPort) Text(stringResource(Res.string.ota_port_invalid), color = COUITheme.colorScheme.error,
                            style = COUITheme.textStyles.bodyS)
                    }
                    Button(onClick = { offer(if (bluetooth) DeviceHostAction.MeterBluetoothPush else DeviceHostAction.MeterFlash) },
                        enabled = canPush && (bluetooth || validPort), modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColorsPrimary(), materialBackdrop = false) {
                        Text(stringResource(if (bluetooth) Res.string.ota_spp_send else Res.string.ota_flash_start))
                    }
                    if (!bluetooth) Button(onClick = { offer(DeviceHostAction.MeterPhoneOta) }, enabled = canPush, modifier = Modifier.fillMaxWidth(),
                        materialBackdrop = false) { Text(stringResource(Res.string.device_parity_cmota_phone_ota)) }
                }
            }
        }
        item("log") {
            RowsCard {
                item { BasicComponent(title = stringResource(Res.string.device_parity_cmota_log),
                    startAction = { Icon(COUIIcons.Tasks, null, Modifier.size(24.dp), tint = COUITheme.colorScheme.primary) },
                    endActions = { Text(stringResource(if (logsExpanded) Res.string.ota_log_collapse else Res.string.ota_log_expand),
                        style = COUITheme.textStyles.bodyS, color = COUITheme.colorScheme.labelSecondary) },
                    onClick = { logsExpanded = !logsExpanded }) }
                if (logsExpanded) {
                    if (meter["iosHost"] == JsonPrimitive(true)) item {
                        BasicComponent(title = "诊断仪表 OTA 端口（仅 TCP 连接）",
                            summary = "探测 3 个候选 IP 的 10086 / 10950；不发送数据、不刷写",
                            onClick = { feedback.host(DeviceHostAction.MeterPortDiagnostic, emptyMap()) })
                    }
                    item { BasicComponent(title = stringResource(Res.string.device_parity_cmota_copy),
                        onClick = { feedback.host(DeviceHostAction.MeterCopyLog, emptyMap()) }) }
                    item {
                        val lines = (meter["log"] as? JsonArray).orEmpty()
                        val scroll = rememberScrollState()
                        LaunchedEffect(lines, scroll.maxValue) {
                            if (scroll.maxValue != Int.MAX_VALUE) scroll.scrollTo(scroll.maxValue)
                        }
                        Text(lines.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.joinToString("\n").ifBlank { "—" },
                            Modifier.fillMaxWidth().padding(16.dp).heightIn(max = 240.dp).verticalScroll(scroll), style = COUITheme.textStyles.bodyS)
                    }
                }
            }
        }
        if (!bluetooth && !transferring && owned && (ae3 || model == "AE5I") && meter["wifiNeedsCheck"] != JsonPrimitive(true)) item("meter_controls") {
            AndroidDeviceMeterControls(onReview = { review = it }, feedback = feedback, audioOnly = ae3)
        }
    }
}

@Composable
private fun OtaProgress(label: String, percent: Int?) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(label, Modifier.weight(1f), style = COUITheme.textStyles.bodyM)
            // COUI 进度条已提供读屏进度，数字仅用于视觉展示。
            if (percent != null) Text("$percent%", Modifier.clearAndSetSemantics { },
                style = COUITheme.textStyles.headlineS, color = COUITheme.colorScheme.primary)
        }
        LinearProgressIndicator(Modifier.fillMaxWidth(), progress = percent?.div(100f), height = 8.dp)
    }
}
