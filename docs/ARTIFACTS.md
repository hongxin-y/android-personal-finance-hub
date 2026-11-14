# 本地产物与仓库边界

本项目遵循仓库上级约定：被 `.gitignore` 忽略的生成目录放在项目专属产物库，仓库内对应目录保留 junction；涉及个人隐私或试验过程的文件则直接
从仓库工作树移出，只在产物库保留。产物库不是 Git 仓库，不能执行 `git init`、`git add` 或提交。

## 当前映射

| 仓库路径 | 产物库路径 | 内容 | 可重建 |
| --- | --- | --- | --- |
| `.codex-attachments/` | 同相对路径 | 用户附件、账单原件、截图和设计参考 | 否 |
| `.gradle/`、`.kotlin/` | 同相对路径 | Gradle/Kotlin 缓存与错误日志 | 是 |
| `.idea/`、`.oil-ui/` | 同相对路径 | IDE 与本地设计探索状态 | 是 |
| `app/build/`、`build/` | 同相对路径 | Android 构建中间文件与 APK | 是 |
| `app/offline-replay-output/` | 同相对路径 | 离线回放输出 | 是 |
| `work/` | 同相对路径 | 测试、构建、设备验收日志和截图 | 部分 |
| `third_party/` | 同相对路径 | 本地第三方暂存目录 | 是 |
| `local.properties` | 同相对路径 | 本机 Android SDK 路径 | 是 |

以下已跟踪过的私人/试验记录也已迁出，并加入 `.gitignore`，仓库不再保留副本：

- `taskbook.md`
- `docs/downloadfile-12.md`、`docs/downloadfile-13.md`、`docs/ledger_reconciliation_validation_v3.py`
- `docs/source_task_brief.md`、`docs/poc_plan.md`、`docs/user_setup_checklist.md`、`docs/acceptance_tests.md`、
  `docs/cmb_poc.md`、`docs/email-account-sync-implementation.md`、`research/open_source_audit.md`
- 历史 `verification_*`、`v07/v08/v09`、`offline-replay-*`、`s7-*`、`implementation-status*`、`labor_review.md`、
  `build.md`、`environment_installation.md`、`audit-fix-*`、`ui-audit-*`、`acceptance_matrix_coverage.md` 等记录

这些文件按原相对路径保存于产物库，包含真实账单案例、真机/构建验收和实验过程，不应复制回 Git 跟踪路径。
它们原先曾被 Git 跟踪，因此当前工作树会显示删除；提交这组删除后，后续版本不会再包含这些文件。此次没有改写
既有 Git 历史，也没有执行强制推送；若要求从 GitHub 的历史提交中彻底清除，需要单独做历史清理和远端协调。

真实账单、邮箱配置、设备日志、截图和私人试验记录不进入源码仓库，也不会被 APK 打包。`local.properties` 在当前
Windows 会话中只保留在产物库；由于普通权限不能创建文件符号链接，仓库侧不放副本，构建使用
`ANDROID_HOME`/`ANDROID_SDK_ROOT`，需要时可从产物库复制回本机。

## 操作

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\artifacts.ps1 status
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\artifacts.ps1 verify
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\artifacts.ps1 link
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\artifacts.ps1 manifest
```

不要使用 `git clean -xfd`，也不要对 junction 使用 `Remove-Item -Recurse`。解除联接只能执行：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\artifacts.ps1 unlink
```

产物清单位于本机项目产物库的 `MANIFEST.csv`，产物库说明位于同目录的
`README.md`。
