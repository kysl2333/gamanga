package app.gamanga.desktop.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.gamanga.desktop.plugin.PluginAccountSnapshot
import app.gamanga.desktop.plugin.PluginSandboxPolicy
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private enum class PluginAccountBusyAction {
    LOGIN_PASSWORD,
    LOGIN_COOKIES,
    OPEN_WEBVIEW,
    LOGOUT,
    OPEN_REGISTER,
}

@Composable
internal fun PluginAccountDialog(
    snapshot: PluginAccountSnapshot,
    onLoginPassword: (suspend (account: String, password: String) -> Unit)?,
    onLoginCookies: (suspend (values: List<String>) -> Unit)?,
    onStartWebviewLogin: (suspend () -> Unit)?,
    onOpenRegisterWebsite: (suspend () -> Unit)? = null,
    onLogout: (suspend () -> Unit)?,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var accountInput by remember(snapshot.key) { mutableStateOf("") }
    var passwordInput by remember(snapshot.key) { mutableStateOf("") }
    val cookieFields = snapshot.schema.loginWithCookies?.fields.orEmpty()
    val cookieInputs = remember(snapshot.key, cookieFields) {
        cookieFields.map { mutableStateOf("") }
    }
    var busyAction by remember(snapshot.key) { mutableStateOf<PluginAccountBusyAction?>(null) }
    val busy = busyAction != null
    var errorMsg by remember { mutableStateOf<String?>(null) }
    val hasLogoutCard = snapshot.isLogged && onLogout != null
    val hasPasswordCard = snapshot.schema.hasLogin && onLoginPassword != null
    val hasCookieCard = cookieFields.isNotEmpty() && onLoginCookies != null
    val hasWebviewCard = snapshot.schema.loginWithWebview != null &&
        snapshot.effectiveWebviewUrl != null &&
        onStartWebviewLogin != null

    Dialog(
        onDismissRequest = { if (!busy) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            Modifier
                .widthIn(min = 420.dp, max = 520.dp)
                .heightIn(max = 620.dp)
                .clip(RoundedCornerShape(Tokens.Radius.Dialog))
                .background(Tokens.Color.PanelCanvas)
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    MixText(
                        text = "插件账号 · ${snapshot.name}",
                        color = Tokens.Color.TextPrimary,
                        fontSize = 15.sp,
                        style = Tokens.Type.Body.toTextStyle().copy(fontWeight = FontWeight.SemiBold),
                    )
                    MixText(
                        text = if (snapshot.isLogged) {
                            val label = snapshot.accountLabel?.takeIf { it.isNotBlank() }
                            if (label != null) "当前状态：已登录（$label）" else "当前状态：已登录"
                        } else {
                            "当前状态：未登录 · 凭据仅保存在该插件隔离容器内"
                        },
                        color = if (snapshot.isLogged) Tokens.Color.Success else Tokens.Color.TextTertiary,
                        fontSize = 11.5.sp,
                    )
                }
            }

            Column(
                Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (hasLogoutCard) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(Tokens.Radius.PanelCard))
                            .background(Tokens.Color.PanelCard)
                            .padding(14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            MixText(
                                text = "已建立登录会话",
                                color = Tokens.Color.TextPrimary,
                                fontSize = 13.sp,
                                style = Tokens.Type.Body.toTextStyle().copy(fontWeight = FontWeight.Medium),
                            )
                            MixText(
                                text = "退出后将清空该插件的隔离 Cookie 并重置登录状态。",
                                color = Tokens.Color.TextTertiary,
                                fontSize = 11.sp,
                            )
                        }
                        SettingsTextButton(
                            enabled = !busy,
                            onClick = {
                                busyAction = PluginAccountBusyAction.LOGOUT
                                errorMsg = null
                                scope.launch {
                                    try {
                                        onLogout()
                                        onDismiss()
                                    } catch (ce: CancellationException) {
                                        throw ce
                                    } catch (t: Throwable) {
                                        errorMsg = t.message ?: "退出登录失败"
                                    } finally {
                                        busyAction = null
                                    }
                                }
                            },
                            modifier = Modifier.testTag("plugin-account-logout"),
                        ) {
                            MixText(
                                text = if (busyAction == PluginAccountBusyAction.LOGOUT) "退出中..." else "退出登录",
                                color = Tokens.Color.Danger,
                                fontSize = 12.sp,
                            )
                        }
                    }
                }

                if (hasPasswordCard) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(Tokens.Radius.PanelCard))
                            .background(Tokens.Color.PanelCard)
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        MixText(
                            text = "账号密码登录",
                            color = Tokens.Color.TextPrimary,
                            fontSize = 13.sp,
                            style = Tokens.Type.Body.toTextStyle().copy(fontWeight = FontWeight.Medium),
                        )
                        SettingsField(
                            value = accountInput,
                            onValueChange = { accountInput = it },
                            placeholder = "用户名 / 邮箱",
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth().testTag("plugin-account-username"),
                        )
                        SettingsField(
                            value = passwordInput,
                            onValueChange = { passwordInput = it },
                            placeholder = "密码",
                            password = true,
                            passwordToggle = true,
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth().testTag("plugin-account-password"),
                        )
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                        ) {
                            SettingsButton(
                                primary = true,
                                enabled = !busy && accountInput.isNotBlank() && passwordInput.isNotEmpty(),
                                onClick = {
                                    busyAction = PluginAccountBusyAction.LOGIN_PASSWORD
                                    errorMsg = null
                                    val acc = accountInput.trim()
                                    val pwd = passwordInput
                                    scope.launch {
                                        try {
                                            onLoginPassword(acc, pwd)
                                            passwordInput = ""
                                            onDismiss()
                                        } catch (ce: CancellationException) {
                                            throw ce
                                        } catch (t: Throwable) {
                                            errorMsg = t.message ?: "登录失败"
                                        } finally {
                                            busyAction = null
                                        }
                                    }
                                },
                                modifier = Modifier.testTag("plugin-account-login-submit"),
                            ) {
                                MixText(
                                    text = if (busyAction == PluginAccountBusyAction.LOGIN_PASSWORD) "登录中..." else "登录",
                                    fontSize = 12.sp,
                                )
                            }
                        }
                    }
                }

                if (hasCookieCard) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(Tokens.Radius.PanelCard))
                            .background(Tokens.Color.PanelCard)
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        MixText(
                            text = "Cookie 字段登录",
                            color = Tokens.Color.TextPrimary,
                            fontSize = 13.sp,
                            style = Tokens.Type.Body.toTextStyle().copy(fontWeight = FontWeight.Medium),
                        )
                        cookieFields.forEachIndexed { idx, fieldName ->
                            SettingsField(
                                value = cookieInputs[idx].value,
                                onValueChange = { cookieInputs[idx].value = it },
                                placeholder = fieldName,
                                password = true,
                                passwordToggle = true,
                                enabled = !busy,
                                modifier = Modifier.fillMaxWidth().testTag("plugin-account-cookie-$idx"),
                            )
                        }
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                        ) {
                            SettingsButton(
                                primary = true,
                                enabled = !busy && cookieInputs.any { it.value.isNotBlank() },
                                onClick = {
                                    busyAction = PluginAccountBusyAction.LOGIN_COOKIES
                                    errorMsg = null
                                    val vals = cookieInputs.map { it.value.trim() }
                                    scope.launch {
                                        try {
                                            onLoginCookies(vals)
                                            onDismiss()
                                        } catch (ce: CancellationException) {
                                            throw ce
                                        } catch (t: Throwable) {
                                            errorMsg = t.message ?: "Cookie 校验失败"
                                        } finally {
                                            busyAction = null
                                        }
                                    }
                                },
                                modifier = Modifier.testTag("plugin-account-cookies-submit"),
                            ) {
                                MixText(
                                    text = if (busyAction == PluginAccountBusyAction.LOGIN_COOKIES) "校验中..." else "校验并登录",
                                    fontSize = 12.sp,
                                )
                            }
                        }
                    }
                }

                if (hasWebviewCard) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(Tokens.Radius.PanelCard))
                            .background(Tokens.Color.PanelCard)
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        MixText(
                            text = "网页登录（内嵌浏览器）",
                            color = Tokens.Color.TextPrimary,
                            fontSize = 13.sp,
                            style = Tokens.Type.Body.toTextStyle().copy(fontWeight = FontWeight.Medium),
                        )
                        MixText(
                            text = if (snapshot.schema.loginWithWebview.hasCheckStatus) {
                                "打开站内登录页，登录完成后将自动同步会话 Cookie 并关闭浏览器。"
                            } else {
                                "打开站内登录页，登录完成后点击顶栏「完成登录」同步会话 Cookie。"
                            },
                            color = Tokens.Color.TextTertiary,
                            fontSize = 11.sp,
                        )
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                        ) {
                            SettingsButton(
                                primary = !hasPasswordCard && !hasCookieCard,
                                enabled = !busy,
                                onClick = {
                                    busyAction = PluginAccountBusyAction.OPEN_WEBVIEW
                                    errorMsg = null
                                    scope.launch {
                                        try {
                                            onStartWebviewLogin()
                                        } catch (ce: CancellationException) {
                                            throw ce
                                        } catch (t: Throwable) {
                                            errorMsg = "无法打开网页登录：${t.message ?: "登录地址未通过安全校验"}"
                                        } finally {
                                            busyAction = null
                                        }
                                    }
                                },
                                modifier = Modifier.testTag("plugin-account-webview-open"),
                            ) {
                                MixText(
                                    text = if (busyAction == PluginAccountBusyAction.OPEN_WEBVIEW) "校验中..." else "打开内嵌浏览器登录",
                                    fontSize = 12.sp,
                                )
                            }
                        }
                    }
                }

                if (!hasLogoutCard && !hasPasswordCard && !hasCookieCard && !hasWebviewCard) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(Tokens.Radius.PanelCard))
                            .background(Tokens.Color.PanelCard)
                            .padding(16.dp),
                    ) {
                        MixText(
                            text = "该插件当前没有可用的登录方式（或登录地址未通过安全校验）。",
                            color = Tokens.Color.TextTertiary,
                            fontSize = 12.sp,
                        )
                    }
                }
            }

            if (!errorMsg.isNullOrBlank()) {
                MixText(
                    text = errorMsg!!,
                    color = Tokens.Color.Danger,
                    fontSize = 12.sp,
                )
            }

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val registerUrl = snapshot.schema.registerWebsite
                    ?.takeIf { PluginSandboxPolicy.isSafeExternalUrlSyntax(it) }
                if (registerUrl != null && onOpenRegisterWebsite != null) {
                    SettingsTextButton(
                        enabled = !busy,
                        onClick = {
                            busyAction = PluginAccountBusyAction.OPEN_REGISTER
                            errorMsg = null
                            scope.launch {
                                try {
                                    onOpenRegisterWebsite()
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (t: Throwable) {
                                    errorMsg = t.message ?: "无法打开注册页面"
                                } finally {
                                    busyAction = null
                                }
                            }
                        },
                        modifier = Modifier.testTag("plugin-account-register"),
                    ) {
                        MixText(
                            text = if (busyAction == PluginAccountBusyAction.OPEN_REGISTER) "打开中..." else "注册账号",
                            color = Tokens.Color.AccentText,
                            fontSize = 12.sp,
                        )
                    }
                } else {
                    Box(Modifier.size(1.dp))
                }
                SettingsTextButton(
                    enabled = !busy,
                    onClick = onDismiss,
                ) {
                    MixText("关闭", color = Tokens.Color.TextSecondary, fontSize = 12.5.sp)
                }
            }
        }
    }
}
