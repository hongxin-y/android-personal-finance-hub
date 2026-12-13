# NAS 上的本地账本下载

下载页只提供 APK 和版本信息。Android 账本继续保存在设备上。服务运行在 NAS 的用户账户内，绑定该设备的 Tailscale IPv4 和端口 8768。用户 crontab 每分钟尝试启动服务，文件锁保证同时只运行一份。

## 发布 APK

先构建同一签名的 APK。发布不同的安装包时，递增 `app/build.gradle.kts` 中的 `versionCode`。

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\Publish-AndroidDownload.ps1 -Apk app\build\outputs\apk\debug\app-debug.apk
```

脚本验证本地 APK 的应用 ID、版本和签名，并让 NAS 核对文件长度及 SHA-256。NAS 先保存带版本号与摘要的 APK，再替换最新版本清单。原有版本的链接仍可下载。安装包和服务日志保存在 NAS 的 `~/.local/share/android-fin-app/`，本机临时元数据经过项目的 `work/` 联接写入产物库。

## 更新接口

手机或电脑连接同一个 Tailscale 网络后，可打开 `http://<NAS 的 Tailscale IPv4>:8768/`。同一地址下的 `latest.json` 使用 schemaVersion 1，包含 `applicationId`、`versionCode`、`versionName`、`minSdk`、`sizeBytes`、`sha256`、`signerSha256` 和相对 `apkUrl`。

从 0.16.27 起，在「设置 → 应用更新」点击「检查更新」。应用只从配置的 NAS 下载，校验文件大小、SHA-256、包名、版本号和当前签名后，交给系统安装器确认。首次在应用内安装时可能需要允许「本地账本」安装应用。
