package com.looker.droidify.installer

import android.content.Context
import android.util.Log
import com.looker.droidify.data.model.PackageName
import com.looker.droidify.database.Database
import com.looker.droidify.datastore.Settings
import com.looker.droidify.datastore.SettingsRepository
import com.looker.droidify.datastore.model.InstallerType
import com.looker.droidify.installer.installers.Installer
import com.looker.droidify.installer.installers.LegacyInstaller
import com.looker.droidify.installer.installers.root.RootInstaller
import com.looker.droidify.installer.installers.session.SessionInstaller
import com.looker.droidify.installer.installers.shizuku.ShizukuInstaller
import com.looker.droidify.installer.model.InstallItem
import com.looker.droidify.installer.model.InstallState
import com.looker.droidify.service.FailedUpdateTracker
import com.looker.droidify.service.SyncService
import com.looker.droidify.utility.common.Constants
import com.looker.droidify.utility.common.cache.Cache
import com.looker.droidify.utility.common.extension.addAndCompute
import com.looker.droidify.utility.common.extension.getPackageName
import com.looker.droidify.utility.common.extension.filter
import com.looker.droidify.utility.common.extension.notificationManager
import com.looker.droidify.utility.common.extension.updateAsMutable
import com.looker.droidify.utility.notifications.createInstallNotification
import com.looker.droidify.utility.notifications.installNotification
import com.looker.droidify.utility.notifications.removeInstallNotification
import com.looker.droidify.utility.notifications.updatesAvailableNotification
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.seconds

class InstallManager(
    private val context: Context,
    private val settingsRepository: SettingsRepository,
) {

    private val installItems = Channel<InstallItem>(Channel.UNLIMITED)
    private val uninstallItems = Channel<PackageName>()

    val state = MutableStateFlow<Map<PackageName, InstallState>>(emptyMap())

    private val notificationManager by lazy { context.notificationManager }

    suspend operator fun invoke() = coroutineScope {
        installer()
        uninstaller()
    }

    fun close() {
        uninstallItems.close()
        installItems.close()
    }

    suspend infix fun install(installItem: InstallItem) {
        installItems.send(installItem)
    }

    suspend infix fun uninstall(packageName: PackageName) {
        uninstallItems.send(packageName)
    }

    infix fun remove(packageName: PackageName) {
        updateState { remove(packageName) }
    }

    infix fun setFailed(packageName: PackageName) {
        updateState { put(packageName, InstallState.Failed) }
    }

    private fun CoroutineScope.installer() = launch {
        val currentQueue = mutableSetOf<String>()
        installItems.filter { item ->
            currentQueue.addAndCompute(item.packageName.name) { isAdded ->
                if (isAdded) {
                    updateState { put(item.packageName, InstallState.Pending) }
                }
            }
        }.consumeEach { item ->
            try {
                if (state.value.containsKey(item.packageName)) {
                    updateState { put(item.packageName, InstallState.Installing) }
                    notificationManager?.installNotification(
                        packageName = item.packageName.name,
                        notification = context.createInstallNotification(
                            appName = item.packageName.name,
                            state = InstallState.Installing,
                        ),
                    )
                    val settings = settingsRepository.getInitial()
                    val installer = try {
                        currentInstaller(settings)
                    } catch (e: Exception) {
                        Log.e("InstallManager", "Failed to initialize installer", e)
                        null
                    }

                    val result = if (installer == null) {
                        showFailedNotification(item, context.getString(com.looker.droidify.R.string.unknown_error_DESC))
                        InstallState.Failed
                    } else {
                        when (
                            val outcome = safeInstallOutcome(INSTALL_TIMEOUT) {
                                withContext(Dispatchers.IO) { installer.install(item) }
                            }
                        ) {
                            is SafeInstallOutcome.Completed -> outcome.state
                            SafeInstallOutcome.TimedOut -> {
                                Log.e("InstallManager", "Install timed out for ${item.packageName.name}")
                                showFailedNotification(item, context.getString(com.looker.droidify.R.string.install_timed_out))
                                InstallState.Failed
                            }

                            is SafeInstallOutcome.Error -> {
                                Log.e(
                                    "InstallManager",
                                    "Install failed for ${item.packageName.name}",
                                    outcome.throwable,
                                )
                                showFailedNotification(item, context.getString(com.looker.droidify.R.string.unknown_error_DESC))
                                InstallState.Failed
                            }
                        }
                    }

                    if (result == InstallState.Installed) {
                        FailedUpdateTracker.recordSuccess(item.packageName.name)
                    } else if (result == InstallState.Failed && item.versionCode > 0L) {
                        FailedUpdateTracker.recordFailure(item.packageName.name, item.versionCode)
                    }
                    if (result == InstallState.Installed && installer !is LegacyInstaller) {
                        if (settings.deleteApkOnInstall) {
                            val apkFile = Cache.getReleaseFile(context, item.installFileName)
                            if (apkFile.exists()) {
                                apkFile.delete()
                            }
                        }
                    }
                    if (SyncService.autoUpdating) {
                        val updates = Database.ProductAdapter.getUpdates(settings.ignoreSignature)
                        when {
                            updates.isEmpty() -> {
                                SyncService.autoUpdating = false
                                notificationManager?.cancel(Constants.NOTIFICATION_ID_UPDATES)
                            }
                            updates.map { it.packageName } != SyncService.autoUpdateStartedFor -> {
                                notificationManager?.notify(
                                    Constants.NOTIFICATION_ID_UPDATES,
                                    updatesAvailableNotification(context, updates),
                                )
                            }
                        }
                    }
                    if (result != InstallState.Failed) {
                        notificationManager?.removeInstallNotification(item.packageName.name)
                    }
                    updateState { put(item.packageName, result) }
                }
            } finally {
                currentQueue.remove(item.packageName.name)
            }
        }
    }

    private fun showFailedNotification(item: InstallItem, errorDesc: String) {
        val appName = (context.packageManager.getPackageName(item.packageName.name)
            ?: item.packageName.name.substringAfterLast('.')).toString()
        val notification = context.createInstallNotification(
            appName = appName,
            state = InstallState.Failed,
        ) {
            setContentText(errorDesc)
        }
        notificationManager?.installNotification(
            packageName = item.packageName.name,
            notification = notification,
        )
    }

    companion object {
        private val INSTALL_TIMEOUT = 180.seconds
    }

    private fun CoroutineScope.uninstaller() = launch {
        uninstallItems.consumeEach {
            try {
                val settings = settingsRepository.getInitial()
                withContext(Dispatchers.IO) { currentInstaller(settings).uninstall(it) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(
                    "InstallManager",
                    "Uninstall failed for ${it.name}",
                    e,
                )
            }
        }
    }

    private fun currentInstaller(settings: Settings): Installer =
        when (settings.installerType) {
            InstallerType.LEGACY -> LegacyInstaller(context, settings.legacyInstallerComponent)
            InstallerType.SESSION -> SessionInstaller(context)
            InstallerType.SHIZUKU -> ShizukuInstaller(context)
            InstallerType.ROOT -> RootInstaller(context)
        }

    private inline fun updateState(block: MutableMap<PackageName, InstallState>.() -> Unit) {
        state.update { it.updateAsMutable(block) }
    }
}
