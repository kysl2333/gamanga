package app.gamanga.desktop.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.gamanga.desktop.core.suspendRunCatching
import app.gamanga.desktop.data.SourceConfig
import app.gamanga.desktop.data.SourceEndpoint
import app.gamanga.desktop.data.SourceHealth
import app.gamanga.desktop.model.SourceId
import app.gamanga.desktop.source.AuthHeaderPolicy
import app.gamanga.desktop.source.Http
import app.gamanga.desktop.source.sourceNameOf
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import java.net.URLEncoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

@Composable
internal fun SelfHostedSourcesCard(onNotice: (String, Boolean) -> Unit) {
    val scope = rememberCoroutineScope()
    val configRevision by SourceConfig.revision.collectAsState()
    var editing by remember { mutableStateOf(SourceConfig.rawSnapshot()) }
    var saved by remember { mutableStateOf(SourceConfig.rawSnapshot()) }
    var expanded by remember { mutableStateOf<Set<SourceId>>(emptySet()) }
    var saving by remember { mutableStateOf(false) }
    var testingSources by remember { mutableStateOf<Set<SourceId>>(emptySet()) }
    var testResults by remember { mutableStateOf<Map<SourceId, String>>(emptyMap()) }
    var saveResult by remember { mutableStateOf<Pair<String, Boolean>?>(null) }

    LaunchedEffect(configRevision) {
        val latest = SourceConfig.rawSnapshot()
        val nextEditing = editing.toMutableMap()
        for (t in SourceConfig.SELF_HOSTED_TYPES) {
            val prevSaved = saved[t] ?: SourceEndpoint()
            val curEdit = editing[t] ?: SourceEndpoint()
            if (curEdit == prevSaved) {
                nextEditing[t] = latest[t] ?: SourceEndpoint()
            }
        }
        saved = latest
        editing = nextEditing
    }

    fun endpointOf(type: SourceId): SourceEndpoint = editing[type] ?: SourceEndpoint()
    fun update(type: SourceId, f: (SourceEndpoint) -> SourceEndpoint) {
        editing = editing + (type to f(endpointOf(type)))
        saveResult = null
    }

    val selfHostedDirty = SourceConfig.SELF_HOSTED_TYPES.any { t ->
        (editing[t] ?: SourceEndpoint()) != (saved[t] ?: SourceEndpoint())
    }
    val selfHostedActive = remember(configRevision) {
        SourceConfig.SELF_HOSTED_TYPES.count { SourceConfig.baseUrl(it).isNotBlank() }
    }

    fun saveAllEndpoints() {
        saving = true
        scope.launch {
            try {
                saveResult = try {
                    val normalized = withContext(Dispatchers.IO) { SourceConfig.save(editing) }
                    saved = normalized
                    editing = normalized
                    SourceHealth.clear()
                    "已保存并立即生效" to false
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    "保存失败 · ${e.message ?: "未知错误"}" to true
                }
            } finally {
                saving = false
            }
        }
    }

    SettingsCollapsibleCard(
        title = "自建书库（Komga / Kavita / OPDS）",
        cardKey = "source.self_hosted",
        summary = if (selfHostedActive > 0) "$selfHostedActive 个已启用" else "未配置",
        statusColor = if (selfHostedActive > 0) Tokens.Color.Success else Tokens.Color.TextTertiary,
        defaultExpanded = selfHostedActive > 0,
    ) {
        SourceConfig.SELF_HOSTED_TYPES.forEachIndexed { index, type ->
            val e = endpointOf(type)
            val more = type in expanded
            val activeBase = remember(configRevision, type) { SourceConfig.baseUrl(type) }
            val placeholder = when (type) {
                SourceId.KOMGA -> "http://192.168.1.10:25600"
                SourceId.KAVITA -> "http://192.168.1.10:5000"
                SourceId.OPDS -> "http://192.168.1.10:8080/opds/v1.2/catalog"
                else -> "http://localhost:8080"
            }
            val keyPlaceholder = when (type) {
                SourceId.KOMGA -> "X-API-Key（可选，优先于账号密码）"
                SourceId.KAVITA -> "Kavita Auth Key（用户设置 → Manage Auth Keys）"
                SourceId.OPDS -> "Bearer Token（可选）"
                else -> "API Key"
            }
            val probePath = when (type) {
                SourceId.KOMGA -> "/api/v1/series?size=1"
                SourceId.KAVITA -> "/api/Search/search?queryString=a"
                else -> ""
            }
            if (index > 0) SettingsDivider()
            SettingsStackRow(
                title = sourceNameOf(type),
                desc = if (activeBase.isNotBlank()) "已启用：$activeBase" else "未配置",
            ) {
                SettingsField(e.baseUrl, { v -> update(type) { it.copy(baseUrl = v) } }, placeholder)
                Spacer(Modifier.height(8.dp))
                SettingsField(
                    e.apiKey,
                    { v -> update(type) { it.copy(apiKey = v) } },
                    keyPlaceholder,
                    password = true,
                    passwordToggle = true,
                )
                Spacer(Modifier.height(8.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SettingsButton(
                        enabled = type !in testingSources && e.baseUrl.isNotBlank(),
                        onClick = {
                            testingSources = testingSources + type
                            testResults = testResults - type
                            val draftSnapshot = endpointOf(type)
                            scope.launch {
                                try {
                                    val msg = probeSelfHostedSourceDraft(type, draftSnapshot, probePath)
                                    testResults = testResults + (type to msg)
                                } finally {
                                    testingSources = testingSources - type
                                }
                            }
                        },
                    ) { MixText("测试连接", fontSize = 12.5.sp) }
                    SettingsTextButton(
                        enabled = !e.isEmpty,
                        onClick = { update(type) { SourceEndpoint() }; testResults = testResults - type },
                    ) { MixText("清空", color = Tokens.Color.TextSecondary, fontSize = 12.5.sp) }
                    if (type != SourceId.KAVITA) {
                        SettingsTextButton(
                            onClick = { expanded = if (more) expanded - type else expanded + type },
                        ) { MixText(if (more) "收起账号密码" else "账号密码", color = Tokens.Color.TextSecondary, fontSize = 12.5.sp) }
                    }
                    if (type in testingSources) CircularProgressIndicator(Modifier.size(15.dp), strokeWidth = 1.8.dp, color = Tokens.Color.Indicator)
                }
                if (more && type != SourceId.KAVITA) {
                    Spacer(Modifier.height(10.dp))
                    SettingsField(
                        e.username,
                        { v -> update(type) { it.copy(username = v) } },
                        "HTTP Basic 用户名（可选）",
                    )
                    Spacer(Modifier.height(8.dp))
                    SettingsField(
                        e.password,
                        { v -> update(type) { it.copy(password = v) } },
                        "HTTP Basic 密码（可选）",
                        password = true,
                        passwordToggle = true,
                    )
                }
                testResults[type]?.let { msg ->
                    Spacer(Modifier.height(8.dp))
                    MixText(
                        msg,
                        color = if (msg.startsWith("连通")) Tokens.Color.Success else Tokens.Color.Danger,
                        fontSize = 11.5.sp,
                    )
                }
            }
        }

        SettingsDivider()
        SettingsRow(
            title = "保存自建书库配置",
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (selfHostedDirty && !saving) MixText("有未保存更改", color = Tokens.Color.Warning, fontSize = 11.5.sp)
                SettingsButton(
                    primary = true,
                    enabled = !saving && selfHostedDirty,
                    onClick = ::saveAllEndpoints,
                ) { MixText("保存", fontSize = 12.5.sp) }
                if (saving) CircularProgressIndicator(Modifier.size(15.dp), strokeWidth = 1.8.dp, color = Tokens.Color.Indicator)
            }
        }
    }
    LaunchedEffect(saveResult) { saveResult?.let { (msg, err) -> onNotice(msg, err) } }
}

