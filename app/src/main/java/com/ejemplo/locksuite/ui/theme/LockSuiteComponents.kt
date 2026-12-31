package com.ejemplo.locksuite.ui.theme

import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Backspace
import androidx.compose.material.icons.automirrored.rounded.HelpOutline
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextFieldColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.ejemplo.locksuite.R
import com.ejemplo.locksuite.util.LocaleManager

@Composable
fun LockSuiteCard(
    modifier: Modifier = Modifier,
    containerColor: Color = lockSuiteColors().surface,
    cornerRadius: Dp = 24.dp,
    border: BorderStroke? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(cornerRadius),
        color = containerColor,
        border = border,
        tonalElevation = 0.dp,
        shadowElevation = if (!lockSuiteColors().isDark && containerColor == lockSuiteColors().surface) 1.dp else 0.dp,
    ) {
        Column(content = content)
    }
}

@Composable
fun LockSuiteTonalCard(
    modifier: Modifier = Modifier,
    containerColor: Color = lockSuiteColors().surfaceSub,
    cornerRadius: Dp = 20.dp,
    border: BorderStroke? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(cornerRadius),
        color = containerColor,
        border = border,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Column(content = content)
    }
}

@Composable
fun LockSuiteSectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null,
) {
    val ls = lockSuiteColors()
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = title,
            color = ls.muted,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.4.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (trailing != null) {
            Spacer(Modifier.width(8.dp))
            trailing()
        }
    }
}

@Composable
fun LockSuiteIconBadge(
    icon: ImageVector,
    tint: Color,
    containerColor: Color,
    modifier: Modifier = Modifier,
    size: Dp = 40.dp,
    iconSize: Dp = 20.dp,
    cornerRadius: Dp = 14.dp,
) {
    Box(
        modifier = modifier
            .size(size)
            .clip(RoundedCornerShape(cornerRadius))
            .background(containerColor),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(iconSize),
        )
    }
}

@Composable
fun LockSuiteBrandBadge(
    modifier: Modifier = Modifier,
    size: Dp = 48.dp,
    filled: Boolean = false,
) {
    val ls = lockSuiteColors()
    val container = if (filled) ls.acc else ls.accSoft
    val tint = if (filled) ls.onAcc else ls.acc
    Box(
        modifier = modifier
            .size(size)
            .clip(RoundedCornerShape(size * 0.30f))
            .background(container),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painter = painterResource(id = R.drawable.ic_logo),
            contentDescription = "LockSuite",
            tint = tint,
            modifier = Modifier.size(size * 0.56f),
        )
    }
}

@Composable
fun LockSuiteThemeToggleButton(
    context: Context,
    modifier: Modifier = Modifier,
) {
    val ls = lockSuiteColors()
    IconButton(
        onClick = { LockSuiteMode.toggle(context) },
        modifier = modifier
            .size(40.dp)
            .clip(CircleShape)
            .background(ls.surfaceSub),
    ) {
        Icon(
            imageVector = if (ls.isDark) Icons.Rounded.LightMode else Icons.Rounded.DarkMode,
            contentDescription = if (ls.isDark) LocaleManager.t("Cambiar a modo claro") else LocaleManager.t("Cambiar a modo oscuro"),
            tint = if (ls.isDark) ls.gold else ls.acc,
            modifier = Modifier.size(19.dp),
        )
    }
}

@Composable
fun LockSuiteStatusPill(
    text: String,
    containerColor: Color,
    contentColor: Color,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(999.dp),
        color = containerColor,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (icon != null) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = contentColor,
                    modifier = Modifier.size(13.dp),
                )
            }
            Text(
                text = text,
                color = contentColor,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
fun LockSuiteFilterChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val ls = lockSuiteColors()
    Surface(
        onClick = onClick,
        modifier = modifier,
        shape = RoundedCornerShape(999.dp),
        color = if (selected) ls.acc else ls.surfaceSub,
    ) {
        Text(
            text = label,
            color = if (selected) ls.onAcc else ls.ink,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
        )
    }
}

