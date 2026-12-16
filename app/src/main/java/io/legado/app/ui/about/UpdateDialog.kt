package io.legado.app.ui.about

import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import androidx.lifecycle.lifecycleScope
import io.legado.app.R
import io.legado.app.base.BaseDialogFragment
import io.legado.app.databinding.DialogUpdateBinding
import io.legado.app.help.update.ApkInstaller
import io.legado.app.help.update.AppUpdate
import io.legado.app.help.update.UpdateDownloader
import io.legado.app.lib.theme.primaryColor
import io.legado.app.utils.setLayout
import io.legado.app.utils.toastOnUi
import io.legado.app.utils.viewbindingdelegate.viewBinding
import io.noties.markwon.Markwon
import io.noties.markwon.ext.tables.TablePlugin
import io.noties.markwon.html.HtmlPlugin
import io.noties.markwon.image.glide.GlideImagesPlugin
import kotlinx.coroutines.launch

class UpdateDialog() : BaseDialogFragment(R.layout.dialog_update) {

    constructor(updateInfo: AppUpdate.UpdateInfo) : this() {
        arguments = Bundle().apply {
            putString("newVersion", updateInfo.tagName)
            putString("updateBody", updateInfo.updateLog)
            putString("url", updateInfo.downloadUrl)
            putString("name", updateInfo.fileName)
            putLong("size", updateInfo.assetSize)
            putLong("versionCode", updateInfo.versionCode)
        }
    }

    val binding by viewBinding(DialogUpdateBinding::bind)

    private val updateInfo: AppUpdate.UpdateInfo by lazy {
        val args = requireArguments()
        AppUpdate.UpdateInfo(
            tagName = args.getString("newVersion").orEmpty(),
            versionName = args.getString("newVersion").orEmpty().removePrefix("v"),
            versionCode = args.getLong("versionCode"),
            updateLog = args.getString("updateBody").orEmpty(),
            downloadUrl = args.getString("url").orEmpty(),
            fileName = args.getString("name").orEmpty(),
            assetSize = args.getLong("size")
        )
    }

    private var downloading = false

    override fun onStart() {
        super.onStart()
        setLayout(0.9f, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    override fun onFragmentCreated(view: View, savedInstanceState: Bundle?) {
        binding.toolBar.setBackgroundColor(primaryColor)
        binding.toolBar.title = updateInfo.tagName
        val updateBody = arguments?.getString("updateBody")
        if (updateBody == null) {
            toastOnUi("没有数据")
            dismiss()
            return
        }
        binding.textView.post {
            Markwon.builder(requireContext())
                .usePlugin(GlideImagesPlugin.create(requireContext()))
                .usePlugin(HtmlPlugin.create())
                .usePlugin(TablePlugin.create(requireContext()))
                .build()
                .setMarkdown(binding.textView, updateBody)
        }
        binding.toolBar.inflateMenu(R.menu.app_update)
        binding.toolBar.setOnMenuItemClickListener {
            when (it.itemId) {
                R.id.menu_download -> onDownloadOrInstall()
            }
            return@setOnMenuItemClickListener true
        }
        if (UpdateDownloader.isDownloaded(updateInfo)) {
            setDownloadedState()
        } else {
            setDownloadIdleState()
        }
    }

    private fun menuItem() = binding.toolBar.menu.findItem(R.id.menu_download)

    private fun setDownloadIdleState() {
        downloading = false
        menuItem()?.apply {
            isEnabled = true
            title = getString(R.string.action_download)
        }
        binding.progressBar.visibility = View.GONE
        binding.tvProgress.visibility = View.GONE
    }

    private fun setDownloadingState(percent: Int) {
        downloading = true
        menuItem()?.apply {
            isEnabled = false
            title = if (percent >= 0) {
                getString(R.string.update_downloading, percent)
            } else {
                getString(R.string.downloading)
            }
        }
        binding.progressBar.visibility = View.VISIBLE
        binding.tvProgress.visibility = View.VISIBLE
        if (percent >= 0) {
            binding.progressBar.isIndeterminate = false
            binding.progressBar.progress = percent
            binding.tvProgress.text = getString(R.string.update_downloading, percent)
        } else {
            binding.progressBar.isIndeterminate = true
            binding.tvProgress.text = getString(R.string.downloading)
        }
    }

    private fun setDownloadedState() {
        downloading = false
        menuItem()?.apply {
            isEnabled = true
            title = getString(R.string.action_install)
        }
        binding.progressBar.visibility = View.GONE
        binding.tvProgress.visibility = View.GONE
    }

    private fun onDownloadOrInstall() {
        if (downloading) return
        if (UpdateDownloader.isDownloaded(updateInfo)) {
            installDownloaded()
        } else {
            startDownload()
        }
    }

    private fun startDownload() {
        if (updateInfo.downloadUrl.isEmpty() || updateInfo.fileName.isEmpty()) {
            toastOnUi(R.string.download_error)
            return
        }
        setDownloadingState(-1)
        lifecycleScope.launch {
            try {
                UpdateDownloader.download(updateInfo) { downloaded, total ->
                    binding.root.post {
                        if (view == null) return@post
                        val percent = if (total > 0L) {
                            (downloaded * 100L / total).toInt().coerceIn(0, 100)
                        } else {
                            -1
                        }
                        if (downloading) {
                            setDownloadingState(percent)
                        }
                    }
                }
                if (view != null) {
                    setDownloadedState()
                    toastOnUi(getString(R.string.download_success) + "，点击安装")
                }
            } catch (e: Exception) {
                if (view != null) {
                    setDownloadIdleState()
                    toastOnUi(
                        getString(
                            R.string.update_download_failed,
                            e.localizedMessage ?: e.javaClass.simpleName
                        )
                    )
                }
            }
        }
    }

    private fun installDownloaded() {
        val file = UpdateDownloader.downloadedFile(updateInfo.fileName)
        if (!file.exists()) {
            setDownloadIdleState()
            return
        }
        val activity = activity ?: return
        when (val result = ApkInstaller.startInstall(activity, file)) {
            is ApkInstaller.Result.NeedsUnknownSourcesPermission -> {
                activity.startActivity(ApkInstaller.buildUnknownSourcesIntent(activity))
                toastOnUi(R.string.update_install_unknown_sources)
            }

            is ApkInstaller.Result.Failed -> {
                toastOnUi(getString(R.string.update_install_failed, result.message))
            }

            is ApkInstaller.Result.Started -> Unit
        }
    }

}
