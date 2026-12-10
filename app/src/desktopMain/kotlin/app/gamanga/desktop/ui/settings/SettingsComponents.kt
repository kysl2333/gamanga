package app.gamanga.desktop.ui.settings

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.gamanga.desktop.ui.theme.AppFont
import app.gamanga.desktop.ui.theme.MixText
import app.gamanga.desktop.ui.theme.Tokens
import java.io.File

private val SettingsCardShape = RoundedCornerShape(16.dp)

/** 设置页右侧内容统一外框：居中 + 最大宽度 760dp。 */
@Composable
internal fun SettingsContentFrame(
    scroll: ScrollState,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        Modifier.fillMaxSize().verticalScroll(scroll)
            .padding(horizontal = 24.dp)
            .padding(top = 28.dp, bottom = 110.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(Modifier.widthIn(max = 760.dp).fillMaxWidth(), content = content)
    }
}

@Composable
internal fun SettingsPageHeader(title: String, subtitle: String) {
    Column(Modifier.padding(start = 2.dp, bottom = 2.dp)) {
        MixText(
            title,
            style = Tokens.Type.Title.toTextStyle().copy(fontWeight = FontWeight.SemiBold),
        )
        Spacer(Modifier.height(6.dp))
        MixText(subtitle, color = Tokens.Color.TextSecondary, fontSize = 12.5.sp)
    }
}

@Composable
internal fun SettingsGroup(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().padding(top = 18.dp)) {
        MixText(
            title,
            color = Tokens.Color.TextSecondary,
            fontSize = 12.sp,
            modifier = Modifier.padding(start = 4.dp, bottom = 8.dp),
        )
        content()
    }
}

@Composable
internal fun SettingsCard(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxWidth()
            .shadow(
                3.dp, SettingsCardShape, clip = false,
                ambientColor = Color(0x08000000), spotColor = Color(0x0F000000),
            )
            .clip(SettingsCardShape)
            .background(Tokens.Color.BgElevatedSolid)
            .padding(vertical = 2.dp),
        content = content,
    )
}

@Composable
internal fun SettingsDivider() {
    Box(
        Modifier.fillMaxWidth().padding(horizontal = 18.dp).height(1.dp)
            .background(Tokens.Color.BorderHairline)
    )
}

/** 左标题右控件的一行设置。 */
@Composable
internal fun SettingsRow(
    title: String,
    desc: String? = null,
    trailing: @Composable () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            MixText(title, color = Tokens.Color.TextPrimary, fontSize = 13.sp)
            if (desc != null) {
                Spacer(Modifier.height(3.dp))
                MixText(desc, color = Tokens.Color.TextSecondary, fontSize = 11.5.sp)
            }
        }
        Spacer(Modifier.width(18.dp))
        trailing()
    }
}

/** 标题在上、宽控件占满整行的一行设置。 */
@Composable
internal fun SettingsStackRow(
    title: String,
    desc: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 13.dp)) {
        MixText(title, color = Tokens.Color.TextPrimary, fontSize = 13.sp)
        if (desc != null) {
            Spacer(Modifier.height(3.dp))
            MixText(desc, color = Tokens.Color.TextSecondary, fontSize = 11.5.sp)
        }
        Spacer(Modifier.height(9.dp))
        content()
    }
}

@Composable
internal fun SettingsField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    password: Boolean = false,
    passwordToggle: Boolean = false,
    enabled: Boolean = true,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    var revealed by remember(password, passwordToggle) { mutableStateOf(false) }
    val shape = RoundedCornerShape(9.dp)
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        enabled = enabled,
        singleLine = true,
        textStyle = TextStyle(fontSize = 12.5.sp, color = Tokens.Color.TextPrimary, fontFamily = AppFont.Ui),
        visualTransformation = if (password && !revealed) PasswordVisualTransformation() else VisualTransformation.None,
        cursorBrush = SolidColor(Tokens.Color.Accent),
        interactionSource = interaction,
        modifier = modifier.fillMaxWidth().height(34.dp)
            .clip(shape)
            .background(Tokens.Color.BgBase)
            .border(
                1.dp,
                if (focused) Tokens.Color.Accent.copy(alpha = .5f) else Tokens.Color.BorderHairline,
                shape,
            )
            .padding(start = 10.dp, end = if (password && passwordToggle) 6.dp else 10.dp),
        decorationBox = { inner ->
            Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (value.isEmpty()) {
                        MixText(placeholder, color = Tokens.Color.TextTertiary, fontSize = 12.sp, maxLines = 1)
                    }
                    inner()
                }
                if (password && passwordToggle) {
                    val eyeInteraction = remember { MutableInteractionSource() }
                    val eyeHovered by eyeInteraction.collectIsHoveredAsState()
                    Box(
                        Modifier
                            .size(24.dp)
                            .clip(CircleShape)
                            .background(if (eyeHovered) Tokens.Color.HoverNeutral else Color.Transparent)
                            .hoverable(eyeInteraction)
                            .clickable(
                                interactionSource = eyeInteraction,
                                indication = null,
                                onClick = { revealed = !revealed },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        PasswordEyeIcon(
                            revealed = revealed,
                            tint = if (eyeHovered || revealed) Tokens.Color.TextSecondary else Tokens.Color.TextTertiary,
                        )
                    }
                }
            }
        },
    )
}

