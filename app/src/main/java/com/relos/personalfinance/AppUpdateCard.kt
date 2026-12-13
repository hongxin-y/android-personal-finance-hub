package com.relos.personalfinance

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data object Current : UpdateState
    data class Available(val release: AppRelease) : UpdateState
    data class Downloading(val percent: Int, val retrying: Boolean = false) : UpdateState
    data class Ready(val apk: File, val notice: String? = null) : UpdateState
    data class Error(val message: String) : UpdateState
}

internal class AppUpdateViewModel(
    application: Application,
    private val savedState: SavedStateHandle,
) : AndroidViewModel(application) {
    private val client = AppUpdateClient(application)
    // Android may kill the requesting process when the install permission changes.
    // Only the verified file is eligible for restoration, and only on the same app version.
    private val readyKey = "verified-apk-${BuildConfig.VERSION_CODE}"
    private val mutableState = MutableStateFlow<UpdateState>(
        savedState.get<File>(readyKey)?.let { UpdateState.Ready(it) } ?: UpdateState.Idle,
    )
    val state = mutableState.asStateFlow()

    fun check() = runUpdate(UpdateState.Checking) {
        client.check()?.let { UpdateState.Available(it) } ?: UpdateState.Current
    }

    fun download(release: AppRelease) = runUpdate(UpdateState.Downloading(0)) {
        val apk = client.download(release) { percent, retrying ->
            mutableState.value = UpdateState.Downloading(percent, retrying)
        }
        UpdateState.Ready(apk)
    }

    fun missingFile() {
        savedState.remove<File>(readyKey)
        mutableState.value = UpdateState.Error("安装包已被系统清理，请重新下载。")
    }

    fun installNotice(message: String?) {
        val ready = mutableState.value as? UpdateState.Ready ?: return
        mutableState.value = ready.copy(notice = message)
    }

    private fun runUpdate(initial: UpdateState, operation: suspend () -> UpdateState) {
        if (mutableState.value is UpdateState.Checking || mutableState.value is UpdateState.Downloading) return
        mutableState.value = initial
        viewModelScope.launch {
            mutableState.value = try {
                val result = withContext(Dispatchers.IO) { operation() }
                if (result is UpdateState.Ready) savedState[readyKey] = result.apk
                result
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (rejected: UpdateRejected) {
                UpdateState.Error(rejected.message.orEmpty())
            } catch (_: IOException) {
                UpdateState.Error("更新未完成。请确认 Tailscale 已连接、NAS 可访问且手机有可用空间，再重试。")
            } catch (_: android.content.pm.PackageManager.NameNotFoundException) {
                UpdateState.Error("无法读取当前账本的版本信息。")
            } catch (_: SecurityException) {
                UpdateState.Error("Android 阻止了更新，请检查设备限制后重试。")
            }
        }
    }
}

// Register at the activity level so the result arrives even if the settings tab was recreated.
@Composable
internal fun rememberUpdateInstaller(
    model: AppUpdateViewModel = viewModel(),
    onPermissionReturn: () -> Unit,
): () -> Unit {
    val context = LocalContext.current

    fun install() {
        val apk = (model.state.value as? UpdateState.Ready)?.apk ?: return
        model.installNotice(null)
        if (!apk.isFile) {
            model.missingFile()
            return
        }
        try {
            openUpdateInstaller(context, apk)
        } catch (_: ActivityNotFoundException) {
            model.installNotice("此设备没有可用的 Android 安装程序。")
        } catch (_: SecurityException) {
            model.installNotice("Android 阻止了安装，请检查设备的安装限制。")
        }
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        onPermissionReturn()
        if (context.packageManager.canRequestPackageInstalls()) install()
        else model.installNotice("请在系统设置中允许本地账本安装应用，然后点击「安装更新」。")
    }

    return {
        if (context.packageManager.canRequestPackageInstalls()) {
            install()
        } else {
            try {
                permission.launch(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")),
                )
            } catch (_: ActivityNotFoundException) {
                model.installNotice("无法打开系统的安装授权设置。")
            } catch (_: SecurityException) {
                model.installNotice("此设备限制了应用安装授权。")
            }
        }
    }
}

@Composable
internal fun AppUpdateCard(onInstall: () -> Unit, model: AppUpdateViewModel = viewModel()) {
    val context = LocalContext.current
    val state by model.state.collectAsStateWithLifecycle()
    ContentCard {
        LedgerPair(centered = true, start = {
            Text("应用更新", style = MaterialTheme.typography.titleMedium)
        }, end = {
            Text("当前版本 ${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        })
        when (val current = state) {
            UpdateState.Idle -> {
                Text("通过 Tailscale 从 NAS 获取新版。", style = MaterialTheme.typography.bodySmall)
            }
            UpdateState.Checking -> {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text("正在检查更新…", style = MaterialTheme.typography.bodySmall)
            }
            UpdateState.Current -> {
                Text("当前已是最新版。", style = MaterialTheme.typography.bodySmall)
            }
            is UpdateState.Available -> {
                Text(
                    "新版 ${current.release.versionName} · ${Formatter.formatShortFileSize(context, current.release.sizeBytes)}",
                    style = MaterialTheme.typography.bodyMedium,
                )
                PButtonPrimary(
                    onClick = { model.download(current.release) },
                    modifier = Modifier.fillMaxWidth().testTag("app-update-download"),
                ) { Text("下载更新") }
            }
            is UpdateState.Downloading -> {
                LinearProgressIndicator(progress = { current.percent / 100f }, modifier = Modifier.fillMaxWidth())
                Text(
                    when {
                        current.percent == 100 -> "正在校验安装包…"
                        current.retrying -> "正在重新下载 ${current.percent}%"
                        else -> "正在下载 ${current.percent}%"
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            is UpdateState.Ready -> {
                Text("安装包已校验，请在 Android 安装界面确认更新。", style = MaterialTheme.typography.bodySmall)
                current.notice?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                PButtonPrimary(
                    onClick = onInstall,
                    modifier = Modifier.fillMaxWidth().testTag("app-update-install"),
                ) { Text("安装更新") }
            }
            is UpdateState.Error -> {
                Text(current.message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        }
        if (state is UpdateState.Idle || state is UpdateState.Current || state is UpdateState.Error) {
            PButtonSecondary(
                onClick = model::check,
                modifier = Modifier.fillMaxWidth().testTag("app-update-check"),
            ) { Text(if (state is UpdateState.Error) "重新检查" else "检查更新") }
        }
    }
}

private fun openUpdateInstaller(context: Context, apk: File) {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", apk)
    context.startActivity(
        Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .apply {
                clipData = ClipData.newRawUri("本地账本更新", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            },
    )
}
