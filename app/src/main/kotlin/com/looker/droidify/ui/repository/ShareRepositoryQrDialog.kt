package com.looker.droidify.ui.repository

import android.app.Dialog
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.core.view.isVisible
import androidx.fragment.app.DialogFragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.looker.droidify.R
import com.looker.droidify.database.Database
import com.looker.droidify.databinding.DialogShareRepoQrBinding
import com.looker.droidify.model.Repository
import com.looker.droidify.utility.RepoQrBitmap
import com.looker.droidify.utility.RepoQrCodec
import com.looker.droidify.utility.common.extension.copyToClipboard
import kotlin.math.roundToInt

class ShareRepositoryQrDialog : DialogFragment() {

    private var _binding: DialogShareRepoQrBinding? = null
    private var repository: Repository? = null
    private var currentUri: String = ""

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val repoId = arguments?.getLong(ARG_REPO_ID, -1L) ?: -1L
        val repo = if (repoId >= 0L) Database.RepositoryAdapter.get(repoId) else null
        repository = repo
        if (repo == null) {
            return MaterialAlertDialogBuilder(requireContext()).create()
        }

        val binding = DialogShareRepoQrBinding.inflate(layoutInflater)
        _binding = binding

        val hasAuth = RepoQrCodec.hasBasicAuth(repo)
        val includeCredentials = hasAuth &&
            (savedInstanceState?.getBoolean(KEY_INCLUDE_CREDENTIALS, false) ?: false)

        binding.repoName.text = repo.name
        binding.repoAddress.text = repo.address
        binding.includeCredentialsRow.isVisible = hasAuth
        binding.includeCredentialsSwitch.isChecked = includeCredentials
        renderQr(repo, includeCredentials)

        binding.includeCredentialsSwitch.setOnCheckedChangeListener { _, isChecked ->
            renderQr(repo, isChecked)
        }

        binding.copyButton.setOnClickListener {
            if (currentUri.isNotEmpty()) {
                requireContext().copyToClipboard(currentUri)
                Toast.makeText(requireContext(), R.string.link_copied, Toast.LENGTH_SHORT).show()
            }
        }

        binding.shareButton.setOnClickListener {
            if (currentUri.isNotEmpty()) {
                val shareIntent = Intent(Intent.ACTION_SEND)
                    .setType("text/plain")
                    .putExtra(Intent.EXTRA_TEXT, currentUri)
                runCatching {
                    startActivity(
                        Intent.createChooser(shareIntent, getString(R.string.share_repository_qr)),
                    )
                }
            }
        }

        return MaterialAlertDialogBuilder(requireContext())
            .setView(binding.root)
            .create()
    }

    override fun onStart() {
        super.onStart()
        if (repository == null) {
            dismissAllowingStateLoss()
            return
        }
        dialog?.window?.let { window ->
            window.attributes = window.attributes.apply {
                screenBrightness = QR_SCREEN_BRIGHTNESS
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(
            KEY_INCLUDE_CREDENTIALS,
            _binding?.includeCredentialsSwitch?.isChecked == true,
        )
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    override fun onDestroy() {
        super.onDestroy()
        _binding = null
    }

    private fun renderQr(repo: Repository, includeCredentials: Boolean) {
        val uri = RepoQrCodec.encode(repo, includeCredentials = includeCredentials)
        currentUri = uri
        val sizePx = (QR_SIZE_DP * resources.displayMetrics.density).roundToInt().coerceAtLeast(QR_SIZE_DP)
        val bitmap = try {
            RepoQrBitmap.generate(uri, sizePx)
        } catch (_: Exception) {
            null
        }
        _binding?.qrImage?.setImageBitmap(bitmap)
    }

    companion object {
        const val TAG = "ShareRepositoryQrDialog"
        private const val ARG_REPO_ID = "repo_id"
        private const val KEY_INCLUDE_CREDENTIALS = "include_credentials"
        private const val QR_SIZE_DP = 240
        private const val QR_SCREEN_BRIGHTNESS = 0.9f

        fun newInstance(repositoryId: Long): ShareRepositoryQrDialog =
            ShareRepositoryQrDialog().apply {
                arguments = Bundle().apply {
                    putLong(ARG_REPO_ID, repositoryId)
                }
            }
    }
}