package app.gamanga.desktop.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.gamanga.desktop.data.WebDavEntry
import app.gamanga.desktop.data.backup.BackupManager
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens

@Composable
internal fun BackupWebDavCard(
    url: String,
    user: String,
    pass: String,
    dir: String,
    autoSyncOnExit: Boolean,
    webdavBusy: Boolean,
    backups: List<WebDavEntry>,
    onUrlChange: (String) -> Unit,
    onUserChange: (String) -> Unit,
    onPassChange: (String) -> Unit,
    onDirChange: (String) -> Unit,
    onSaveConfig: () -> Unit,
    onTestConnection: () -> Unit,
    onRefresh: () -> Unit,
    onSync: () -> Unit,
    onAutoSyncChange: (Boolean) -> Unit,
    onBackupNow: () -> Unit,
    onRequestForceBackup: () -> Unit,
    onRequestRestore: (WebDavEntry) -> Unit,
    onRequestDelete: (WebDavEntry) -> Unit,
) {
    val webdavConfigured = url.isNotBlank()
    SettingsCollapsibleCard(
        title = "WebDAV 云端同步",
        cardKey = "backup.webdav",
        summary = if (webdavConfigured) "${url.trim()} · ${backups.size} 份云端备份" else "未配置",
        help = "支持坚果云、Nextcloud、AList 等网盘，同步在线/自建书库与配置，不包含本机硬盘漫画。",
        statusColor = if (webdavConfigured) Tokens.Color.Success else Tokens.Color.TextTertiary,
        defaultExpanded = webdavConfigured,
    ) {
        SettingsStackRow(
            title = "WebDAV 地址",
        ) {
            SettingsField(url, onUrlChange, "https://dav.jianguoyun.com/dav/")
        }
        SettingsDivider()
        SettingsRow(
            title = "账号与密码",
            help = "多数网盘需要填应用专用密码或授权码，不是登录密码。",
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SettingsField(user, onUserChange, "用户名", Modifier.width(148.dp))
                SettingsField(pass, onPassChange, "密码 / 授权码", Modifier.width(148.dp), password = true)
            }
        }
        SettingsDivider()
        SettingsStackRow(
            title = "备份子目录",
            help = "留空则直接存在根目录，云端默认保留最近 ${BackupManager.DEFAULT_KEEP} 份。",
        ) {
            SettingsField(dir, onDirChange, "Gamanga")
        }
        SettingsDivider()
        SettingsRow(
            title = "连接与配置",
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                SettingsButton(
                    onClick = onSaveConfig,
                    primary = true,
                    enabled = !webdavBusy && url.isNotBlank(),
                ) { MixText("保存配置", fontSize = 12.5.sp) }
                SettingsButton(
                    onClick = onTestConnection,
                    enabled = !webdavBusy && url.isNotBlank(),
                ) { MixText("测试连接", fontSize = 12.5.sp) }
                SettingsTextButton(
                    onClick = onRefresh,
                    enabled = !webdavBusy && url.isNotBlank(),
                ) { MixText("刷新", color = Tokens.Color.TextSecondary, fontSize = 12.5.sp) }
                if (webdavBusy) {
                    CircularProgressIndicator(Modifier.size(15.dp), strokeWidth = 1.8.dp, color = Tokens.Color.Indicator)
                }
            }
        }
        SettingsDivider()
        SettingsRow(
            title = "双向合并同步",
            help = "合并云端与本机书架，进度按最新时间保留，同步删除记录；不含本机硬盘漫画。",
        ) {
            SettingsButton(
                onClick = onSync,
                primary = true,
                enabled = !webdavBusy && url.isNotBlank(),
            ) { MixText("合并同步", fontSize = 12.5.sp) }
        }
        SettingsDivider()
        SettingsRow(
            title = "退出时自动同步",
            help = "仅在数据有变动且真正退出时触发（缩入托盘不触发，最多等待 5 秒）。",
        ) {
            SettingsSwitch(checked = autoSyncOnExit, onCheckedChange = onAutoSyncChange)
        }
        SettingsDivider()
        SettingsRow(
            title = "单向备份上传",
            help = "仅上传当前数据；若云端更新则会跳过，防止旧数据覆盖新数据。",
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                SettingsButton(
                    onClick = onBackupNow,
                    enabled = !webdavBusy && url.isNotBlank(),
                ) { MixText("立即备份", fontSize = 12.5.sp) }
                SettingsTextButton(
                    onClick = onRequestForceBackup,
                    enabled = !webdavBusy && url.isNotBlank(),
                ) { MixText("强制覆盖", color = Tokens.Color.TextSecondary, fontSize = 12.5.sp) }
            }
        }
        if (backups.isNotEmpty()) {
            backups.forEach { entry ->
                SettingsDivider()
                SettingsRow(entry.name, "${entry.sizeBytes / 1024} KB · ${entry.lastModified}") {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        SettingsButton(
                            enabled = !webdavBusy,
                            onClick = { onRequestRestore(entry) },
                        ) { MixText("恢复", fontSize = 12.5.sp) }
                        SettingsTextButton(
                            enabled = !webdavBusy,
                            onClick = { onRequestDelete(entry) },
                        ) { MixText("删除", color = Tokens.Color.Danger, fontSize = 12.5.sp) }
                    }
                }
            }
        }
    }
}