@Composable
fun lockSuiteTextFieldColors(): TextFieldColors {
    val ls = lockSuiteColors()
    return OutlinedTextFieldDefaults.colors(
        focusedBorderColor = ls.acc,
        unfocusedBorderColor = ls.line,
        disabledBorderColor = ls.line.copy(alpha = 0.5f),
        focusedLabelColor = ls.acc,
        unfocusedLabelColor = ls.muted,
        focusedTextColor = ls.ink,
        unfocusedTextColor = ls.ink,
        disabledTextColor = ls.muted,
        focusedPlaceholderColor = ls.muted,
        unfocusedPlaceholderColor = ls.muted,
        focusedContainerColor = ls.surfaceSub.copy(alpha = if (ls.isDark) 0.55f else 0.5f),
        unfocusedContainerColor = ls.surfaceSub.copy(alpha = if (ls.isDark) 0.4f else 0.35f),
        cursorColor = ls.acc,
    )
}

@Composable
fun LockSuiteSearchField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
) {
    val ls = lockSuiteColors()
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        placeholder = {
            Text(
                text = placeholder,
                color = ls.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
        leadingIcon = {
            Icon(
                imageVector = Icons.Rounded.Search,
                contentDescription = LocaleManager.t("Buscar"),
                tint = ls.muted,
            )
        },
        trailingIcon = {
            if (value.isNotEmpty()) {
                IconButton(onClick = { onValueChange("") }) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = LocaleManager.t("Limpiar"),
                        tint = ls.muted,
                    )
                }
            }
        },
        singleLine = true,
        shape = RoundedCornerShape(28.dp),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = ls.acc,
            unfocusedBorderColor = Color.Transparent,
            focusedContainerColor = ls.surface,
            unfocusedContainerColor = ls.surface,
            focusedTextColor = ls.ink,
            unfocusedTextColor = ls.ink,
            cursorColor = ls.acc,
        ),
        modifier = modifier.fillMaxWidth(),
    )
}

@Composable
fun LockSuiteHelpIconButton(
    title: String,
    message: String,
    modifier: Modifier = Modifier,
    contentDescription: String = LocaleManager.t("Ayuda"),
) {
    val ls = lockSuiteColors()
    var showDialog by remember { mutableStateOf(false) }

    IconButton(
        onClick = { showDialog = true },
        modifier = modifier.size(30.dp),
    ) {
        Icon(
            imageVector = Icons.AutoMirrored.Rounded.HelpOutline,
            contentDescription = contentDescription,
            tint = ls.muted,
            modifier = Modifier.size(20.dp),
        )
    }

    if (showDialog) {
        AlertDialog(
            onDismissRequest = { showDialog = false },
            containerColor = ls.surface,
            shape = RoundedCornerShape(24.dp),
            title = {
                Text(
                    text = title,
                    color = ls.ink,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold,
                )
            },
            text = {
                Text(
                    text = message,
                    color = ls.ink.copy(alpha = 0.88f),
                    fontSize = 14.sp,
                    lineHeight = 21.sp,
                )
            },
            confirmButton = {
                TextButton(onClick = { showDialog = false }) {
                    Text(
                        text = LocaleManager.t("Entendido"),
                        color = ls.acc,
                        fontWeight = FontWeight.Bold,
                    )
                }
            },
        )
    }
}

@Composable
fun LockSuiteSwitchRow(
    label: String,
    isChecked: Boolean,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    enabled: Boolean = true,
    icon: ImageVector? = null,
    iconTint: Color = lockSuiteColors().acc,
    helpTitle: String? = null,
    helpMessage: String? = null,
    onCheckedChange: (Boolean) -> Boolean,
) {
    val ls = lockSuiteColors()
    var checked by remember(isChecked) { mutableStateOf(isChecked) }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            LockSuiteIconBadge(
                icon = icon,
                tint = if (enabled) iconTint else ls.muted,
                containerColor = (if (enabled) iconTint else ls.muted).copy(alpha = 0.14f),
                size = 36.dp,
                iconSize = 18.dp,
                cornerRadius = 12.dp,
            )
            Spacer(Modifier.width(12.dp))
        }
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 12.dp),
        ) {
            if (!helpTitle.isNullOrBlank() && !helpMessage.isNullOrBlank()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = label,
                        color = if (enabled) ls.ink else ls.muted,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        lineHeight = 19.sp,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    LockSuiteHelpIconButton(
                        title = helpTitle,
                        message = helpMessage,
                    )
                }
            } else {
                Text(
                    text = label,
                    color = if (enabled) ls.ink else ls.muted,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    lineHeight = 19.sp,
                )
            }
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    color = ls.muted,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
        Switch(
            checked = checked,
            enabled = enabled,
            onCheckedChange = { newValue ->
                checked = newValue
                val accepted = onCheckedChange(newValue)
                if (!accepted) checked = !newValue
            },
            colors = lockSuiteSwitchColors(),
        )
    }
}

