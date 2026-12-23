package com.hentaipark.hentai_park

import android.content.Context
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONObject

internal const val translationNotice = "内置翻译会将所选标题、简介、标签、评论、正文、字幕、弹幕及搜索词发送至 Google 翻译。若遇限流或连接故障，相关文字会发送至微软翻译。命中当前语言词包的内容、账号凭据、Cookie 和阅读记录不会发送。"
private val translationSlots = Semaphore(2)

// 聚合搜索按站点语言定向翻译：先判定关键词书写系统，再按站点声明的语言挑选翻译目标。
// 站点语言不在八种翻译目标里时退回英文（这类站点标题通常是罗马字或英文）。
private val curatedSearchTerms: Map<Pair<String, String>, String> = mapOf(
    ("抖音" to "en") to "tiktok",
    ("抖音" to "ja") to "ティックトック",
    ("抖音" to "ko") to "틱톡",
    ("原神" to "en") to "genshin impact",
    ("原神" to "ja") to "原神",
    ("原神" to "ko") to "원신",
    ("牛头人" to "en") to "ntr",
    ("牛头人" to "ja") to "寝取り",
    ("黑丝" to "en") to "black stockings",
    ("黑丝" to "ja") to "黒スト",
    ("白丝" to "en") to "white stockings",
    ("白丝" to "ja") to "白スト",
    ("丝袜" to "en") to "stockings",
    ("丝袜" to "ja") to "ストッキング",
    ("女仆" to "en") to "maid",
    ("女仆" to "ja") to "メイド",
    ("人妻" to "en") to "milf",
    ("人妻" to "ja") to "人妻",
    ("无码" to "en") to "uncensored",
    ("步兵" to "en") to "uncensored",
    ("无码" to "ja") to "無修正",
    ("步兵" to "ja") to "無修正",
    ("有码" to "en") to "censored",
    ("骑兵" to "en") to "censored",
    ("里番" to "en") to "hentai",
    ("本子" to "en") to "doujinshi",
    ("巨乳" to "en") to "big breasts",
    ("百合" to "en") to "yuri",
    ("耽美" to "en") to "yaoi",
    ("中文字幕" to "en") to "chinese subtitle",
)

internal fun aggregateKeywordScript(keyword: String): String? {
    val trimmed = keyword.trim()
    if (trimmed.isEmpty() || "://" in trimmed) return null
    if (trimmed.any { it in '\u3400'..'\u4dbf' || it in '\u4e00'..'\u9fff' || it in '\uf900'..'\ufaff' }) return "zh"
    if (trimmed.any { it in '\u3040'..'\u30ff' }) return "ja"
    if (trimmed.any { it in '\uac00'..'\ud7af' || it in '\u1100'..'\u11ff' }) return "ko"
    val ascii = trimmed.all { it.isLetterOrDigit() && it.code < 128 || it in " '&.-+" } && trimmed.any { it in 'A'..'Z' || it in 'a'..'z' }
    val codeLike = ' ' !in trimmed && trimmed.any { it.isDigit() } && trimmed.count { it in 'A'..'Z' || it in 'a'..'z' } <= 5
    return if (ascii && !codeLike) "en" else null
}

internal fun aggregateTargetLanguages(language: String, queryScript: String): List<String> {
    val raw = language.trim().lowercase()
    if (raw.isEmpty()) return emptyList()
    val base = raw.substringBefore('-').substringBefore('_')
    val targets = when (base) {
        "zh", "chinese" -> if (listOf("hant", "tw", "hk", "mo").any { it in raw }) listOf("zh-TW") else listOf("zh-CN")
        "multi" -> listOf("en", "ja")
        "ja", "japanese" -> listOf("ja")
        "ko", "korean" -> listOf("ko")
        "en", "english" -> listOf("en")
        "es", "spanish" -> listOf("es")
        "ru", "russian" -> listOf("ru")
        "ar", "arabic" -> listOf("ar")
        else -> listOf("en")
    }
    return targets.filter { !(queryScript == "zh" && it == "zh-CN") && it != queryScript }
}

// 站点登记的语言不可全信：中文站可能挂英文内容、英文站可能收日文内容，
// 每个站点都广播全部译词，只排除与查询词相同文字的目标。
internal fun aggregateAllTargets(queryScript: String): List<String> =
    listOf("en", "ja", "ko", "es", "ru", "ar", "zh-TW")
        .filter { it != queryScript && !(queryScript == "zh" && it == "zh-TW") }

