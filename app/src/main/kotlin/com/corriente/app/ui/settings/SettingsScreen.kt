package com.corriente.app.ui.settings

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CurrencyExchange
import androidx.compose.material.icons.outlined.Category
import androidx.compose.material.icons.outlined.Savings
import androidx.compose.material.icons.outlined.Repeat
import androidx.compose.material.icons.outlined.UploadFile
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.FileDownload
import androidx.compose.material.icons.outlined.FileUpload
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Backup
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.DarkMode
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.PanTool
import androidx.compose.material.icons.outlined.Star
import androidx.compose.material.icons.outlined.Widgets
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Info
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.content.FileProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import com.corriente.app.AppLocale
import com.corriente.app.ThemeMode
import com.corriente.app.UiPrefs
import androidx.compose.material3.MaterialTheme
import androidx.compose.material.icons.outlined.AccountBalanceWallet
import com.corriente.data.usecase.StartAccountMode
import com.corriente.app.R
import com.corriente.app.backup.ShareBackupCache
import com.corriente.app.corrienteContainer
import com.corriente.app.ui.common.BackupReminderBanner
import java.io.File

/** Настройки (T1.2 — валюты; T1.4 — категории; T1.9 — экспорт/восстановление бэкапа). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    onOpenCurrencies: () -> Unit,
    onOpenCategories: () -> Unit,
    onOpenWidgetSettings: () -> Unit,
    onOpenAutoBackup: () -> Unit,
    onOpenBudgets: () -> Unit,
    onOpenRecurring: () -> Unit,
    onOpenAppLock: () -> Unit,
    onOpenSync: () -> Unit = {},
    backupViewModel: BackupViewModel = viewModel(
        factory = BackupViewModel.factory(
            corrienteContainer().backupRepository,
            snapshotBeforeRestore = corrienteContainer()::snapshotDatabaseBeforeRestore,
        ),
    ),
) {
    val context = LocalContext.current
    // Читаем ресурс в композиции (конфиг-осведомлённо), а не через context.getString в
    // обработчике клика — того требует lint-правило LocalContextGetResourceValueCall.
    val shareChooserTitle = stringResource(R.string.backup_share)
    val result by backupViewModel.result.collectAsState()
    val busy by backupViewModel.busy.collectAsState()
    var pendingImportUri by remember { mutableStateOf<android.net.Uri?>(null) }
    var languageDialogOpen by remember { mutableStateOf(false) }
    var themeDialogOpen by remember { mutableStateOf(false) }
    var startAccountDialogOpen by remember { mutableStateOf(false) }
    val themeMode by remember(context) { UiPrefs.themeMode(context) }.collectAsState()
    val syncStatus by corrienteContainer().syncController.status.collectAsState(initial = com.corriente.app.sync.SyncStatus())

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        if (uri != null) {
            backupViewModel.exportTo { context.contentResolver.openOutputStream(uri) ?: throw java.io.FileNotFoundException(uri.toString()) }
        }
    }
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri -> pendingImportUri = uri }

    Scaffold { padding ->
        Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            // R1.5: плашка «Последний бэкап: N дней назад» — сама решает, показываться ли.
            BackupReminderBanner(onClick = onOpenAutoBackup)

            SettingsGroup(stringResource(R.string.settings_group_data)) {
                SettingsItem(
                    Icons.Outlined.CurrencyExchange, stringResource(R.string.currencies_title),
                    onClick = onOpenCurrencies,
                )
                SettingsItem(
                    Icons.Outlined.Category, stringResource(R.string.categories_title),
                    onClick = onOpenCategories,
                )
            }

            // U11: планирование — отдельная группа, а не «справочник».
            SettingsGroup(stringResource(R.string.settings_group_planning)) {
                SettingsItem(
                    Icons.Outlined.Savings, stringResource(R.string.budgets_title),
                    supporting = { Text(stringResource(R.string.budgets_hint)) },
                    onClick = onOpenBudgets,
                )
                SettingsItem(
                    Icons.Outlined.Repeat, stringResource(R.string.recurring_title),
                    supporting = { Text(stringResource(R.string.recurring_hint)) },
                    onClick = onOpenRecurring,
                )
            }

            SettingsGroup(stringResource(R.string.settings_group_backup)) {
                SettingsItem(
                    Icons.Outlined.FileDownload, stringResource(R.string.backup_export),
                    supporting = { Text(stringResource(R.string.backup_export_hint)) },
                    enabled = !busy,
                    onClick = { exportLauncher.launch("corriente-backup.json") },
                )
                SettingsItem(
                    Icons.Outlined.FileUpload, stringResource(R.string.backup_import),
                    supporting = { Text(stringResource(R.string.backup_import_hint)) },
                    enabled = !busy,
                    onClick = { importLauncher.launch(arrayOf("application/json")) },
                )
                SettingsItem(
                    Icons.Outlined.Share, stringResource(R.string.backup_share),
                    supporting = { Text(stringResource(R.string.backup_share_hint)) },
                    enabled = !busy,
                    onClick = {
                        // R1.2: временный файл в cache/share, отдаётся системному шерингу через
                        // FileProvider — своей сети приложение не заводит (I-24), сеть трогает
                        // то приложение, которое пользователь выберет в системном листе.
                        val dir = ShareBackupCache.dir(context).apply { mkdirs() }
                        val file = File(dir, "corriente-backup-${System.currentTimeMillis()}.json")
                        backupViewModel.exportForShare(file) { shared ->
                            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", shared)
                            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                                type = "application/json"
                                putExtra(Intent.EXTRA_STREAM, uri)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            context.startActivity(Intent.createChooser(sendIntent, shareChooserTitle))
                        }
                    },
                )
                if (busy) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                SettingsItem(
                    Icons.Outlined.Backup, stringResource(R.string.autobackup_title),
                    supporting = { Text(stringResource(R.string.autobackup_hint)) },
                    onClick = onOpenAutoBackup,
                )
                SettingsItem(
                    Icons.Outlined.Sync, stringResource(R.string.sync_title),
                    supporting = {
                        val error = syncStatus.lastError
                        when {
                            !syncStatus.enabled -> Text(stringResource(R.string.sync_hint_off))
                            error != null -> Text(com.corriente.app.ui.sync.syncErrorText(error), color = androidx.compose.material3.MaterialTheme.colorScheme.error)
                            else -> Text(com.corriente.app.ui.sync.syncStatusLine(syncStatus))
                        }
                    },
                    onClick = onOpenSync,
                )
            }

            SettingsGroup(stringResource(R.string.settings_group_appearance)) {
                SettingsItem(
                    Icons.Outlined.Language, stringResource(R.string.language_title),
                    supporting = { Text(languageLabel(AppLocale.get(context))) },
                    onClick = { languageDialogOpen = true },
                )
                val startAccount by remember(context) { UiPrefs.startAccountSettings(context).state }.collectAsState()
                val accountRepository = corrienteContainer().accountRepository
                val startAccounts by remember(accountRepository) { accountRepository.observeActive() }.collectAsState(emptyList())
                SettingsItem(
                    Icons.Outlined.AccountBalanceWallet, stringResource(R.string.start_account_title),
                    supporting = {
                        Text(
                            if (startAccount.mode == StartAccountMode.PINNED) {
                                startAccounts.firstOrNull { it.id == startAccount.pinnedAccountId }?.name
                                    ?: stringResource(R.string.start_account_pinned)
                            } else {
                                startAccountModeLabel(startAccount.mode)
                            },
                        )
                    },
                    onClick = { startAccountDialogOpen = true },
                )
                SettingsItem(
                    Icons.Outlined.DarkMode, stringResource(R.string.theme_title),
                    supporting = { Text(themeLabel(themeMode)) },
                    onClick = { themeDialogOpen = true },
                )
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                    val dynamicColor by remember(context) { UiPrefs.dynamicColor(context) }.collectAsState()
                    SettingsItem(
                        Icons.Outlined.Palette, stringResource(R.string.dynamic_color_title),
                        supporting = { Text(stringResource(R.string.dynamic_color_hint)) },
                        trailing = {
                            Switch(checked = dynamicColor, onCheckedChange = { UiPrefs.setDynamicColor(context, it) })
                        },
                        onClick = { UiPrefs.setDynamicColor(context, !dynamicColor) },
                    )
                }
                val leftHanded by remember(context) { UiPrefs.leftHanded(context) }.collectAsState()
                SettingsItem(
                    Icons.Outlined.PanTool, stringResource(R.string.left_handed_title),
                    supporting = { Text(stringResource(R.string.left_handed_hint)) },
                    trailing = {
                        Switch(checked = leftHanded, onCheckedChange = { UiPrefs.setLeftHanded(context, it) })
                    },
                    onClick = { UiPrefs.setLeftHanded(context, !leftHanded) },
                )
                val favourites by remember(context) { UiPrefs.favouriteCategories(context).state }.collectAsState()
                SettingsItem(
                    Icons.Outlined.Star, stringResource(R.string.favourites_setting_title),
                    supporting = { Text(stringResource(R.string.favourites_setting_hint)) },
                    trailing = {
                        Switch(
                            checked = favourites.enabled,
                            onCheckedChange = { UiPrefs.favouriteCategories(context).setEnabled(it) },
                        )
                    },
                    onClick = { UiPrefs.favouriteCategories(context).setEnabled(!favourites.enabled) },
                )
                SettingsItem(
                    Icons.Outlined.Widgets, stringResource(R.string.widget_settings),
                    supporting = { Text(stringResource(R.string.widget_settings_hint)) },
                    onClick = onOpenWidgetSettings,
                )
            }

            SettingsGroup(stringResource(R.string.settings_group_security)) {
                SettingsItem(
                    Icons.Outlined.Lock, stringResource(R.string.app_lock_title),
                    supporting = { Text(stringResource(R.string.app_lock_hint)) },
                    onClick = onOpenAppLock,
                )
            }

            SettingsGroup(stringResource(R.string.settings_group_about)) {
                SettingsItem(
                    Icons.Outlined.Info, stringResource(R.string.app_name),
                    supporting = { Text(stringResource(R.string.about_version, appVersion(context))) },
                )
            }
        }
    }

    pendingImportUri?.let { uri ->
        AlertDialog(
            onDismissRequest = { pendingImportUri = null },
            title = { Text(stringResource(R.string.backup_import_confirm_title)) },
            text = {
                val warning = if (syncStatus.enabled) "\n\n" + stringResource(R.string.sync_restore_warning) else ""
                Text(stringResource(R.string.backup_import_confirm_text) + warning)
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingImportUri = null
                    backupViewModel.restoreFrom { context.contentResolver.openInputStream(uri) ?: throw java.io.FileNotFoundException(uri.toString()) }
                }) { Text(stringResource(R.string.backup_import_confirm_button)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingImportUri = null }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }

    result?.let { current -> BackupResultDialog(current, onDismiss = backupViewModel::consumeResult) }

    if (startAccountDialogOpen) {
        val setting by remember(context) { UiPrefs.startAccountSettings(context).state }.collectAsState()
        val accountRepositoryNow = corrienteContainer().accountRepository
        val accountsNow by remember(accountRepositoryNow) { accountRepositoryNow.observeActive() }.collectAsState(emptyList())
        @Composable
        fun OptionRow(selected: Boolean, label: String, onClick: () -> Unit) {
            Row(
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().clickable { startAccountDialogOpen = false; onClick() },
            ) {
                androidx.compose.material3.RadioButton(selected = selected, onClick = null)
                Text(label, Modifier.padding(start = 12.dp, top = 12.dp, bottom = 12.dp))
            }
        }
        val startSettings = UiPrefs.startAccountSettings(context)
        AlertDialog(
            onDismissRequest = { startAccountDialogOpen = false },
            title = { Text(stringResource(R.string.start_account_title)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    StartAccountMode.entries.filter { it != StartAccountMode.PINNED }.forEach { mode ->
                        OptionRow(setting.mode == mode, startAccountModeLabel(mode)) {
                            startSettings.update { it.copy(mode = mode) }
                        }
                    }
                    if (accountsNow.isNotEmpty()) {
                        Text(
                            stringResource(R.string.start_account_pinned_header),
                            style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier.padding(top = 12.dp),
                        )
                        accountsNow.forEach { account ->
                            OptionRow(
                                setting.mode == StartAccountMode.PINNED && setting.pinnedAccountId == account.id,
                                "${account.name} · ${account.currency.code}",
                            ) {
                                startSettings.update { it.copy(mode = StartAccountMode.PINNED, pinnedAccountId = account.id) }
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { startAccountDialogOpen = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }

    if (themeDialogOpen) {
        val current = themeMode
        AlertDialog(
            onDismissRequest = { themeDialogOpen = false },
            title = { Text(stringResource(R.string.theme_title)) },
            text = {
                Column {
                    ThemeMode.entries.forEach { mode ->
                        Row(
                            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth().clickable {
                                themeDialogOpen = false
                                UiPrefs.setThemeMode(context, mode)
                            },
                        ) {
                            androidx.compose.material3.RadioButton(selected = mode == current, onClick = null)
                            Text(themeLabel(mode), Modifier.padding(start = 12.dp, top = 12.dp, bottom = 12.dp))
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { themeDialogOpen = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }

    if (languageDialogOpen) {
        val current = AppLocale.get(context)
        AlertDialog(
            onDismissRequest = { languageDialogOpen = false },
            title = { Text(stringResource(R.string.language_title)) },
            text = {
                Column {
                    AppLocale.supported.forEach { tag ->
                        Row(
                            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth().clickable {
                                languageDialogOpen = false
                                if (tag != current) {
                                    AppLocale.set(context, tag)
                                    (context as? android.app.Activity)?.recreate()
                                }
                            },
                        ) {
                            androidx.compose.material3.RadioButton(selected = tag == current, onClick = null)
                            Text(languageLabel(tag), Modifier.padding(start = 12.dp, top = 12.dp, bottom = 12.dp))
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { languageDialogOpen = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@androidx.compose.runtime.Composable
private fun themeLabel(mode: ThemeMode): String = stringResource(
    when (mode) {
        ThemeMode.SYSTEM -> R.string.theme_system
        ThemeMode.LIGHT -> R.string.theme_light
        ThemeMode.DARK -> R.string.theme_dark
    },
)

private fun appVersion(context: android.content.Context): String =
    runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull().orEmpty()

/** Названия языков — на них самих (не переводятся), кроме «как в системе». */
@androidx.compose.runtime.Composable
private fun languageLabel(tag: String): String = when (tag) {
    "en" -> "English"
    "es" -> "Español"
    "ru" -> "Русский"
    else -> stringResource(R.string.language_system)
}

@Composable
private fun startAccountModeLabel(mode: StartAccountMode): String = stringResource(
    when (mode) {
        StartAccountMode.LAST_TRANSACTION -> R.string.start_account_last
        StartAccountMode.LAST_SELECTED -> R.string.start_account_last_selected
        StartAccountMode.LAST_CURRENCY -> R.string.start_account_last_currency
        StartAccountMode.MOST_USED -> R.string.start_account_most_used
        StartAccountMode.FIRST -> R.string.start_account_first
        StartAccountMode.PINNED -> R.string.start_account_pinned
    },
)