@Composable
fun LockSuiteNavRow(
    title: String,
    icon: ImageVector,
    iconTint: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    badgeText: String? = null,
    badgeContainerColor: Color = lockSuiteColors().accSoft,
    badgeContentColor: Color = lockSuiteColors().accText,
    titleColor: Color = lockSuiteColors().ink,
) {
    val ls = lockSuiteColors()
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LockSuiteIconBadge(
            icon = icon,
            tint = iconTint,
            containerColor = iconTint.copy(alpha = 0.14f),
            size = 38.dp,
            iconSize = 20.dp,
            cornerRadius = 12.dp,
        )
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                color = titleColor,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    color = ls.muted,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
        if (!badgeText.isNullOrBlank()) {
            Spacer(Modifier.width(8.dp))
            LockSuiteStatusPill(
                text = badgeText,
                containerColor = badgeContainerColor,
                contentColor = badgeContentColor,
            )
        }
        Spacer(Modifier.width(4.dp))
        Icon(
            imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
            contentDescription = null,
            tint = ls.muted,
            modifier = Modifier.size(20.dp),
        )
    }
}

@Composable
fun <T> LockSuiteSegmentedBar(
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
) {
    val ls = lockSuiteColors()
    val compact = isCompactScreen()
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = ls.surfaceSub,
    ) {
        Row(
            modifier = Modifier.padding(if (compact) 3.dp else 4.dp),
            horizontalArrangement = Arrangement.spacedBy(if (compact) 3.dp else 4.dp),
        ) {
            options.forEach { (key, label) ->
                val isSelected = key == selected
                Surface(
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(14.dp))
                        .clickable { onSelect(key) },
                    shape = RoundedCornerShape(14.dp),
                    color = if (isSelected) ls.acc else Color.Transparent,
                ) {
                    Box(
                        modifier = Modifier.padding(
                            vertical = if (compact) 8.dp else 10.dp,
                            horizontal = if (compact) 4.dp else 6.dp
                        ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = label,
                            color = if (isSelected) ls.onAcc else ls.muted,
                            fontSize = if (compact) 11.sp else 12.sp,
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Diálogo responsivo pensado tanto para pantallas grandes como para Qin F21 / CAT S22 Flip (~320dp).
 * Incluye encabezado/pie fijos y `imePadding()` para que el teclado nunca tape los botones.
 */
@Composable
fun LockSuiteResponsiveDialog(
    onDismissRequest: () -> Unit,
    title: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    dismissButton: (@Composable () -> Unit)? = null,
    confirmButton: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val ls = lockSuiteColors()
    val cfg = LocalConfiguration.current
    val compact = isCompactScreen()
    val maxWidthDp = if (compact) (cfg.screenWidthDp - 16).coerceAtLeast(240).dp else 440.dp
    val maxHeightDp = (cfg.screenHeightDp * if (compact) 0.90f else 0.85f).coerceAtLeast(240f).dp
    val hPad = if (compact) 14.dp else 20.dp
    val vPad = if (compact) 12.dp else 18.dp

    Dialog(
        onDismissRequest = onDismissRequest,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = modifier
                .imePadding()
                .widthIn(min = 240.dp, max = maxWidthDp)
                .fillMaxWidth(if (compact) 0.96f else 0.92f)
                .heightIn(max = maxHeightDp),
            shape = RoundedCornerShape(if (compact) 22.dp else 28.dp),
            color = ls.surface,
            shadowElevation = if (ls.isDark) 0.dp else 6.dp,
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = hPad, end = hPad, top = vPad, bottom = 10.dp)
                ) {
                    title()
                }
                HorizontalDivider(color = ls.line, thickness = 0.7.dp)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .padding(horizontal = hPad, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    content = content,
                )
                if (dismissButton != null || confirmButton != null) {
                    HorizontalDivider(color = ls.line, thickness = 0.7.dp)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = hPad, vertical = if (compact) 8.dp else 10.dp),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        dismissButton?.invoke()
                        if (dismissButton != null && confirmButton != null) {
                            Spacer(Modifier.width(8.dp))
                        }
                        confirmButton?.invoke()
                    }
                }
            }
        }
    }
}