// 每个站点拿到原词和全部语言的译词，翻译次数与站点数量无关。
internal suspend fun aggregateSiteTerms(
    context: Context, prefs: ReaderPreferences, keyword: String, sites: List<JSONObject>,
): Map<String, List<String>> = coroutineScope {
    val script = aggregateKeywordScript(keyword) ?: return@coroutineScope emptyMap()
    val trimmed = keyword.trim()
    val targets = aggregateAllTargets(script)
    if (targets.isEmpty()) return@coroutineScope emptyMap()
    val translated = HashMap<String, String>()
    val needNetwork = ArrayList<String>()
    for (target in targets) {
        val curated = curatedSearchTerms[trimmed to target]
        if (curated != null) translated[target] = curated else needNetwork.add(target)
    }
    if (needNetwork.isNotEmpty()) {
        val loaded = needNetwork.map { target ->
            async {
                target to try {
                    val res = translate(context, trimmed, target).trim()
                    if (target == "en" && res.equals("tik tok", ignoreCase = true)) "tiktok" else res
                } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { null }
            }
        }.awaitAll()
        for ((target, word) in loaded) {
            if (!word.isNullOrBlank()) translated[target] = word
        }
    }
    if (translated.isEmpty()) return@coroutineScope emptyMap()
    val extras = targets.mapNotNull { translated[it] }
    if (extras.isEmpty()) return@coroutineScope emptyMap()
    val terms = (listOf(trimmed) + extras).distinctBy { it.lowercase() }
    sites.associate { it.optString("key") to terms }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TranslationTargets(prefs: ReaderPreferences, selected: Set<String>, enabled: Boolean, change: (Set<String>) -> Unit) {
    Text(prefs.tr("目标语言"))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for ((code, label) in translationLanguages) {
            ParkFilterChip(code in selected, { change(if (code in selected) selected - code else selected + code) },
                label = { Text(label) }, enabled = enabled)
        }
    }
}

