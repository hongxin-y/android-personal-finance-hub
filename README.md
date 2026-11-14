# Android Personal Finance Hub

一个本地优先的 Android 个人记账项目：导入支付宝、微信和招商银行账单，保留来源证据，整理交易，再按币种、分类和时间范围统计。

这是个人项目，不是银行或支付平台的官方客户端。支付宝、微信、招商银行和邮箱监听功能依赖第三方 App、服务器策略和真实设备环境，不能保证在所有版本、分身环境或账号状态下可用。

## 界面预览

下面的图片只使用虚构的商户、日期和金额，用于展示界面结构，不代表真实账单。

<table>
  <tr>
    <td><img src="docs/images/overview-mock.svg" alt="账本首页演示数据截图" /></td>
    <td><img src="docs/images/transactions-mock.svg" alt="交易明细演示数据截图" /></td>
  </tr>
  <tr>
    <td align="center">首页与统计</td>
    <td align="center">交易明细与筛选</td>
  </tr>
</table>

## 主要能力

- **文件导入**：支持支付宝、微信的 CSV/TSV/XLSX，以及招商银行部分文字型 PDF 和信用卡 PDF。
- **可追溯整理**：原始文件、物理行、解析字段和交易身份分开保存；重复导入不会重复记账。
- **跨来源处理**：支持本人互转、跨来源同笔、退款关联、拆分和待核对状态。
- **多币种统计**：保留原币种分开展示；需要时按历史汇率折算到目标币种。
- **邮箱辅助导入**：可在设备上配置多个 IMAP/SMTP 邮箱，验证后监控账单附件并交给现有导入流程。
- **本地隐私优先**：账单和邮箱凭据留在设备上，应用专用密码由 Android Keystore 保护。

## 快速启动

### 环境

- Windows、macOS 或 Linux
- JDK 17
- Android SDK 35
- Android 设备或模拟器（用于安装和交互验证）

仓库自带 Gradle Wrapper，不需要安装 Gradle。构建机应设置 `ANDROID_HOME` 或 `ANDROID_SDK_ROOT` 指向 Android SDK。

### 构建 Debug APK

PowerShell：

```powershell
git clone https://github.com/hongxin-y/android-personal-finance-hub.git
Set-Location android-personal-finance-hub

$env:ANDROID_HOME = "<Android SDK path>"
$env:ANDROID_SDK_ROOT = $env:ANDROID_HOME
.\gradlew.bat :app:assembleDebug
```

APK 生成在 `app/build/outputs/apk/debug/app-debug.apk`。连接了已授权 USB 调试设备时，可以覆盖安装：

```powershell
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

### 运行测试

```powershell
.\gradlew.bat :app:testDebugUnitTest
```

测试使用合成数据；需要真实账单、真实邮箱或真机的用例会明确标记为 `NEEDS_DEVICE_TEST`，不会把真实文件打进 APK。

## 第一次使用

1. 打开「导入」，选择账单来源和文件。
2. 先查看解析预览，确认新增、重复和待核对数量后再写入。
3. 在「账单」中按时间、来源、商户或分类筛选。
4. 在「整理」中处理跨来源交易、退款和规则配置。
5. 在「统计」中查看分类、趋势、热力图和多币种汇总。
6. 需要邮件自动导入时，在「设置 → 邮箱账单」绑定邮箱并完成验证码验证。

支付宝、微信和招商银行的账单申请仍需在对应官方 App 内完成身份验证和提交；本应用提供跳转辅助，不代填密码，也不声称拥有官方个人账单 API。

## 项目文档

- [`docs/README.md`](docs/README.md)：公开文档索引。
- [`docs/alipay-export-assistant.md`](docs/alipay-export-assistant.md)：支付宝账单申请辅助入口。
- [`docs/email-account-sync.md`](docs/email-account-sync.md)：邮箱绑定和附件导入。
- [`docs/offline_import_v02.md`](docs/offline_import_v02.md)：导入、预览和去重规则。
- [`docs/architecture.md`](docs/architecture.md)：架构和模块边界。
- [`docs/data_model.md`](docs/data_model.md)：本地账本数据模型。
- [`docs/matching_rules.md`](docs/matching_rules.md)：退款和跨来源匹配规则。
- [`docs/feasibility_report.md`](docs/feasibility_report.md)：平台可行性和能力边界。
- [`docs/ARTIFACTS.md`](docs/ARTIFACTS.md)：本地产物与公开仓库边界。
- [`SECURITY.md`](SECURITY.md)：安全和隐私报告规则。

个人账单、设备截图、邮箱凭据、数据库、APK、实验记录和构建日志不进入 Git；这些内容保存在本机项目产物库。公开仓库只保留源码、合成样例和可复用的技术文档。

## 当前版本与许可证

- 版本：`0.16.25`（versionCode `100`，Room schema `14`）
- 许可证：[Apache-2.0](LICENSE)
- 字体和依赖许可：`app/src/main/assets/licenses/`

Room 数据库目前不是数据库级加密；第三方 App 跳转、IMAP 监听和真实账单格式仍需按设备环境单独验证。发布范围和限制以 [SECURITY.md](SECURITY.md) 及公开文档为准。
