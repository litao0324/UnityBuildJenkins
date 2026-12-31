# Jenkins 兼容作业隔离验收

| 正式基线 | 独立验收作业 | 作业配置 |
| --- | --- | --- |
| [ArrowOut #622](http://10.10.2.182:8080/job/ArrowOut/622/) | [ArrowOut_Test](http://10.10.2.182:8080/job/ArrowOut_Test/) | [arrowout-android.yml](../resources/unityci/compatibility/jobs/arrowout-android.yml) |
| [ArrowOut_iOS #141](http://10.10.2.182:8080/job/ArrowOut_iOS/141/) | [ArrowOut_iOS_Test](http://10.10.2.182:8080/job/ArrowOut_iOS_Test/) | [arrowout-ios.yml](../resources/unityci/compatibility/jobs/arrowout-ios.yml) |
| [HexaSort #2806](http://10.10.2.182:8080/job/HexaSort/2806/) | [HexaSort_Test](http://10.10.2.182:8080/job/HexaSort_Test/) | [hexasort-android.yml](../resources/unityci/compatibility/jobs/hexasort-android.yml) |
| [HexaSort_iOS #1735](http://10.10.2.182:8080/job/HexaSort_iOS/1735/) | [HexaSort_iOS_Test](http://10.10.2.182:8080/job/HexaSort_iOS_Test/) | [hexasort-ios.yml](../resources/unityci/compatibility/jobs/hexasort-ios.yml) |

正式配置、内联脚本和经签名校验的基线产物备份位于 `.cache/jenkins-job-backups/compatibility-2026-12-28/`，目录权限为 700，文件权限为 600。ArrowOut iOS 最近一次成功构建使用 `origin/ox150`，正式表单默认值是 `origin/CI_MASTER`。对照构建时应记录实际分支和提交。

## iOS 共用流程与项目差异

两条正式 iOS 作业使用相同的六个表单参数，默认检出 `origin/CI_MASTER`。通用流程依次清理上一次 Unity 导出、调用 Unity、读取 `Info.plist` 版本及工程环境、安装 Pods，然后执行项目配置中的打包阶段。构建编号取当前 Jenkins 构建编号。之后共用 IPA 命名和归档、FileTool、TestFlight 及通知逻辑。测试作业在独立工作区导出，按需启用交付记录。隔离运行时，共用入口在安装 Pods 后替换测试工作区里匹配的 Crashlytics 和 Unity 上传脚本。

| 配置项 | ArrowOut | HexaSort |
| --- | --- | --- |
| 打包阶段与模式 | `Build iOS` 使用 `Both` 或 `AdHoc` | 启用商店包时先运行 `Build AppStore`，再运行 `Build AdHoc` |
| 项目脚本的输出目录 | `~/Desktop/AutoArrowOut` | `~/Desktop/AutoHexaSort` |
| 原始 IPA 与 Ad Hoc 命名前缀 | `ArrowCrush.ipa`，前缀 `ArrowCrush` | `DreamHex.ipa`，前缀 `HexaSort` |
| TestFlight 上传脚本 | `UploadAppStoreTool.sh` | `UploadAppStoreToolLongWind.sh` |

## 新项目配置清单

复制最接近的同平台作业配置，并登记作业名、工程目录、平台、节点、游戏仓库、凭据 ID 与默认分支。核对 Unity 编辑器版本及导出方法、Gradle 工具名或 CocoaPods 和 Xcode 签名设置。用首个成功导出确认产物路径、包标识和命名格式，再登记分发工具与通知地址、参数顺序和必要的覆盖项。iOS 项目的通用默认值在 [ios.yml](../resources/unityci/compatibility/ios.yml)。新项目在自己的作业配置中声明打包阶段、工作区输出重定位规则、IPA 名称及上传工具。在 `pipelines/` 下按项目和平台命名 Jenkinsfile。正式和测试作业都调用 `unityCompatibility(job: id, profile: name)`，按[入口表](../README.md#jenkins-作业与脚本路径)选择 profile。

## 查看或同步项目作业

在 Jenkins Script Console 中使用管理员账号并指定可信的仓库检出路径。默认预览。`install` 必须显式传入非空 `targets` 列表，按项目配置 ID 选择作业。其他模式省略 `targets` 时会读取 `jobs/` 下的全部 `.yml` 配置。

```groovy
def root = '/Users/mavl/Documents/JenkinsBuild'
def cfg = new Binding([
    repoRoot: root,
    out: out,
    mode: 'preview',
    targets: ['arrowout-android']
])
def loader = jenkins.model.Jenkins.get().pluginManager.uberClassLoader
new GroovyShell(loader, cfg).evaluate(
    new File(root, 'jenkins/compatibility/sync-jobs.groovy')
)
```

1. `preview` 解析共享、平台和作业定义，显示参数类型、说明、默认值、顺序和仓库匹配。已有正式作业存在时逐项对照。
2. `initialize` 按项目 YAML 的 `job` 创建管理员专用的新作业并提交仅检出的首次构建。首次构建成功或已排队时，重复初始化会跳过。作业的首次检出只触及 `scm-bootstrap` 子目录。
3. `verify` 调用控制器的 Git Parameter 分支列表接口并校验默认分支。失败时检查首次检出和 Git 凭据后重试。
4. `install` 只在明确切换正式作业时执行。先确认作业空闲，已保存原配置且已有成功构建。除 `targets` 外，在 Binding 中明确指定镜像上已验证的 `libraryVersion` 标签或完整提交号。安装生成的内联脚本固定该版本并调用 `unityCompatibility(job: id)`，不接收 `pipelineScm`。确认原表单、触发器和权限不变。
5. 验收作业从本机只读镜像 `git://127.0.0.1:9419/JenkinsBuild.git` 的 `main` 分支检出 Jenkinsfile。升级时按[切换与回退](../README.md#切换与回退)同时核对镜像版本、共享库提交和 Script Path，无需运行正式安装脚本。

## 当前隔离验收

四个测试作业使用 `android-test` 或 `ios-test`，默认只归档。可传 `revision` 固定游戏源码。选择分支或提交不会改变[导出清单配置](../README.md#unity-导出清单)。验收清单时，选择已接入导出器的源码，并确认项目 YAML 已启用清单，或在隔离入口添加 `metadata: 'manifest'`。检查归档中的 `unity-export.json`，不要将它与 Jenkins 的 `build-manifest.json` 混淆。

要核对交付参数，改用同平台的 `android-delivery-test` 或 `ios-delivery-test`。下例只在启用 NAS 的独立 Android 交付验收中模拟失败。

```groovy
unityCompatibility(job: 'hexasort-android', profile: 'android-delivery-test', nasFailure: true)
```

## 测试作业切换到 SCM

2026-12-29 将 `ArrowOut_Test`、`ArrowOut_iOS_Test`、`HexaSort_Test` 和 `HexaSort_iOS_Test` 切换到本机镜像的 `jenkins-compatibility-test` 分支。各自的 Script Path 对应 `pipelines/compatibility/` 下的 Jenkinsfile。游戏源码的 Git Parameter 匹配继续使用相应的游戏仓库 URL。 Jenkins 轻量读取四份 Jenkinsfile 均成功。按上述作业顺序，分支下拉返回 13、13、20、20 条，均包含 `origin/CI_MASTER`。切换前后逐项比对，仅 Pipeline Definition 有差异，构建历史、下一个编号、表单与权限均一致。

同日退役了 `Unity Build` 试点及其仓库内专用入口、表单与项目配置。完整作业目录、工作区、原试点文件和四个测试作业切换前的 `config.xml` 位于本机 `.cache/jenkins-job-backups/unity-build-retirement-2026-12-29/`。

## 控制器验收记录

- 第一批三个 `_Test` 作业的 #1 仅执行源码检出，均成功。Git Parameter 返回的分支数依次为 13、13、20，三个表单的默认分支均为 `origin/CI_MASTER`。
- 使用原参数名向三个 `buildWithParameters` 入口提交，均收到 HTTP 201。重复初始化跳过构建，重复安装的 `config.xml` 内容和修改时间一致。
- 三个默认场景的 SCM 检出记录均显示，游戏仓库提供 changelog 和轮询基线。共享库镜像只提供固定版本的库代码。三个验收作业均为手动触发。首轮成功构建的阶段名称和顺序分别与正式基线的 11、11、13 个阶段一致。
- 正式安装包基线已校验。ArrowOut Android 为 `1.1.4 (1140)`，ArrowOut iOS 为 `1.1.1 (141)`，HexaSort Android 为 `1.5.7 (1574)`。

## 产物和交付核对

- 在测试构建的 Artifacts 中检查 `compatibility-output/<编号>/packages/`和 Unity 日志。启用交付记录时另查 `delivery-calls.json`。工作区使用 Jenkins 的独立作业目录。
- Android 核对 APK、AAB 的包标识、版本和签名，再核对 FileTool 的参数顺序。自定义版本应覆盖版本号和环境，前端选 `Prod` 时后台也使用 `Prod`。读取已导出的 `Env.txt` 时，Jenkins 按两位分别记录环境，文件值 `10` 对应 `Prod / Sandbox`。
- iOS 调用来源分支的 `AutoBuild.sh`。测试工作区内的脚本副本将输出根目录改为测试目录，供同机并行保护正式导出。打开 `BUILD_APPSTORE` 时应产出 Ad Hoc 和 App Store 两个 IPA，关闭时仅归档 Ad Hoc IPA。日常测试跳过 TestFlight，启用交付记录时通过替身记录商店包的上传调用。
- HexaSort 的 Firebase 配置使用工作区 JSON。NAS 测试替身位于相同阶段。成功构建归档 `nas-upload-result.json`，模拟客户端失败时仍执行后续阶段，NAS 阶段显示 `FAILURE`，构建显示 `UNSTABLE`。
- 使用交付验收 profile 核对调用参数时，以归档里的本机替身记录为依据。真实发布与正式切换须按[实施计划](jenkins-build-plan.md)继续验收。

## iOS 新配置验收范围

ArrowOut 的全量验收沿用既有结果。本轮通过轻量替身检查两个项目在 `BUILD_APPSTORE` 开关两态的阶段顺序、打包参数、IPA 命名、输出隔离和上传工具选择。实际打包只运行新接入的 HexaSort iOS 双包场景。它的首次 SCM 检出成功，分支下拉返回 20 条分支，表单与正式作业一致。符号隔离修正在两个游戏生成的 Xcode 工程副本上定向验证，其他构建脚本保持一致。

## 通用符号隔离构建补验

`iOS_SymbolIsolation_Test #1` 使用 `v0.6.0-test.7` 在两款游戏的已导出工程副本上调用与 iOS 构建相同的共享入口。Xcode 只执行通过校验的替换脚本。已有的 Unity 导出、CocoaPods、归档和 IPA 验收结果继续沿用。

| 工程 | Crashlytics 跳过次数 | Unity 跳过次数 |
| --- | --- | --- |
| ArrowOut | 2 | 工程内无对应阶段 |
| HexaSort | 2 | 2，分别为 Unity-iPhone 和 UnityFramework |

两份工程的 `test: false` 对照均与输入文件逐字节一致。作业归档了 `coverage.log` 和 `symbol-build.log`，记录了原阶段清单和 Xcode 实际执行的跳过标记。`IOS_FIXTURE_ROOT` 指向包含两个项目子目录及 `project.pbxproj` 的快照目录。

2026-12-29 将完整作业目录、构建历史、控制台日志、归档产物和独立 Jenkinsfile 备份到本机 `.cache/jenkins-job-backups/ios-symbol-isolation-retirement-2026-12-29/`，核对文件校验和后从 Jenkins 删除了这条临时作业。`ArrowOut_iOS_Test` 和 `HexaSort_iOS_Test` 继续在 iOS 构建中调用同一个共享库步骤。

该临时作业留下的工程副本归档在 `~/.jenkins/workspace-archive/2026-12-29/workspace/iOS_SymbolIsolation_Test/`。归档根目录的 `README.md` 记录了原路径和恢复方式。

## 实际打包记录

| 作业和场景 | 固定共享库 | 结果 |
| --- | --- | --- |
| [ArrowOut_Test #5](http://10.10.2.182:8080/job/ArrowOut_Test/5/) 默认参数 | `v0.6.0-test.3` | APK 与 AAB 为 `1.1.4 (1140)`，包标识、签名与正式基线一致。测试检出 `a79a1716`。 |
| [ArrowOut_Test #6](http://10.10.2.182:8080/job/ArrowOut_Test/6/) 自定义版本和环境 | `v0.6.0-test.3` | APK 与 AAB 为 `2.0.7 (2097)`。前端输入 Prod、后台输入 Sandbox，产物记录为 Prod / Prod。签名校验通过。 |
| [ArrowOut_Test #7](http://10.10.2.182:8080/job/ArrowOut_Test/7/) 固定基线对照 | `v0.6.0-test.4` | 与正式 #622 使用相同提交 `834e60a0`、表单参数和 Unity 版本。APK、AAB 为 `1.1.4 (1140)`，包标识和签名通过。 |
| [ArrowOut_iOS_Test #3](http://10.10.2.182:8080/job/ArrowOut_iOS_Test/3/) `BUILD_APPSTORE=true` | `v0.6.0-test.3` | Ad Hoc 与 App Store IPA 为 `1.1.4 (3)`，签名和分发描述文件通过。测试检出 `a79a1716`，TestFlight 调用由工作区替身记录。 |
| [ArrowOut_iOS_Test #4](http://10.10.2.182:8080/job/ArrowOut_iOS_Test/4/) `BUILD_APPSTORE=false` | `v0.6.0-test.3` | 只归档签名有效的 Ad Hoc IPA `1.1.4 (4)`，交付记录只有 Ad Hoc 的 FileTool 调用和通知测试记录。 |
| [ArrowOut_iOS_Test #5](http://10.10.2.182:8080/job/ArrowOut_iOS_Test/5/) 固定基线对照 | `v0.6.0-test.4` | 与正式 #141 使用相同提交 `b158a79b`、表单参数、Unity 和 Xcode。Ad Hoc 与 App Store IPA 为 `1.1.1 (5)`，两类签名证书均与正式基线一致。 |
| [HexaSort_Test #4](http://10.10.2.182:8080/job/HexaSort_Test/4/) 默认参数、NAS 成功 | `v0.6.0-test.4` | 源码 `27599c65` 与正式基线相同。APK、AAB 为 `1.5.7 (1574)`。Firebase JSON 指向测试工作区，NAS 结果的文件名、大小及 SHA-256 与 APK 一致。 |
| [HexaSort_Test #5](http://10.10.2.182:8080/job/HexaSort_Test/5/) NAS 失败 | `v0.6.0-test.4` | 同一提交生成已签名 APK、AAB。NAS 阶段为 `FAILED`，构建为 `UNSTABLE`，后续两阶段继续成功。 |
| [HexaSort_iOS_Test #2](http://10.10.2.182:8080/job/HexaSort_iOS_Test/2/) 固定基线及补导出 | `v0.6.0-test.5` | 与正式 #1735 使用相同提交 `3ab80884` 和表单参数。Unity、Pods、App Store 归档和导出成功。发现 Xcode 启动 Crashlytics 后台符号上传后停止作业；日志未确认服务端接收结果。随后从该归档单独导出 Ad Hoc。两类 IPA 为 `1.5.7 (2)`，包标识、分发描述文件及签名证书核验通过。 |

Android 的两个验收入口固定到 `v0.6.0-test.4`，iOS 的两个验收入口固定到 `v0.6.0-test.7`。固定提交和 NAS 失败配置仅用于对应验收记录。HexaSort iOS 的两份已核验 IPA 位于本机 `.cache/compatibility/hexasort-ios-validation/packages/`。首次运行和正式基线均出现 Xcode 清理阶段的 nanopb 目录提示，归档与导出继续完成。

## 切换前保留的核对项

- HexaSort 兼容入口把 Firebase 符号配置中的路径展开为实际工程目录。正式脚本快照中的 `{PROJECT_NAME}` 缺少变量前缀。验收已确认工作区存在导出的符号目录。
- 当前 Android 入口在 `GetSize` 显式检查产物存在。旧脚本通过后续复制操作发现缺包。缺包时构建均会失败，报告失败的阶段有差异。
- TestFlight 等外部交付采用本地测试替身。Xcode 在一轮 App Store 导出时提示 Apple 会话过期，但本地归档、签名和分发描述文件核验均成功。实际上传仍需使用正式环境验证。

## 正式配置核对和回滚

切换权限确认后，使用届时空闲作业的最新快照。正式切换需要同步表单和受验收固定版本入口，然后读回核对。若需要回滚，从 Jenkins 管理入口恢复当时备份的完整 `config.xml`，校验原脚本、参数、权限和触发器，并核对恢复后的运行。

## Profile 隔离验收

2026-12-29 使用 `v0.6.0-test.8` 在四个现有 `_Test` 作业验证作业 profile。验收固定已知游戏源码提交，外部分发和通知使用测试替身。ArrowOut 的只打包场景引用 `v0.6.0-test.8-build-only`，该标签使用同一份共享库实现，并在验收配置中选择 `android-build-only`。

| 构建 | 结果 | 已核对 |
| --- | --- | --- |
| [ArrowOut_Test #8](http://10.10.2.182:8080/job/ArrowOut_Test/8/) | `SUCCESS` | APK、AAB、两次 FileTool 和通知 |
| [HexaSort_Test #6](http://10.10.2.182:8080/job/HexaSort_Test/6/) | `UNSTABLE`（预期） | APK、AAB、Firebase 测试配置。NAS 客户端模拟失败，NAS 阶段为 `FAILURE`，后续通知完成 |
| [ArrowOut_iOS_Test #6](http://10.10.2.182:8080/job/ArrowOut_iOS_Test/6/) | `SUCCESS` | `BUILD_APPSTORE=false`，只有 Ad Hoc IPA，交付记录为 FileTool 和通知 |
| [HexaSort_iOS_Test #3](http://10.10.2.182:8080/job/HexaSort_iOS_Test/3/) | `SUCCESS` | `BUILD_APPSTORE=true`，Ad Hoc 和 App Store IPA，交付记录按 TestFlight、FileTool、通知排序 |
| [ArrowOut_Test #9](http://10.10.2.182:8080/job/ArrowOut_Test/9/) | `SUCCESS` | 切换到 `android-build-only`，Jenkins 归档 APK 和 AAB，无分发或通知记录 |

五次构建的归档包均核对了包标识、版本和签名。两个 iOS 作业还核对了分发描述文件、Xcode 执行的符号上传跳过记录。HexaSort iOS 的 Xcode 清理阶段仍有基线中记录的 nanopb 目录提示，两种 IPA 均成功导出。四个正式作业的配置文件 SHA-256 与验收前一致。

## 由 profile 控制隔离运行

2026-12-29 使用 `v0.6.0-test.9` 验证四个现有测试作业。Jenkinsfile 只传测试作业配置 ID。作业配置继承原有项目、工具链和表单定义。共享库按 profile 校验 Jenkins 作业名、隔离工作区及 iOS 导出目录、恢复缓存，并归档测试产物和日志。日常测试的外部交付模式为 `skip`。

| 构建 | Profile | 结果 |
| --- | --- | --- |
| [ArrowOut_Test #10](http://10.10.2.182:8080/job/ArrowOut_Test/10/) | `android-test` | 成功，归档 APK 和 AAB |
| [HexaSort_Test #7](http://10.10.2.182:8080/job/HexaSort_Test/7/) | `android-test` | 成功，归档 APK 和 AAB |
| [ArrowOut_iOS_Test #7](http://10.10.2.182:8080/job/ArrowOut_iOS_Test/7/) | `ios-test` | 成功，归档 Ad Hoc 和 App Store IPA，Xcode 跳过 2 个符号上传脚本 |
| [HexaSort_iOS_Test #4](http://10.10.2.182:8080/job/HexaSort_iOS_Test/4/) | `ios-test` | 成功，归档 Ad Hoc IPA，Xcode 跳过 4 个符号上传脚本 |

四次构建均核验了归档产物的包标识、版本和签名。归档中包含构建清单和 Unity 日志，无分发、通知、NAS 或 Firebase 调用记录。另用本地替身验证了检出失败后的日志归档、作业身份校验、交付拦截以及 `record` 模式。四个正式作业的配置文件校验值与验收前一致。

`v0.6.0-test.10` 将测试 profile 的选择移到现有 Jenkinsfile，四个入口改用原项目配置 ID。本地校验确认四个项目的正式、隔离及交付记录配置与 `v0.6.0-test.9` 解析结果一致。

`v0.6.0-test.12` 允许同一个项目作业通过 Jenkinsfile 选择正式或测试 profile。测试 checkout、打包和归档都在独立的 `@isolated` 工作区执行。默认缓存目录按项目、Unity 版本和平台推导，保持两个 iOS 缓存路径，并补齐两个 Android 缓存路径。