internal suspend fun probeSelfHostedSourceDraft(
    type: SourceId,
    draft: SourceEndpoint,
    probePath: String,
): String {
    val validated = SourceConfig.validateEndpointUrl(type, draft.baseUrl)
    if (validated.isFailure) {
        return "地址格式无效：${validated.exceptionOrNull()?.message ?: "请检查 URL"}"
    }
    val base = validated.getOrThrow()
    val draftUa = SourceConfig.previewUserAgent(type, draft.userAgent)
    val headers = buildMap {
        putAll(SourceConfig.previewAuthHeaders(type, draft))
        draftUa?.let { put("User-Agent", it) }
    }
    val authPolicy = AuthHeaderPolicy.ExplicitOnly(setOf(base))
    val targetUrl = if (probePath.isNotEmpty()) "$base$probePath" else base
    return try {
        var code = withContext(Dispatchers.IO) {
            Http.statusOf(targetUrl, headers, type, authPolicy = authPolicy)
        }
        // CONSTRAINT: 旧版 Kavita 不支持直接用 x-api-key 访问业务接口，草稿测连 401 时仅用当前草稿凭据换取一次短期 JWT 再复测。
        if (code == 401 && type == SourceId.KAVITA && draft.apiKey.isNotBlank()) {
            val token = withTimeoutOrNull(15_000L) {
                suspendRunCatching {
                    withContext(Dispatchers.IO) {
                        val encKey = URLEncoder.encode(draft.apiKey.trim(), Charsets.UTF_8)
                        val authUrl = "$base/api/Plugin/authenticate?apiKey=$encKey&pluginName=Gamanga"
                        val authHeaders = buildMap {
                            put("Accept", "application/json")
                            draftUa?.let { put("User-Agent", it) }
                        }
                        val resp = Http.executeRaw(
                            method = "POST",
                            url = authUrl,
                            headers = authHeaders,
                            body = "",
                            sourceType = type,
                            timeoutMillis = 15_000L,
                            authPolicy = authPolicy,
                            followRedirects = false,
                        )
                        if (resp.status in 200..299) {
                            runCatching {
                                Json { ignoreUnknownKeys = true }
                                    .parseToJsonElement(resp.body.toString(Charsets.UTF_8))
                                    .jsonObject["token"]?.jsonPrimitive?.contentOrNull?.trim()
                            }.getOrNull()
                        } else {
                            null
                        }
                    }
                }.getOrNull()
            }
            if (!token.isNullOrBlank()) {
                code = withContext(Dispatchers.IO) {
                    Http.statusOf(
                        url = targetUrl,
                        headers = headers + ("Authorization" to "Bearer $token"),
                        sourceType = type,
                        authPolicy = authPolicy,
                    )
                }
            }
        }
        when (code) {
            in 200..399 -> "连通 · HTTP $code · $base"
            401, 403 -> "地址可达但鉴权失败（HTTP $code），请检查 API Key 或账号密码"
            in 400..499 -> "地址可达，HTTP $code · $targetUrl"
            else -> "服务异常 · HTTP $code · $targetUrl"
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        "连不上 · ${e.message ?: e::class.simpleName ?: "未知错误"} · $base"
    }
}