@Composable
private fun PasswordEyeIcon(revealed: Boolean, tint: Color) {
    Canvas(Modifier.size(14.dp)) {
        val w = size.width
        val h = size.height
        val stroke = Stroke(width = 1.4.dp.toPx(), cap = StrokeCap.Round)
        val eye = Path().apply {
            moveTo(w * 0.1f, h * 0.5f)
            quadraticTo(w * 0.5f, h * 0.12f, w * 0.9f, h * 0.5f)
            quadraticTo(w * 0.5f, h * 0.88f, w * 0.1f, h * 0.5f)
            close()
        }
        drawPath(eye, color = tint, style = stroke)
        drawCircle(color = tint, radius = w * 0.14f, center = Offset(w * 0.5f, h * 0.5f), style = stroke)
        if (!revealed) {
            drawLine(
                color = tint,
                start = Offset(w * 0.18f, h * 0.82f),
                end = Offset(w * 0.82f, h * 0.18f),
                strokeWidth = 1.4.dp.toPx(),
                cap = StrokeCap.Round,
            )
        }
    }
}

@Composable
internal fun SettingsButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    primary: Boolean = false,
    danger: Boolean = false,
    contentPadding: PaddingValues = PaddingValues(horizontal = 13.dp),
    content: @Composable RowScope.() -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val pressed by interaction.collectIsPressedAsState()
    val shape = RoundedCornerShape(9.dp)
    val background by animateColorAsState(
        targetValue = when {
            danger -> if (hovered && enabled) Tokens.Color.HoverNeutral else Tokens.Color.HoverNeutral.copy(alpha = 0f)
            !enabled -> Tokens.Color.BgSunken
            primary && hovered -> Tokens.Color.AccentHover
            primary -> Tokens.Color.Accent
            hovered -> Tokens.Color.HoverNeutral
            else -> Color.White
        },
        animationSpec = tween(Tokens.Motion.HoverMs),
        label = "settingsButtonBg",
    )
    val lift by animateDpAsState(
        targetValue = if (!danger && hovered && enabled) 5.dp else 0.dp,
        animationSpec = tween(140),
        label = "settingsButtonLift",
    )
    Row(
        modifier
            .height(32.dp)
            .graphicsLayer {
                scaleX = if (pressed && enabled) .97f else 1f
                scaleY = if (pressed && enabled) .97f else 1f
            }
            .shadow(
                lift, shape, clip = false,
                ambientColor = Color(0x0F000000), spotColor = Color(0x1A000000),
            )
            .clip(shape)
            .background(background)
            .border(
                1.dp,
                when {
                    danger || primary -> Color.Transparent
                    else -> Tokens.Color.BorderHairline
                },
                shape,
            )
            .hoverable(interaction)
            .primaryPress(enabled = enabled, onClick = onClick)
            .padding(contentPadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
        content = content,
    )
}

@Composable
internal fun SettingsTextButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val bg by animateColorAsState(
        targetValue = if (hovered && enabled) Tokens.Color.HoverNeutral else Tokens.Color.HoverNeutral.copy(alpha = 0f),
        animationSpec = tween(Tokens.Motion.HoverMs),
        label = "settingsTextBtnBg",
    )
    Row(
        modifier.height(32.dp)
            .clip(RoundedCornerShape(9.dp))
            .background(bg)
            .hoverable(interaction)
            .primaryPress(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
        content = content,
    )
}

@Composable
internal fun SettingsSegmented(label: String, selected: Boolean, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val shape = RoundedCornerShape(8.dp)
    Box(
        Modifier.height(28.dp)
            .clip(shape)
            .background(
                when {
                    selected -> Tokens.Color.Accent
                    hovered -> Tokens.Color.HoverNeutral
                    else -> Tokens.Color.BgBase
                }
            )
            .border(
                1.dp,
                if (selected) Color.Transparent else Tokens.Color.BorderHairline,
                shape,
            )
            .hoverable(interaction)
            .primaryPress(onClick = onClick)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        MixText(
            label,
            color = when {
                selected -> Tokens.Color.OnAccent
                hovered -> Tokens.Color.TextPrimary
                else -> Tokens.Color.TextSecondary
            },
            fontSize = 11.5.sp,
        )
    }
}

