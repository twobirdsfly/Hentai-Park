package com.hentaipark.hentai_park

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.PluginOffer

// 添加站点流程：地址输入 → 源仓库列表 → 安装确认。页面和弹窗共用同一套状态，
// 避免为了加一个站点跳转到其它页面。
@Composable
internal fun SiteInstallFlow(
    prefs: ReaderPreferences,
    visible: Boolean,
    onDismiss: () -> Unit,
    onInstalled: () -> Unit,
) {
    if (!visible) return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val version = remember { context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty() }
    var address by rememberSaveable { mutableStateOf("") }
    var repository by remember { mutableStateOf<List<JSONObject>?>(null) }
    var installedKeys by remember { mutableStateOf(emptySet<String>()) }
    var selectedIds by remember { mutableStateOf(emptySet<String>()) }
    var offer by remember { mutableStateOf<PluginOffer?>(null) }
    var batchOffers by remember { mutableStateOf<List<PluginOffer>?>(null) }
    var batchPreviewFailed by remember { mutableStateOf(emptyList<String>()) }
    var progress by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var installedAny by remember { mutableStateOf(false) }
    var batchDone by remember { mutableStateOf(false) }
    val currentBatch by rememberUpdatedState(batchOffers)
    DisposableEffect(offer) { val saved = offer; onDispose { saved?.close() } }
    DisposableEffect(Unit) { onDispose { currentBatch?.forEach { it.close() } } }
    fun entryId(entry: JSONObject) = entry.optText("key") ?: entry.optString("url")
    fun entryName(entry: JSONObject) = entry.optText("name") ?: entry.optText("key").orEmpty()
    fun work(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        message = null
        progress = null
        scope.launch {
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { message = "站点加载失败，请重试" }
            finally { busy = false; progress = null }
        }
    }
    fun close() {
        if (busy) return
        val refresh = installedAny
        repository = null
        selectedIds = emptySet()
        batchPreviewFailed = emptyList()
        batchOffers?.forEach { it.close() }
        batchOffers = null
        batchDone = false
        installedAny = false
        offer?.close()
        offer = null
        message = null
        progress = null
        if (refresh) onInstalled() else onDismiss()
    }
    if (offer == null && batchOffers == null && repository == null) {
        var pasteFailed by remember { mutableStateOf(false) }
        AlertDialog(onDismissRequest = { if (!busy) close() }, title = { Text(prefs.tr("添加站点")) }, text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = address, onValueChange = { address = it; pasteFailed = false; message = null },
                    enabled = !busy, singleLine = true, label = { Text("HTTPS URL") },
                    trailingIcon = {
                        TextButton(enabled = !busy, onClick = {
                            try {
                                val clipboard = context.getSystemService(android.content.ClipboardManager::class.java)
                                val clip = clipboard?.primaryClip
                                if (clip != null && clip.itemCount > 0) clip.getItemAt(0).text?.let { address = it.toString().trim() }
                                pasteFailed = false
                            } catch (_: SecurityException) { pasteFailed = true }
                        }) { Text(prefs.tr("粘贴")) }
                    })
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (pasteFailed) Text(prefs.tr("无法读取剪贴板，请重试"), color = MaterialTheme.colorScheme.error)
                message?.let { Text(prefs.tr(it), color = MaterialTheme.colorScheme.error) }
            }
        }, dismissButton = { TextButton(enabled = !busy, onClick = ::close) { Text(prefs.tr("取消")) } }, confirmButton = {
            TextButton(enabled = address.isNotBlank() && !busy, onClick = {
                val target = address.trim()
                work {
                    if (android.net.Uri.parse(target).lastPathSegment?.endsWith(".json", true) == true) {
                        val loaded = JSONArray(sourceCall(context, prefs.proxy) { s, r -> s.pluginRepository(target, r) }).objects()
                        val existing = runCatching {
                            JSONObject(sourceCall(context, prefs.proxy) { s, r -> s.pluginRegistry(r) })
                                .getJSONArray("sources").objects().mapNotNull { it.optText("key") }.toSet()
                        }.getOrDefault(emptySet())
                        installedKeys = existing
                        selectedIds = emptySet()
                        val hasLink = loaded.any { !it.isNull("linkVersion") }
                        if (loaded.size == 1 && !hasLink) {
                            val entry = loaded.first()
                            offer = sourceCall(context, prefs.proxy) { s, r ->
                                s.previewRepositoryPlugin(entry.getString("url"),
                                    entry.optText("sha256"), entry.getString("repositoryUrl"),
                                    entry.optText("key"), version, r)
                            }
                        } else repository = loaded
                    } else offer = sourceCall(context, prefs.proxy) { s, r -> s.previewPluginUrl(target, null, version, r) }
                }
            }) { Text(prefs.tr("预览")) }
        })
    }
    if (offer == null && batchOffers == null) repository?.let { entries ->
        val linked = entries.filterNot { it.isNull("linkVersion") }.mapNotNull { it.optText("key") }
        val allIds = entries.map(::entryId)
        val allSelected = allIds.isNotEmpty() && allIds.all { it in selectedIds }
        val chosen = entries.filter { entryId(it) in selectedIds }
        AlertDialog(onDismissRequest = { if (!busy) close() }, title = { Text(prefs.tr("添加站点")) }, text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (entries.isNotEmpty()) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(prefs.tr("已选 {count}", mapOf("count" to chosen.size.toString())),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        TextButton(enabled = !busy, onClick = {
                            selectedIds = if (allSelected) emptySet() else allIds.toSet()
                        }) { Text(prefs.tr(if (allSelected) "取消全选" else "全选")) }
                    }
                }
                if (busy) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    progress?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                message?.let { Text(prefs.tr(it), color = MaterialTheme.colorScheme.error) }
                LazyColumn(Modifier.weight(1f, fill = false)) {
                    if (linked.isNotEmpty()) item {
                        Column(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(linked.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
                            Button(enabled = !busy, onClick = {
                                work {
                                    sourceCall(context, prefs.proxy) { service, request ->
                                        service.linkPluginRepository(entries.first().getString("repositoryUrl"), linked, request)
                                    }
                                    repository = null
                                    selectedIds = emptySet()
                                    onInstalled()
                                }
                            }) { Text(prefs.tr("关联已安装站点并检查更新")) }
                        }
                    }
                    if (entries.isEmpty()) item {
                        Text(prefs.tr("暂无内容"), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    items(entries, key = ::entryId) { entry ->
                        val id = entryId(entry)
                        val checked = id in selectedIds
                        val installed = entry.optText("key") in installedKeys
                        Row(
                            Modifier.fillMaxWidth()
                                .toggleable(value = checked, enabled = !busy, role = Role.Checkbox) {
                                    selectedIds = if (checked) selectedIds - id else selectedIds + id
                                }
                                .padding(horizontal = 4.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Box(Modifier.weight(1f)) {
                                RepositoryEntrySummary(prefs, entry, installed = installed)
                            }
                            Checkbox(checked = checked, onCheckedChange = null, enabled = !busy)
                        }
                    }
                }
            }
        }, dismissButton = {
            TextButton(enabled = !busy, onClick = ::close) { Text(prefs.tr("取消")) }
        }, confirmButton = {
            Button(enabled = !busy && chosen.isNotEmpty(), onClick = {
                if (chosen.size == 1) {
                    val entry = chosen.first()
                    work {
                        val next = sourceCall(context, prefs.proxy) { s, r ->
                            s.previewRepositoryPlugin(entry.getString("url"),
                                entry.optText("sha256"), entry.getString("repositoryUrl"),
                                entry.optText("key"), version, r)
                        }
                        offer = next
                    }
                } else {
                    work {
                        val prepared = mutableListOf<PluginOffer>()
                        val failed = mutableListOf<String>()
                        for ((i, entry) in chosen.withIndex()) {
                            progress = "${prefs.tr("正在下载并检查站点脚本…")} ${i + 1} / ${chosen.size}"
                            try {
                                prepared.add(sourceCall(context, prefs.proxy) { s, r ->
                                    s.previewRepositoryPlugin(entry.getString("url"),
                                        entry.optText("sha256"), entry.getString("repositoryUrl"),
                                        entry.optText("key"), version, r)
                                })
                            } catch (e: CancellationException) {
                                prepared.forEach { it.close() }
                                throw e
                            } catch (_: Exception) {
                                failed.add(entryName(entry))
                            }
                        }
                        if (prepared.isEmpty()) {
                            message = "站点加载失败，请重试"
                        } else {
                            batchPreviewFailed = failed
                            batchDone = false
                            batchOffers = prepared
                        }
                    }
                }
            }) {
                val label = if (chosen.isEmpty()) prefs.tr("安装") else "${prefs.tr("安装")} (${chosen.size})"
                Text(label)
            }
        })
    }
    batchOffers?.let { candidates ->
        AlertDialog(onDismissRequest = { if (!busy) close() },
            title = { Text("${prefs.tr("安装")} (${candidates.size})") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!batchDone) {
                        Text(prefs.tr("确认前请核对插件来源和版本。"), style = MaterialTheme.typography.bodySmall)
                        Text(prefs.tr("站点脚本会以你的身份访问上述站点。只安装你信任的来源。"),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (batchPreviewFailed.isNotEmpty() && !batchDone) {
                        Text(prefs.tr("未完成：{items}", mapOf("items" to batchPreviewFailed.joinToString("、"))),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                    if (busy) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        progress?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    message?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                    LazyColumn(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(candidates) { candidate ->
                            val info = remember(candidate) { JSONObject(candidate.description()) }
                            val manifest = info.optJSONObject("manifest")
                            val name = manifest?.optText("name") ?: manifest?.optText("key").orEmpty()
                            val meta = listOfNotNull(
                                manifest?.optText("category")?.let { prefs.tr(domainNames[it] ?: it) },
                                manifest?.optText("version")?.let { "v$it" },
                                manifest?.optText("type")?.let { prefs.tr(typeName(it)) },
                            ).joinToString(" · ")
                            val domains = manifest?.optJSONArray("domains")?.let { arr ->
                                List(arr.length()) { arr.optString(it) }.filter(String::isNotBlank).joinToString(", ")
                            }.orEmpty()
                            val hash = info.optText("sha256").orEmpty()
                            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                if (meta.isNotBlank()) Text(meta, style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                                manifest?.optText("description")?.let {
                                    Text(it, style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                                if (domains.isNotBlank()) Text("${prefs.tr("所属站点")}: $domains",
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                if (hash.isNotBlank()) Text("SHA-256 $hash",
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = {
                    if (batchDone) {
                        close()
                    } else {
                        batchOffers?.forEach { it.close() }
                        batchOffers = null
                        batchPreviewFailed = emptyList()
                        message = null
                    }
                }) { Text(prefs.tr(if (batchDone) "完成" else "取消")) }
            },
            confirmButton = {
                if (!batchDone) Button(enabled = !busy, onClick = {
                    work {
                        val failures = batchPreviewFailed.toMutableList()
                        var succeeded = 0
                        for ((i, candidate) in candidates.withIndex()) {
                            val label = runCatching {
                                val m = JSONObject(candidate.description()).optJSONObject("manifest")
                                m?.optText("name") ?: m?.optText("key").orEmpty()
                            }.getOrDefault("")
                            progress = "${prefs.tr("正在安装…")} ${i + 1} / ${candidates.size}"
                            try {
                                sourceCall(context, prefs.proxy) { s, r -> s.applyPluginChange(context, candidate, r) }
                                succeeded++
                                installedAny = true
                            } catch (e: CancellationException) { throw e }
                            catch (_: Exception) { if (label.isNotBlank()) failures.add(label) }
                        }
                        if (succeeded > 0) prefs.displayOrder.clear()
                        if (failures.isEmpty()) {
                            repository = null
                            selectedIds = emptySet()
                            batchOffers?.forEach { it.close() }
                            batchOffers = null
                            batchPreviewFailed = emptyList()
                            installedAny = false
                            onInstalled()
                        } else {
                            batchDone = true
                            message = prefs.tr("未完成：{items}", mapOf("items" to failures.joinToString("、")))
                        }
                    }
                }) { Text(prefs.tr("安装")) }
            })
    }
    offer?.let { candidate ->
        PluginReview(prefs, candidate, busy, message, cancel = {
            if (!busy) {
                offer?.close()
                offer = null
                message = null
                if (repository == null) close()
            }
        }) {
            work {
                sourceCall(context, prefs.proxy) { s, r -> s.applyPluginChange(context, candidate, r) }
                prefs.displayOrder.clear()
                repository = null
                selectedIds = emptySet()
                offer = null
                onInstalled()
            }
        }
    }
}

@Composable
internal fun RepositoryEntrySummary(prefs: ReaderPreferences, entry: JSONObject, installed: Boolean = false) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(entry.optText("name") ?: entry.optText("key").orEmpty(),
            modifier = Modifier.fillMaxWidth(),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.primary)
        val detail = listOfNotNull(
            entry.optText("category")?.let { prefs.tr(domainNames[it] ?: it) },
            entry.optText("version")?.let { "v$it" },
            entry.optText("type")?.let { type -> prefs.tr(typeName(type)) },
            if (installed) prefs.tr("已安装") else null,
        ).joinToString(" · ")
        if (detail.isNotBlank()) Text(detail, style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        entry.optText("description")?.let { summary ->
            Text(summary, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

internal fun JSONObject.optText(field: String): String? =
    if (isNull(field)) null else optString(field).trim().takeIf(String::isNotEmpty)

// 内容类型的中文名。与发现页分类名保持同一套叫法。
internal fun typeName(type: String): String = when (type) {
    "video" -> "视频"
    "comic" -> "漫画"
    "novel" -> "小说"
    "voice" -> "音频"
    "game" -> "游戏"
    "tavern" -> "酒馆"
    "article" -> "文章"
    else -> type
}
