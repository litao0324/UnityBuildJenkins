# iOS 打包迁移基线

2026-12-31 · [改造计划](ios-build-plan.md)第一阶段 · 共享库仓库起点 `7882048`

## 历史对照

三个正式作业的下列记录均为成功的双包构建，未勾选自定义版本。提交来自对应构建的检出日志，耗时来自 Jenkins 的整次作业记录，包含交付时间。它们不能直接用来推算归档提速。

| 作业 | 分支与游戏提交 | 版本（构建号） | 源码 Env.txt | 总耗时 | 单份归档占用 |
| --- | --- | --- | --- | ---: | ---: |
| ArrowOut_iOS #141 | ox150 · `b158a79bb6263a2b386584a79b0fd7719cc914de` | 1.1.1（141） | `11` | 695.871 秒 | 约 1.3 GiB |
| Traffic_iOS #15088 | JenkinsBuild_Test · `22ba793d109684c7315986fe6fd8cd9d20a27d55` | 1.6.3（15088） | `11` | 1292.990 秒 | 约 903 MiB |
| HexaSort_iOS #1735 | CI_MASTER · `3ab80884c269d89e09a5d35e3880687745d3db44` | 1.5.7（1735） | `00` | 1161.997 秒 | 约 1.4 GiB |

- 三个项目均使用 Unity 2022.3.62f2，入口场景为 `Assets/MainGame/Scene/EnterScene.unity`。六个历史 IPA 均记录 Xcode 17E192、iPhoneOS 26.4，与当前 Xcode 26.4 一致。Traffic 正式入口为 `489037a`，库为 `d5af1f7`。另外两项使用内联脚本。
- HexaSort 当前正式工作区的 HEAD 为 `f14db3f`，不能用它代表 #1735。两版的打包脚本、两份导出 plist、BuildExportor.cs 及 Unity 版本文件内容一致。复测须固定上表中的完整提交。
- 旧版对照文件均可从对应游戏提交的 `<项目名>/` 下读取。按 `AutoBuild.sh`、`AdHoc.plist`、`AppStore.plist` 顺序，Git blob 短标识分别为 ArrowOut `abe92710 / b4df419c / 88ca1c3c`、Traffic `0c7cd33a / 9df17faa / c3c5b81e`、HexaSort `cdd75464 / b7960cd3 / ecb5580d`。
- 旧版桌面输出根目录为 `~/Desktop/Auto<项目名>`。各包名、交付前缀和六份实际版本见计划第二节。上传参数依次为商店包路径、App ID、Bundle ID、版本、构建号。FileTool 参数依次为重命名后的 Ad Hoc 包路径、项目、分支、前端环境、iOS、版本、构建号。
- 迁移前执行 `JAVA_HOME=/opt/homebrew/opt/openjdk@17 tests/acceptance/run.sh`，三个项目的 Android、iOS 共六组离线回归通过。该测试以替身执行，不会真实上传。

在构建机仓库根目录执行 `/usr/bin/python3 tests/ios/check-baseline.py` 可只读核对检出版本、成功次数、元数据及历史 IPA 的嵌入描述文件。复测结果为 ArrowOut 一次归档、两次导出，Traffic 和 HexaSort 各两次归档、两次导出。六个 IPA 中共 12 个目标的描述文件名称、团队、导出用途均与原配置相符。若后续桌面包被新版本替换，需取回相应历史包才能复测。

## 签名与交付

| 检查项 | 观察结果 | 迁移验收要求 |
| --- | --- | --- |
| 主应用和 Push 的两种描述文件 | 12 组均找到匹配 Bundle ID 和有效签名身份的候选。ArrowOut 的候选到 2027-04-17，Traffic 到 2027-10-12，HexaSort 到 2027-10-16 | 每次按当前节点复核团队、用途、证书、授权与有效期。Traffic 和 HexaSort 均有同名过期副本，须排除后再判定唯一性 |
| 旧归档 | 三个项目各一份历史归档的应用通过 `codesign --verify --deep --strict`，已签名的推送环境均为 production | 已导出的 ArrowOut、Traffic 工程源 entitlements 中为 development。按分发签名核对最终授权，不能仅用源文件逐字比较 |
| 主应用与扩展 | 6 个历史 IPA 中 5 个版本不一致 | 同步后校验归档和所有 IPA |
| 环境 | 内联脚本将 `10` 的后台误报为 Prod | 区分实际导出值和通知解析结果 |
| 上传失败 | 模拟上传返回 42 时，ArrowOut 和 HexaSort 工具返回 0，Traffic 返回 42 | 修复后验证工具退出码及后续步骤中止 |
| 工作区 | 检查时可用约 311 GiB。HexaSort 正式工作区和 `@isolated` 工作区均无现存 proj.ios | 后续在 `HexaSort_iOS_Test/HexaSort` 找到对应 #1735 源码提交的历史导出，复制到独立目录验收 |
| 真机 | 检查时未见在线 iOS 真机 | 登记设备安装和启动仍待验收 |

以上是历史证据和只读检查。未验证 Jenkins 服务账户实际签名、新版导出、真机启动或真实交付。设备、密钥、证书内容和上传凭据不写入仓库。