@Composable
internal fun SettingsSwitch(checked: Boolean, onCheckedChange: (Boolean) -> Unit, enabled: Boolean = true) {
    Switch(
        checked = checked,
        onCheckedChange = onCheckedChange,
        enabled = enabled,
        modifier = Modifier.scale(.84f),
        colors = SwitchDefaults.colors(
            checkedThumbColor = Color.White,
            checkedTrackColor = Tokens.Color.Accent,
            checkedBorderColor = Color.Transparent,
            uncheckedThumbColor = Color.White,
            uncheckedTrackColor = Color(0xFFD6D6DC),
            uncheckedBorderColor = Color.Transparent,
        ),
    )
}

@Composable
internal fun SettingsToast(text: String, error: Boolean) {
    Row(
        Modifier
            .shadow(12.dp, RoundedCornerShape(14.dp), clip = false, ambientColor = Color(0x14000000), spotColor = Color(0x1F000000))
            .clip(RoundedCornerShape(14.dp))
            .background(Color.White)
            .padding(horizontal = 16.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        Box(
            Modifier.size(16.dp).clip(CircleShape)
                .background(if (error) Tokens.Color.DangerSoft else Tokens.Color.Success.copy(alpha = .14f)),
            contentAlignment = Alignment.Center,
        ) {
            MixText(
                if (error) "!" else "✓",
                color = if (error) Tokens.Color.Danger else Tokens.Color.Success,
                fontSize = 10.sp,
            )
        }
        MixText(text, color = Tokens.Color.TextPrimary, fontSize = 12.5.sp, maxLines = 2)
    }
}

@Composable
internal fun SettingsConfirm(
    title: String,
    message: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(20.dp),
        containerColor = Color.White,
        tonalElevation = 0.dp,
        title = {
            MixText(
                title,
                style = Tokens.Type.Subtitle.toTextStyle().copy(fontWeight = FontWeight.SemiBold),
            )
        },
        text = { MixText(message, color = Tokens.Color.TextSecondary, fontSize = 12.5.sp) },
        confirmButton = {
            SettingsButton(onClick = onConfirm, danger = true) {
                MixText(confirmLabel, color = Tokens.Color.Danger, fontSize = 12.5.sp)
            }
        },
        dismissButton = {
            SettingsTextButton(onClick = onDismiss) {
                MixText("取消", color = Tokens.Color.TextSecondary, fontSize = 12.5.sp)
            }
        },
    )
}

// CONSTRAINT: 桌面端 Modifier.clickable 会将右键也视为点击，按钮热区必须仅响应主键且未被内层消费。
@OptIn(ExperimentalComposeUiApi::class)
internal fun Modifier.primaryPress(enabled: Boolean = true, onClick: () -> Unit): Modifier =
    this.onPointerEvent(PointerEventType.Press) { event ->
        if (!enabled) return@onPointerEvent
        if (event.buttons.isPrimaryPressed && event.changes.none { it.isConsumed }) {
            event.changes.forEach { it.consume() }
            onClick()
        }
    }

internal fun showDirectoryDialog(title: String): File? {
    val previousLaf = runCatching { javax.swing.UIManager.getLookAndFeel() }.getOrNull()
    val owner = java.awt.Frame()
    return try {
        runCatching {
            javax.swing.UIManager.setLookAndFeel(javax.swing.UIManager.getSystemLookAndFeelClassName())
        }
        val chooser = javax.swing.JFileChooser().apply {
            dialogTitle = title
            fileSelectionMode = javax.swing.JFileChooser.DIRECTORIES_ONLY
            isAcceptAllFileFilterUsed = false
        }
        val result = chooser.showOpenDialog(owner)
        if (result == javax.swing.JFileChooser.APPROVE_OPTION) chooser.selectedFile else null
    } catch (_: Exception) {
        null
    } finally {
        owner.dispose()
        runCatching {
            if (previousLaf != null) {
                javax.swing.UIManager.setLookAndFeel(previousLaf)
            } else {
                javax.swing.UIManager.setLookAndFeel(
                    javax.swing.UIManager.getCrossPlatformLookAndFeelClassName()
                )
            }
        }
    }
}

internal fun showFileDialog(
    mode: Int,
    defaultName: String?,
    accept: (String) -> Boolean,
): File? {
    val owner = java.awt.Frame()
    return try {
        val dialog = java.awt.FileDialog(owner, "Gaaa漫画", mode)
        if (defaultName != null) dialog.file = defaultName
        dialog.setFilenameFilter { _, name -> accept(name) }
        dialog.isVisible = true
        val dir = dialog.directory
        val name = dialog.file
        if (dir.isNullOrBlank() || name.isNullOrBlank()) null else File(dir, name)
    } finally {
        owner.dispose()
    }
}