@Composable
fun LockSuiteExpandableGroupCard(
    title: String,
    icon: ImageVector,
    iconTint: Color,
    activeCount: Int,
    totalCount: Int,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val ls = lockSuiteColors()
    val rotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        label = "expand_chevron",
    )
    LockSuiteCard(modifier = modifier, cornerRadius = 24.dp) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onToggle)
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LockSuiteIconBadge(
                icon = icon,
                tint = iconTint,
                containerColor = iconTint.copy(alpha = 0.14f),
                size = 38.dp,
                iconSize = 20.dp,
                cornerRadius = 12.dp,
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    color = ls.ink,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        color = ls.muted,
                        fontSize = 12.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 1.dp),
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            LockSuiteStatusPill(
                text = "$activeCount/$totalCount",
                containerColor = if (activeCount > 0) ls.accSoft else ls.surfaceSub,
                contentColor = if (activeCount > 0) ls.accText else ls.muted,
            )
            Spacer(Modifier.width(4.dp))
            Icon(
                imageVector = Icons.Rounded.KeyboardArrowDown,
                contentDescription = null,
                tint = ls.muted,
                modifier = Modifier
                    .size(22.dp)
                    .rotate(rotation),
            )
        }
        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                content = content,
            )
        }
    }
}

@Composable
fun LockSuitePinDots(
    length: Int,
    modifier: Modifier = Modifier,
    minSlots: Int = 4,
    onBackspace: (() -> Unit)? = null,
) {
    val ls = lockSuiteColors()
    val displayLength = maxOf(length, minSlots)
    val dotSize = if (displayLength > 10) 9.dp else if (displayLength > 6) 11.dp else 14.dp
    val dotSpacing = if (displayLength > 10) 4.dp else 8.dp
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(36.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onBackspace != null && length > 0) {
            Spacer(Modifier.width(36.dp))
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(dotSpacing),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            for (i in 0 until displayLength) {
                val filled = i < length
                Box(
                    modifier = Modifier
                        .size(dotSize)
                        .clip(CircleShape)
                        .background(if (filled) ls.acc else ls.switchOffTrack),
                )
            }
        }
        if (onBackspace != null && length > 0) {
            IconButton(
                onClick = onBackspace,
                modifier = Modifier.size(36.dp),
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.Backspace,
                    contentDescription = LocaleManager.t("Borrar"),
                    tint = ls.muted,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

@Composable
fun LockSuitePinKeypad(
    compact: Boolean,
    onDigit: (String) -> Unit,
    onClear: () -> Unit,
    onConfirm: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val ls = lockSuiteColors()
    val btnSize = if (compact) 58.dp else 72.dp
    val keys = listOf(
        listOf("1", "2", "3"),
        listOf("4", "5", "6"),
        listOf("7", "8", "9"),
        listOf("C", "0", "OK"),
    )
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Column(
            modifier = modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 12.dp),
        ) {
            keys.forEach { row ->
                Row(
                    horizontalArrangement = Arrangement.spacedBy(if (compact) 14.dp else 20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    row.forEach { key ->
                        val isOk = key == "OK"
                        val isClear = key == "C"
                        Button(
                            onClick = {
                                when {
                                    isClear -> onClear()
                                    isOk -> onConfirm()
                                    else -> onDigit(key)
                                }
                            },
                            enabled = enabled,
                            shape = RoundedCornerShape(if (compact) 18.dp else 22.dp),
                            contentPadding = PaddingValues(0.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = when {
                                    isOk -> ls.acc
                                    isClear -> ls.surfaceSub
                                    else -> ls.surface
                                },
                                contentColor = when {
                                    isOk -> ls.onAcc
                                    isClear -> ls.muted
                                    else -> ls.ink
                                },
                                disabledContainerColor = ls.surface.copy(alpha = 0.4f),
                                disabledContentColor = ls.muted.copy(alpha = 0.5f),
                            ),
                            elevation = ButtonDefaults.buttonElevation(
                                defaultElevation = if (!ls.isDark && !isOk && !isClear) 1.dp else 0.dp,
                                pressedElevation = 0.dp,
                            ),
                            modifier = Modifier.size(btnSize),
                        ) {
                            if (isOk) {
                                Icon(
                                    imageVector = Icons.Rounded.Check,
                                    contentDescription = "OK",
                                    modifier = Modifier.size(if (compact) 24.dp else 28.dp),
                                )
                            } else {
                                Text(
                                    text = key,
                                    fontSize = if (isClear) (if (compact) 16.sp else 18.sp) else (if (compact) 20.sp else 24.sp),
                                    fontWeight = FontWeight.SemiBold,
                                    textAlign = TextAlign.Center,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
