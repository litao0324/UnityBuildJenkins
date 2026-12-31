# UnityBuildJenkins

此仓库维护 Jenkins 的 `unity-ci` 共享库、Traffic 的正式入口、ArrowOut 与 HexaSort 的兼容构建入口和参数配置。

## 开发与验收

| 任务 | 入口 |
| --- | --- |
| 了解通用管线和作业配置 | [构建计划](docs/jenkins-build-plan.md) · [隔离验收手册](docs/compatibility-acceptance.md) |
| 核对 iOS 迁移范围、现状和回退条件 | [改造计划](docs/ios-build-plan.md) · [历史基线](docs/ios-build-baseline.md) · [本机验收结果](docs/ios-build-acceptance.md) |
| 只运行 Jenkins 管线离线回归 | [`tests/acceptance/run.sh`](tests/acceptance/run.sh) |
| 一起运行 iOS 脚本测试和管线离线回归 | [`tests/ios/run.sh`](tests/ios/run.sh) |

两套离线测试均使用本机 Jenkins WAR 和插件，不会提交 Jenkins 作业或触发真实分发。运行条件见[离线回归](docs/ios-build-acceptance.md#离线回归)。

## 目录结构

| 目录 | 用途 |
| --- | --- |
| `pipelines/production/` | Traffic 的 Android、iOS 正式入口，固定共享库提交 |
| `pipelines/compatibility/` | ArrowOut 和 HexaSort 各自的 Android、iOS 测试入口 |
| `vars/` | 通用构建、项目配置、平台打包与真实交付。独立的 `unityAcceptance.groovy` 仅供验收作业调用 |
| `src/acceptance/` | 临时分支规则、交付记录和 NAS 故障模拟 |
| `tests/acceptance/` | 离线管线回归与 iOS 符号隔离核验工具 |
| `tests/ios/` | iOS 历史基线核对、打包、签名、导出配置和缓存测试 |
| `resources/unityci/compatibility/` | 项目 YAML、共用参数、profile 和 iOS 符号上传隔离脚本 |
| `resources/unityci/ios/` | 共享归档与导出脚本、签名预检和产物校验 |
| `jenkins/compatibility/` | 将项目配置同步至 Jenkins 作业的 Groovy 脚本 |
| `docs/` | 实施计划、验收记录和回滚步骤 |
| `.cache/` | 本机验收产物、候选 Git 工作树和作业配置备份，由 Git 忽略 |

游戏工程由各作业从对应的源码仓库检出。Jenkins 本机数据在 `~/.jenkins/`，其中 `jobs/` 存放作业配置和构建历史，`workspace/` 存放源码检出与中间产物，`unity-ci-cache/` 存放 Unity 导入缓存，`tools/` 存放工具链和交付脚本，`pipeline-git/` 存放共享库和流水线入口的 Git 镜像。

退役工作区归档在 `~/.jenkins/workspace-archive/` 下。按日期查阅其中的 `README.md` 即可核对归档原因、原路径和恢复方式。

## Traffic 正式作业

`Traffic` 和 `Traffic_iOS` 使用 Pipeline script from SCM，从 `https://github.com/litao0324/UnityBuildJenkins.git` 读取 [Android](pipelines/production/traffic-android.Jenkinsfile) 和 [iOS](pipelines/production/traffic-ios.Jenkinsfile) 入口。作业的 SCM 版本和入口中的全局共享库 `unity-ci` 均固定到 GitHub 提交。升级时先提交共享库，再更新两个入口中的库提交号，最后更新作业的 SCM 版本。不要用下文的内联安装方式覆盖这两个入口。

游戏源码仓库由参数 `REMOTE_BRANCH_NAME` 选择分支，默认 `origin/CI_MASTER`。两个作业始终校验 Unity 导出清单，所选分支需要支持 manifest。目前验证分支为 `origin/JenkinsBuild_Test`。Android 使用 `android-internal`，开启 Firebase 符号配置，关闭 NAS。iOS 使用 `ios-release`，勾选 `BUILD_APPSTORE` 时依次执行 AppStore 和 AdHoc 打包并交付 TestFlight 和 Ad Hoc，否则只分发 Ad Hoc。

## Jenkins 测试入口

四个按项目及平台划分的测试作业通过 **Pipeline script from SCM** 读取本机 Git 镜像 `git://127.0.0.1:9419/JenkinsBuild.git` 的 `main` 分支。四个入口均启用轻量检出，Jenkinsfile 固定共享库版本并调用独立的 `unityAcceptance` 入口。共享库按项目、Unity 版本和平台查找本机构建缓存，表单的分支下拉查询各自的游戏源码仓库。

| 作业 | Script Path |
| --- | --- |
| `ArrowOut_Test` | [pipelines/compatibility/arrowout-android.Jenkinsfile](pipelines/compatibility/arrowout-android.Jenkinsfile) |
| `ArrowOut_iOS_Test` | [pipelines/compatibility/arrowout-ios.Jenkinsfile](pipelines/compatibility/arrowout-ios.Jenkinsfile) |
| `HexaSort_Test` | [pipelines/compatibility/hexasort-android.Jenkinsfile](pipelines/compatibility/hexasort-android.Jenkinsfile) |
| `HexaSort_iOS_Test` | [pipelines/compatibility/hexasort-ios.Jenkinsfile](pipelines/compatibility/hexasort-ios.Jenkinsfile) |

这四个 SCM 路径仅供既有验收作业使用。`v0.6.0-test.15` 将临时分支选择和交付替身集中在 [UnityAcceptance](src/acceptance/UnityAcceptance.groovy)。选中 `origin/JenkinsBuild_Test` 时启用清单，其他分支遵循项目配置。日常打包只归档。验收分支可调用 `unityAcceptance(job: 'hexasort-android', recordDelivery: true, nasFailure: true)` 验证 NAS 失败。固定源码时可另传 `revision`。

使用内联入口的正式接入由[同步脚本](jenkins/compatibility/sync-jobs.groovy)按项目 YAML 的 `job` 定位。安装时显式传入 `targets` 和已验证的 `libraryVersion`，生成固定版本的内联入口，仅调用 `unityCompatibility(job: '项目配置 ID')`。已有正式作业不会随镜像更新自动切换。

## 通用构建入口

iOS 共享打包脚本的开关、隔离验证步骤和限制见[本机验收记录](docs/ios-build-acceptance.md)。当前配置保持 `legacy + project`。正式作业没有切换，单独的 App Store 模式只在脚本层开放。

| 调用场景 | 加载固定版本的共享库后，选择一个入口 |
| --- | --- |
| 正式作业，执行项目默认的构建和交付组合 | `unityCompatibility(job: 'arrowout-android')` |
| 独立作业，仅打包和归档 | `unityCompatibility(job: 'arrowout-android', isolated: true)` |
| 独立作业，显式选择日常验包配置 | `unityCompatibility(job: 'hexasort-ios', profile: 'ios-test')` |
| 独立作业，模拟项目实际启用的交付步骤 | `unityCompatibility(job: 'hexasort-android', profile: 'android-delivery-test', nasFailure: true)` |

隔离执行在 `@isolated` 工作区运行，禁用真实分发、通知、Firebase 配置更新和 iOS 符号上传。iOS 保留项目的 `BUILD_APPSTORE` 能力。固定提交 `revision` 和清单覆盖 `metadata: 'manifest'` 仅适用于隔离调用。正式作业只读取项目 YAML 中的 `unity.metadata`。省略该字段时读取原有版本和环境文件，启用清单后严格校验，失败即停止打包。归档的 `build-manifest.json` 中 `profile` 为项目配置名，隔离和交付状态分别看 `execution` 和 `deliveryMode`。

显式 `profile` 仅接受同平台的隔离配置。`android-test`、`ios-test` 跳过交付，`android-delivery-test`、`ios-delivery-test` 使用替身记录项目原有交付步骤。清单中的 `profile` 记录实际选择。正式作业不能使用测试入口，测试配置也不能与 `isolated: false` 同用。以上调用需要包含这些配置的共享库版本，不会自动改变已固定版本的 Jenkins 作业。

显式测试配置和现有 `unityAcceptance` 入口共用 `vars/unityAcceptance.groovy` 和 `src/acceptance/`。离线回归使用 JDK 17 和本机 Jenkins 依赖，运行 `tests/acceptance/run.sh`。

## 维护构建配置

- [作业和参数配置](resources/unityci/compatibility/)声明游戏仓库、凭据 ID、默认分支、Unity 版本和项目交付信息。iOS 共用默认值在 [ios.yml](resources/unityci/compatibility/ios.yml)。
- [profiles.yml](resources/unityci/compatibility/profiles.yml) 定义组合。作业 YAML 的 `profile` 选择组合，`delivery` 可按渠道覆盖配置。表单参数仍通过 `parameters.order` 和 `parameters.overrides` 配置。
- `android-build-only` 归档 APK 和 AAB。`android-internal` 另启用 FileTool、NAS 和通知，ArrowOut 关闭 NAS，HexaSort 启用 Firebase 符号配置。`ios-adhoc` 构建和分发 Ad Hoc。`ios-release` 还可通过 `BUILD_APPSTORE` 构建 App Store IPA 并调用 TestFlight。
- 测试工作区复用已有 `Library`。工作区缺少缓存时依次尝试 `~/.jenkins/unity-ci-cache/<项目>/<Unity版本>-<平台>/Library` 和 Unity 自行导入。平台目录后缀为 `android` 或 `ios`。
- [共享入口](vars/unityCompatibility.groovy)执行源码检出和构建阶段。[iOS 打包逻辑](vars/compatibilityIos.groovy)从项目配置读取打包模式和 IPA 文件名。
- 构建节点需要 Git、对应版本的 Unity 和平台支持模块。Android 使用 Jenkins 的 Gradle 工具及 JDK 17，iOS 使用 Xcode、CocoaPods 和本机签名配置。
- 本机镜像位于 `~/.jenkins/pipeline-git/JenkinsBuild.git`。修改测试入口后，更新镜像的 `main`，并将 Jenkinsfile 中引用的新共享库标签一并发布。

`Unity Build` 试点已经退役。作业和原试点文件的恢复快照见[维护记录](docs/compatibility-acceptance.md#测试作业切换到-scm)。
