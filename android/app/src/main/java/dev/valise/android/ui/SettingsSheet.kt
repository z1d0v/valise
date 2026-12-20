package dev.valise.android.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.valise.android.BuildConfig
import dev.valise.android.R
import dev.valise.android.sync.SyncEventRecord

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ValiseSettingsSheet(
    totalCatalogFiles: Int,
    cachedCount: Int,
    cachedBytesLabel: String,
    pinnedCount: Int,
    themeMode: ThemeMode,
    onThemeModeChange: (ThemeMode) -> Unit,
    appLockEnabled: Boolean,
    onToggleAppLock: (Boolean) -> Unit,
    silentWifiSync: Boolean,
    trustedWifiCount: Int,
    onToggleSilentWifiSync: (Boolean) -> Unit,
    hardwareIdentity: Boolean,
    hardwareStorage: Boolean,
    vaultKeyFingerprint: String?,
    events: List<SyncEventRecord>,
    onClearUnpinnedCache: () -> Unit,
    onWipeAllCacheAndPins: () -> Unit,
    onImportVaultKey: (String) -> Unit,
    onCopyVaultKeyFingerprint: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val uriHandler = LocalUriHandler.current
    val clipboard = LocalClipboardManager.current
    var showWipeConfirm by remember { mutableStateOf(false) }
    var showImportKeyDialog by remember { mutableStateOf(false) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        modifier = Modifier
            .statusBarsPadding()
            .padding(top = 24.dp),
        containerColor = ValiseColors.Surface,
        contentColor = ValiseColors.Ink,
        scrimColor = ValiseColors.Scrim,
        dragHandle = {
            Box(
                modifier = Modifier
                    .padding(top = 14.dp, bottom = 8.dp)
                    .width(36.dp)
                    .height(3.5.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(ValiseColors.MutedDim)
            )
        }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .navigationBarsPadding()
                .padding(bottom = 28.dp)
        ) {
            Text(
                text = "Settings",
                fontSize = 22.sp,
                letterSpacing = (-0.4).sp,
                fontWeight = FontWeight.SemiBold,
                color = ValiseColors.Ink
            )
            Spacer(Modifier.height(14.dp))
            HorizontalDivider(thickness = 0.8.dp, color = ValiseColors.Border)
            Spacer(Modifier.height(16.dp))

            // 1. APPEARANCE
            SectionLabel("APPEARANCE")
            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(ValiseColors.Bg)
                    .border(1.dp, ValiseColors.Border, RoundedCornerShape(12.dp))
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                ThemeMode.entries.forEach { mode ->
                    val active = themeMode == mode
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(9.dp))
                            .background(if (active) ValiseColors.Gold else Color.Transparent)
                            .clickable { onThemeModeChange(mode) }
                            .padding(vertical = 9.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = mode.label,
                            fontSize = 13.sp,
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                            color = if (active) ValiseColors.OnGold else ValiseColors.Muted
                        )
                    }
                }
            }

            Spacer(Modifier.height(20.dp))
            HorizontalDivider(thickness = 0.8.dp, color = ValiseColors.Border)
            Spacer(Modifier.height(16.dp))

            // 2. STORAGE & CACHE
            SectionLabel("STORAGE & CACHE")
            Spacer(Modifier.height(10.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(ValiseColors.SurfaceElev)
                    .border(1.dp, ValiseColors.Border, RoundedCornerShape(12.dp))
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "$totalCatalogFiles ${if (totalCatalogFiles == 1) "file" else "files"} in vault",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        color = ValiseColors.Ink
                    )
                    Text(
                        text = cachedBytesLabel,
                        fontSize = 12.5.sp,
                        fontFamily = FontFamily.Monospace,
                        color = ValiseColors.Gold
                    )
                }
                Text(
                    text = "$cachedCount on this phone  ·  $pinnedCount pinned",
                    fontSize = 12.sp,
                    color = ValiseColors.Muted
                )
                if (cachedCount > 0 || pinnedCount > 0) {
                    Spacer(Modifier.height(2.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        if (cachedCount > 0) {
                            TextButton(
                                onClick = onClearUnpinnedCache,
                                contentPadding = PaddingValues(0.dp),
                                modifier = Modifier.height(30.dp)
                            ) {
                                Text("Clear unpinned cache", color = ValiseColors.Gold, fontSize = 12.5.sp)
                            }
                        }
                        TextButton(
                            onClick = { showWipeConfirm = true },
                            contentPadding = PaddingValues(0.dp),
                            modifier = Modifier.height(30.dp)
                        ) {
                            Text("Wipe all & pins", color = ValiseColors.Danger, fontSize = 12.5.sp)
                        }
                    }
                }
            }

            Spacer(Modifier.height(20.dp))
            HorizontalDivider(thickness = 0.8.dp, color = ValiseColors.Border)
            Spacer(Modifier.height(16.dp))

            // 3. SECURITY & SYNC
            SectionLabel("SECURITY & SYNC")
            Spacer(Modifier.height(6.dp))

            SettingsToggleRow(
                title = "Biometric App Lock",
                subtitle = "Require fingerprint, face, or PIN when opening Valise",
                checked = appLockEnabled,
                onCheckedChange = onToggleAppLock
            )
            SettingsToggleRow(
                title = "Silent Wi-Fi Sync",
                subtitle = when {
                    !silentWifiSync -> "Sync only when you open Valise or pull to refresh"
                    trustedWifiCount > 0 -> "Auto-syncs silently every ~15 min on trusted home Wi-Fi · No notification"
                    else -> "Starts automatically after your first sync on home Wi-Fi · No notification"
                },
                checked = silentWifiSync,
                onCheckedChange = onToggleSilentWifiSync
            )

            Spacer(Modifier.height(8.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(ValiseColors.SurfaceElev)
                    .border(1.dp, ValiseColors.Border, RoundedCornerShape(12.dp))
                    .padding(horizontal = 14.dp, vertical = 11.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Vault Key (Blind Anchor)",
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = ValiseColors.Ink
                    )
                    if (!vaultKeyFingerprint.isNullOrBlank()) {
                        Text(
                            text = "Copy",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = ValiseColors.Gold,
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .clickable {
                                    clipboard.setText(AnnotatedString(vaultKeyFingerprint))
                                    onCopyVaultKeyFingerprint(vaultKeyFingerprint)
                                }
                                .padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    } else {
                        Text(
                            text = "Import",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = ValiseColors.Gold,
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .clickable { showImportKeyDialog = true }
                                .padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }
                Text(
                    text = vaultKeyFingerprint
                        ?: "Sync with a paired workstation or import your key to use a Zero-Knowledge Blind Anchor.",
                    fontSize = 11.5.sp,
                    fontFamily = if (!vaultKeyFingerprint.isNullOrBlank()) FontFamily.Monospace else FontFamily.Default,
                    color = if (!vaultKeyFingerprint.isNullOrBlank()) ValiseColors.Gold else ValiseColors.Muted
                )
            }

            if (events.isNotEmpty()) {
                Spacer(Modifier.height(18.dp))
                HorizontalDivider(thickness = 0.8.dp, color = ValiseColors.Border)
                Spacer(Modifier.height(16.dp))

                // 4. RECENT ACTIVITY
                SectionLabel("RECENT ACTIVITY")
                Spacer(Modifier.height(10.dp))
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(ValiseColors.SurfaceElev)
                        .border(1.dp, ValiseColors.Border, RoundedCornerShape(12.dp))
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    events.take(8).forEach { ev ->
                        Text(
                            text = ev.message,
                            fontSize = 12.5.sp,
                            color = ValiseColors.Muted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            Spacer(Modifier.height(20.dp))
            HorizontalDivider(thickness = 0.8.dp, color = ValiseColors.Border)
            Spacer(Modifier.height(18.dp))

            // 5. ABOUT — Studio Card
            SectionLabel("ABOUT")
            Spacer(Modifier.height(10.dp))

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(ValiseColors.SurfaceElev)
                    .border(1.dp, ValiseColors.Border, RoundedCornerShape(14.dp))
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(46.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(ValiseColors.Surface)
                                .border(1.dp, ValiseColors.BorderGold, RoundedCornerShape(12.dp)),
                            contentAlignment = Alignment.Center
                        ) {
                            Image(
                                painter = painterResource(id = R.drawable.ic_valise_mark),
                                contentDescription = "Valise",
                                modifier = Modifier.size(28.dp)
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        Column {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = "Valise",
                                    fontSize = 18.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = ValiseColors.Ink
                                )
                                Spacer(Modifier.width(8.dp))
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(ValiseColors.GoldWash)
                                        .border(1.dp, ValiseColors.BorderGold, RoundedCornerShape(6.dp))
                                        .padding(horizontal = 7.dp, vertical = 2.dp)
                                ) {
                                    Text(
                                        text = "v${BuildConfig.VERSION_NAME}",
                                        fontSize = 11.sp,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Medium,
                                        color = ValiseColors.Gold
                                    )
                                }
                            }
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = "Your private pocket vault",
                                fontSize = 12.5.sp,
                                color = ValiseColors.Muted
                            )
                        }
                    }

                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = "Local-first encrypted file sync across your computer, server, and phone — strictly over home Wi-Fi or direct Wi-Fi Direct, with zero cloud relays.",
                        fontSize = 13.sp,
                        lineHeight = 19.sp,
                        color = ValiseColors.InkSoft
                    )
                }

                HorizontalDivider(thickness = 0.8.dp, color = ValiseColors.Border)
                AboutMetaRow(
                    label = "Developed by",
                    value = "z1d0v",
                    accentValue = true,
                    onClick = { runCatching { uriHandler.openUri("https://github.com/z1d0v") } }
                )
                HorizontalDivider(thickness = 0.8.dp, color = ValiseColors.Border)
                AboutMetaRow(
                    label = "Privacy",
                    value = "100% local · Zero cloud or tracking"
                )
                HorizontalDivider(thickness = 0.8.dp, color = ValiseColors.Border)
                AboutMetaRow(
                    label = "Sync Core",
                    value = if (hardwareIdentity) "Rust sovereign-sync · Hardware Key" else "Rust sovereign-sync · P-256 AES-GCM"
                )
                HorizontalDivider(thickness = 0.8.dp, color = ValiseColors.Border)
                AboutMetaRow(
                    label = "Storage",
                    value = if (hardwareStorage) "Encrypted catalog · Opaque blobs" else "AES-256-GCM catalog & blobs"
                )
                HorizontalDivider(thickness = 0.8.dp, color = ValiseColors.Border)
                AboutMetaRow(
                    label = "License",
                    value = "MIT"
                )
            }
        }
    }

    if (showWipeConfirm) {
        AlertDialog(
            onDismissRequest = { showWipeConfirm = false },
            containerColor = ValiseColors.Surface,
            title = { Text("Wipe local cache & pins?", color = ValiseColors.Ink) },
            text = {
                Text(
                    "Removes every cached file and offline pin from this phone. Your files stay completely safe on your paired computers and servers.",
                    color = ValiseColors.Muted,
                    fontSize = 13.5.sp
                )
            },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(
                        containerColor = ValiseColors.Danger,
                        contentColor = Color.White
                    ),
                    onClick = {
                        showWipeConfirm = false
                        onWipeAllCacheAndPins()
                    }
                ) { Text("Wipe Phone Cache") }
            },
            dismissButton = {
                TextButton(onClick = { showWipeConfirm = false }) { Text("Cancel") }
            }
        )
    }

    if (showImportKeyDialog) {
        var keyText by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showImportKeyDialog = false },
            containerColor = ValiseColors.Surface,
            title = { Text("Import Vault Key", color = ValiseColors.Ink) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Paste the Base64 key from `valise vault-key --export` to unlock a Zero-Knowledge Blind Anchor.",
                        color = ValiseColors.Muted,
                        fontSize = 12.5.sp
                    )
                    OutlinedTextField(
                        value = keyText,
                        onValueChange = { keyText = it },
                        placeholder = { Text("Base64 Vault Key") },
                        singleLine = true
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = keyText.trim().isNotEmpty(),
                    onClick = {
                        val raw = keyText.trim()
                        showImportKeyDialog = false
                        onImportVaultKey(raw)
                    }
                ) { Text("Import") }
            },
            dismissButton = {
                TextButton(onClick = { showImportKeyDialog = false }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text = text,
        fontSize = 11.sp,
        letterSpacing = 1.2.sp,
        fontWeight = FontWeight.SemiBold,
        color = ValiseColors.Muted
    )
}

