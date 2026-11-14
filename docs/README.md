# 文档索引

- [`ARTIFACTS.md`](ARTIFACTS.md)：本地构建产物、用户附件和工作日志的迁移边界。
- [`architecture.md`](architecture.md)：应用模块边界。
- [`acceptance_tests.md`](acceptance_tests.md)：验收清单。

被 `.gitignore` 忽略的文件不在仓库文档目录中保存，统一位于本机项目产物库；需要恢复或核对时运行 `scripts\artifacts.ps1`。

个人账单审计、真实文件回放、真机/构建验收和历史试验记录也遵循同一边界；它们不会在
`docs/` 留副本，具体相对路径见产物库的 `MANIFEST.csv`。
