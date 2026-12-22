package com.looker.droidify.ui.repository

import android.view.View
import androidx.activity.result.ActivityResultLauncher
import androidx.fragment.app.Fragment
import com.google.android.material.snackbar.Snackbar
import com.looker.droidify.R
import com.looker.droidify.database.Database
import com.looker.droidify.model.Repository
import com.looker.droidify.service.SyncService
import com.looker.droidify.utility.RepoQrCodec
import com.looker.droidify.utility.common.hasLocalNetworkPermission
import com.looker.droidify.utility.extension.mainActivity
import com.looker.droidify.utility.isLocalHost
import io.github.g00fy2.quickie.QRResult
import io.github.g00fy2.quickie.ScanQRCode

internal fun Fragment.registerRepoQrScanner(
    getAnchorView: () -> View,
    getSyncBinder: () -> SyncService.Binder?,
): ActivityResultLauncher<Nothing?> = registerForActivityResult(ScanQRCode()) { result ->
    if (!isAdded || view == null) return@registerForActivityResult
    val anchor = getAnchorView()
    when (result) {
        is QRResult.QRUserCanceled -> Unit

        is QRResult.QRMissingPermission -> {
            Snackbar.make(
                anchor,
                R.string.qr_camera_permission_required,
                Snackbar.LENGTH_LONG,
            ).show()
        }

        is QRResult.QRError -> {
            Snackbar.make(
                anchor,
                R.string.qr_scan_failed,
                Snackbar.LENGTH_SHORT,
            ).show()
        }

        is QRResult.QRSuccess -> {
            val raw = result.content.rawValue?.trim().orEmpty()
            val decoded = RepoQrCodec.decode(raw)
            if (decoded == null) {
                Snackbar.make(anchor, R.string.invalid_address, Snackbar.LENGTH_SHORT).show()
                return@registerForActivityResult
            }

            val targetKey = RepoQrCodec.normalizedRepoKey(decoded.address)
            val isDuplicate = Database.RepositoryAdapter.getAll().any { repo ->
                (repo.mirrors + repo.address).any { RepoQrCodec.normalizedRepoKey(it) == targetKey }
            }
            if (isDuplicate) {
                Snackbar.make(anchor, R.string.already_exists, Snackbar.LENGTH_SHORT).show()
                mainActivity.navigateAddRepository(repoAddress = raw)
                return@registerForActivityResult
            }

            if (isLocalHost(decoded.address) && !requireContext().hasLocalNetworkPermission()) {
                mainActivity.navigateAddRepository(repoAddress = raw)
                return@registerForActivityResult
            }

            if (RepoQrCodec.canAutoAdd(decoded)) {
                val repo = Repository.newRepository(
                    address = decoded.address,
                    fingerprint = decoded.fingerprint,
                    authentication = decoded.authentication,
                )
                val saved = Database.RepositoryAdapter.put(repo)
                getSyncBinder()?.sync(saved)
                Snackbar.make(
                    anchor,
                    R.string.repository_added_syncing,
                    Snackbar.LENGTH_SHORT,
                ).show()
            } else {
                mainActivity.navigateAddRepository(repoAddress = raw)
            }
        }
    }
}