@Composable
internal fun KeywordTranslationButton(original: String, prefs: ReaderPreferences,
                                      submit: (List<String>) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var open by remember(original) { mutableStateOf(false) }
    var chosen by remember(open) { mutableStateOf(prefs.translateTargets) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember(open) { mutableStateOf(false) }
    var job by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    DisposableEffect(original, open) { onDispose { job?.cancel() } }
    IconButton(onClick = { open = true }) {
        Icon(painterResource(R.drawable.translate_action), prefs.tr("多语言搜索"),
            Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (open) AlertDialog(onDismissRequest = { open = false }, title = { Text(prefs.tr("多语言搜索")) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(prefs.tr("将关键词翻译为所选语言，同时搜索原词和译词并合并结果。"))
            Text(original.ifBlank { prefs.tr("请先输入搜索关键词") })
            TranslationTargets(prefs, chosen, !busy) { chosen = it }
            if (failed) Text(prefs.tr("翻译失败，请重试"), color = MaterialTheme.colorScheme.error)
            if (busy) LinearProgressIndicator()
        } }, dismissButton = { TextButton(onClick = { open = false }) { Text(prefs.tr("取消")) } },
        confirmButton = { TextButton(enabled = !busy && original.isNotBlank() && chosen.isNotEmpty(), onClick = {
            busy = true
            failed = false
            job = scope.launch {
                try {
                    prefs.translationTargets(chosen)
                    val terms = coroutineScope {
                        chosen.map { target -> async {
                            try { translate(context,original,target) }
                            catch (cancel: CancellationException) { throw cancel }
                            catch (_: Exception) { null }
                        } }.awaitAll().filterNotNull()
                    }
                    if (terms.isEmpty()) failed = true else {
                        submit((listOf(original) + terms).distinctBy { it.lowercase() })
                        open = false
                    }
                } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { failed = true }
                finally { busy = false }
            }
        }) { Text(prefs.tr("翻译并搜索")) } })
}

internal suspend fun translate(context: Context, original: String, target: String): String {
    return translationSlots.withPermit {
        sourceCall(context) { service, request ->
            buildString {
                var start = 0
                while (start < original.length) {
                    // A CJK code unit may take nine bytes once URL-encoded. Keep
                    // the GET line below 8 KiB even with punctuation-free prose.
                    var end = (start + 800).coerceAtMost(original.length)
                    if (end < original.length) {
                        if (original[end].isLowSurrogate()) end--
                        val boundary = original.lastIndexOfAny(charArrayOf('\n',' ','。','！','？'), end - 1)
                        if (boundary > start) end = boundary + 1
                    }
                    val segment = original.substring(start, end)
                    val content = segment.trim()
                    if (content.isEmpty()) append(segment) else {
                        append(segment.takeWhile(Char::isWhitespace))
                        val value = try { service.translateText(content, target, request) }
                        catch (e: Exception) { RuntimeJournal.sourceFailure(RuntimeJournal.Event.Translation,e); throw e }
                        append(value)
                        append(segment.takeLastWhile(Char::isWhitespace))
                    }
                    start = end
                }
            }
        }
    }
}

private class TranslationFeedback(var lastRound: Int = -1)
private val LocalTranslationFeedback = staticCompositionLocalOf { TranslationFeedback() }
private val LocalTranslationRetry = compositionLocalOf<MutableIntState> { error("Missing translation page") }

@Composable
internal fun TranslationPage(identity: Any?, content: @Composable () -> Unit) {
    val retry = remember(identity) { mutableIntStateOf(0) }
    val feedback = remember(identity) { TranslationFeedback() }
    CompositionLocalProvider(LocalTranslationRetry provides retry, LocalTranslationFeedback provides feedback, content = content)
}

@Composable
internal fun translationRetry() = LocalTranslationRetry.current.intValue

internal enum class PageTranslation(val manual: Boolean, val original: Boolean) {
    Default(false, false), Manual(true, false), Original(false, true), ManualOriginal(true, true);

    val pageOverride: Boolean? get() = if (original) false else if (manual) true else null
    fun enabled(prefs: ReaderPreferences) = pageOverride ?: prefs.autoTranslate
    fun showOriginal(value: Boolean) = entries.first { it.manual == manual && it.original == value }
}

@Composable
internal fun PageTranslationAction(
    prefs: ReaderPreferences,
    mode: PageTranslation,
    icon: Boolean,
    tint: androidx.compose.ui.graphics.Color? = null,
    change: (PageTranslation) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val label = prefs.tr("内容翻译")
    val active = mode.enabled(prefs) && !mode.original
    val resolvedTint = if (active) MaterialTheme.colorScheme.primary else tint ?: LocalContentColor.current
    if (icon) IconButton(onClick = { open=true }) { Icon(painterResource(R.drawable.translate_action), label, tint = resolvedTint) }
    else TextButton(onClick = { open=true }) { Text(label) }
    if (open) PageTranslationSheet(prefs, mode, { open=false }, change)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PageTranslationSheet(prefs: ReaderPreferences, mode: PageTranslation, dismiss: () -> Unit, change: (PageTranslation) -> Unit) {
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val retry = LocalTranslationRetry.current
    ModalBottomSheet(onDismissRequest=dismiss) {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            TextButton(onClick = { change(PageTranslation.Manual); retry.intValue++; dismiss() }, modifier = Modifier.fillMaxWidth()) {
                Text(prefs.tr("翻译当前页面"))
            }
            val auto = prefs.autoTranslate
            ListItem(headlineContent={ Text(prefs.tr("自动翻译可见内容")) },
                modifier=Modifier.toggleable(auto, enabled=!saving, role=Role.Switch) { value ->
                    saving=true
                    scope.launch {
                        try { prefs.autoTranslation(value); failed=false }
                        catch (cancel: CancellationException) { throw cancel }
                        catch (_: Exception) { failed=true }
                        finally { saving=false }
                    }
                }, trailingContent={ Switch(checked=auto, onCheckedChange=null) })
            ListItem(headlineContent={ Text(prefs.tr("显示原文（仅当前页面）")) },
                modifier=Modifier.toggleable(mode.original, role=Role.Switch) { change(mode.showOriginal(it)) },
                trailingContent={ Switch(checked=mode.original, onCheckedChange=null) })
            if (failed) Text(prefs.tr("保存失败，请重试"))
        }
    }
}

@Composable
internal fun RemoteText(original: String, active: Boolean, prefs: ReaderPreferences, style: TextStyle = LocalTextStyle.current,
                        maxLines: Int = Int.MAX_VALUE, selectable:Boolean=false, cardTitle: Boolean = false, minLines: Int = 1,
                        silentFailure: Boolean = false, onOverflow: ((Boolean) -> Unit)? = null) {
    val context = LocalContext.current
    val target = translationCode(prefs.copy.locale())
    var translated by remember(original, target, active) { mutableStateOf<String?>(null) }
    var failed by remember(original, target, active) { mutableStateOf(false) }
    var attempt by remember(original, target) { mutableIntStateOf(0) }
    val feedback = LocalTranslationFeedback.current
    val round = translationRetry()
    LaunchedEffect(original, target, active, attempt, round) {
        if (!active || original.isBlank() || translated != null) return@LaunchedEffect
        failed = false
        try { translated = translate(context, original, target) }
        catch (cancel: CancellationException) { throw cancel }
        catch (error: Exception) {
            if (silentFailure || (round == 0 && !cardTitle)) {
                // 自动翻译失败保留原文，不在每个段落下方刷屏重试按钮
            } else if (!cardTitle) failed = true
            else if (round > 0 && feedback.lastRound != round) {
                feedback.lastRound = round
                val message = if (error is uniffi.park_ffi.SourceFailure.Limit)
                    "内容翻译请求过于频繁或额度已用尽，请稍后重试" else "翻译失败，请重试"
                android.widget.Toast.makeText(context, prefs.tr(message), android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }
    if (selectable) SelectableArticleText(translated ?: original,prefs,style) else Text(translated ?: original, style = style, minLines=minLines, maxLines=maxLines, overflow=if(maxLines==Int.MAX_VALUE) TextOverflow.Clip else TextOverflow.Ellipsis,
        onTextLayout={onOverflow?.invoke(it.hasVisualOverflow)})
    if (failed) TextButton(onClick = { attempt++ }) { Text(prefs.tr("翻译失败，请重试")) }
}