@Composable
private fun SettingsToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 10.dp, horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(
                text = title,
                fontSize = 14.5.sp,
                fontWeight = FontWeight.Medium,
                color = ValiseColors.Ink
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = subtitle,
                fontSize = 12.sp,
                color = ValiseColors.Muted
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = ValiseColors.OnGold,
                checkedTrackColor = ValiseColors.Gold,
                uncheckedThumbColor = ValiseColors.Muted,
                uncheckedTrackColor = ValiseColors.SurfaceElev,
                uncheckedBorderColor = ValiseColors.Border,
            )
        )
    }
}

@Composable
private fun AboutMetaRow(
    label: String,
    value: String,
    accentValue: Boolean = false,
    onClick: (() -> Unit)? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            fontSize = 12.5.sp,
            color = ValiseColors.Muted
        )
        Spacer(Modifier.width(12.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = value,
                fontSize = if (accentValue) 13.sp else 11.5.sp,
                fontFamily = if (accentValue) FontFamily.Default else FontFamily.Monospace,
                fontWeight = if (accentValue) FontWeight.SemiBold else FontWeight.Normal,
                color = if (accentValue) ValiseColors.Gold else ValiseColors.InkSoft,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (onClick != null) {
                Spacer(Modifier.width(3.dp))
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                    contentDescription = null,
                    tint = if (accentValue) ValiseColors.Gold else ValiseColors.Muted,
                    modifier = Modifier.size(15.dp)
                )
            }
        }
    }
}
