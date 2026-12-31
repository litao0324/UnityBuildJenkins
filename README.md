# UnityBuildJenkins

此仓库维护 Jenkins 的 `unity-ci` 共享库，以及 Traffic、ArrowOut 和 HexaSort 的构建入口与参数配置。

## 开发与验收

| 任务 | 入口 |
| --- | --- |
| 了解可插拔管线、项目回调与平台打包 | [设计说明](docs/pluggable-pipeline.md) · [架构图](docs/pluggable-pipeline.png) |
| 选择 Profile，核对项目覆盖和隔离规则 | [Profile 管线设计](docs/profile-pipeline.md) · [策略解析图](docs/profile-pipeline.png) |
| 了解通用管线和作业配置 | [构建计划](docs/jenkins-build-plan.md) · [隔离验收手册](docs/compatibility-acceptance.md) |
| 核对 iOS 迁移范围、现状和回退条件 | [改造计划](docs/ios-build-plan.md) · [历史基线](docs/ios-build-baseline.md) · [本机验收结果](docs/ios-build-acceptance.md) |
| 只运行 Jenkins 管线离线回归 | [`tests/acceptance/run.sh`](tests/acceptance/run.sh) |
| 一起运行 iOS 脚本测试和管线离线回归 | [`tests/ios/run.sh`](tests/ios/run.sh) |

两套离线测试均使用本机 Jenkins WAR 和插件，不会提交 Jenkins 作业或触发真实分发。运行条件见[离线回归](docs/ios-build-acceptance.md#离线回归)。

## 目录结构

| 目录 | 用途 |
| --- | --- |
| `pipelines/` | 按项目和平台命名的 Jenkinsfile，统一调用 `unityCompatibility` |
| `vars/` | 解析 profile、运行构建、打包、交付及模拟交付 |
| `tests/acceptance/` | 离线管线回归与 iOS 符号隔离核验工具 |
| `tests/ios/` | iOS 历史基线核对、打包、签名、导出配置和缓存测试 |
| `resources/unityci/compatibility/` | 项目 YAML、共用参数、profile 和 iOS 符号上传隔离脚本 |
| `resources/unityci/ios/` | 共享归档与导出脚本、签名预检和产物校验 |
| `jenkins/compatibility/` | 将项目配置同步至 Jenkins 作业的 Groovy 脚本 |
| `docs/` | 实施计划、验收记录和回滚步骤 |
| `.cache/` | 本机验收产物、候选 Git 工作树和作业配置备份，由 Git 忽略 |

游戏工程由各作业从对应的源码仓库检出。Jenkins 本机数据在 `~/.jenkins/`，其中 `jobs/` 存放作业配置和构建历史，`workspace/` 存放源码检出与中间产物，`unity-ci-cache/` 存放 Unity 导入缓存，`tools/` 存放工具链和交付脚本，`pipeline-git/` 存放共享库和流水线入口的 Git 镜像。

退役工作区归档在 `~/.jenkins/workspace-archive/` 下。按日期查阅其中的 `README.md` 即可核对归档原因、原路径和恢复方式。

## 通用构建入口

每个 Jenkinsfile 固定 `unity-ci` 共享库的提交号。用 `job` 选取[项目配置](resources/unityci/compatibility/jobs/)，用 [profile](resources/unityci/compatibility/profiles.yml) 选择执行方式。同一项目可在不同作业中使用不同的 profile。

```groovy
// 在 Traffic_iOS 正式作业中运行
unityCompatibility(job: 'traffic-ios', profile: 'ios-release')
```

```groovy
// 在独立测试作业中运行
unityCompatibility(job: 'traffic-ios', profile: 'ios-test')
```

| 用途 | Android | iOS | 交付行为 |
| --- | --- | --- | --- |
| 正式构建 | `android-internal`、`android-build-only` | `ios-release`、`ios-adhoc` | 按项目 YAML 和 profile 执行 |
| 日常验包 | `android-test` | `ios-test` | 归档产物，跳过分发和通知 |
| 交付验收 | `android-delivery-test` | `ios-delivery-test` | 归档产物，记录项目启用的交付步骤，不对外发送 |

正式构建校验 Jenkins 作业全名和项目 YAML 中的默认 profile。旧内联入口省略 `profile` 时继续使用该默认值。正式作业拒绝测试 profile，独立测试作业也不能使用正式 profile。测试必须匹配平台，不能扩大项目的 App Store 打包权限。

测试构建使用 `@isolated` 工作区，禁用真实分发、通知、Firebase 配置更新和 iOS 符号上传。仅测试构建可传入 `revision` 固定源码或覆盖 iOS 打包开关。归档的 `build-manifest.json` 记录实际使用的 `profile`、`execution` 和 `deliveryMode`。模拟 NAS 失败的示例见[隔离验收手册](docs/compatibility-acceptance.md#当前隔离验收)。

游戏运行环境由 Unity 和 `IS_CUSTOM_VERSION` 决定。iOS 默认采用 Unity 保存的版本号和前后台环境，勾选后分别读取 `VERSION_NAME`、`ENV_NAME`、`NET_ENV_NAME`，构建号始终使用 `BUILD_ID`。当前打包开关保持 `legacy + project`，共享打包模式和测试范围见[本机验收记录](docs/ios-build-acceptance.md)。

### Unity 导出清单

分支名只用于选择源码。Jenkins 通过以下两处配置决定是否要求 Unity 生成 `unity-export.json`。

- **项目默认值**。在作业 YAML 的 `unity` 下设置 `metadata: manifest`，正式和隔离构建均生效。Traffic 的两个作业已启用。
- **单独验收**。隔离入口可显式启用清单，正式入口不接受该参数。以下示例要求所选游戏源码支持导出清单。

```groovy
unityCompatibility(job: 'arrowout-android', profile: 'android-test', metadata: 'manifest')
```

两处都未配置时，Jenkins 从导出工程和 `Env.txt` 读取构建信息。启用后，清单缺失或校验失败会终止构建，不会切换到旧读取方式。

## Jenkins 作业与脚本路径

下表列出本版仓库的 Script Path。已部署的作业仍使用旧路径，切换时需同时核对 SCM 版本和路径。

| Jenkins 作业 | Script Path | Profile |
| --- | --- | --- |
| `Traffic` | [pipelines/traffic-android.Jenkinsfile](pipelines/traffic-android.Jenkinsfile) | `android-internal` |
| `Traffic_iOS` | [pipelines/traffic-ios.Jenkinsfile](pipelines/traffic-ios.Jenkinsfile) | `ios-release` |
| `ArrowOut_Test` | [pipelines/arrowout-android.Jenkinsfile](pipelines/arrowout-android.Jenkinsfile) | `android-test` |
| `ArrowOut_iOS_Test` | [pipelines/arrowout-ios.Jenkinsfile](pipelines/arrowout-ios.Jenkinsfile) | `ios-test` |
| `HexaSort_Test` | [pipelines/hexasort-android.Jenkinsfile](pipelines/hexasort-android.Jenkinsfile) | `android-test` |
| `HexaSort_iOS_Test` | [pipelines/hexasort-ios.Jenkinsfile](pipelines/hexasort-ios.Jenkinsfile) | `ios-test` |

### 切换与回退

- Traffic 两个正式作业从 [GitHub](https://github.com/litao0324/UnityBuildJenkins.git) 读取固定提交 `489037a` 下的 `pipelines/production/`。获准切换时，将作业的 SCM 提交号指向包含新 Jenkinsfile 的版本，同时改为表中路径。正式作业始终要求游戏分支支持 Unity 导出清单，默认分支为 `origin/CI_MASTER`。不要用内联安装脚本覆盖这两个作业。
- 四个测试作业轻量检出本机只读镜像 `git://127.0.0.1:9419/JenkinsBuild.git` 的 `main`，原路径为 `pipelines/compatibility/`。更新镜像前先记录原提交并暂停触发，在同一维护窗口将四个 Script Path 改为表中路径，确认镜像包含入口及其固定的共享库提交后再恢复触发。单独更新镜像会让旧路径失效。
- 回退时将 SCM 版本或镜像和 Script Path 一起恢复到原值。游戏分支参数仍查询对应游戏仓库。ArrowOut 和 HexaSort 的正式内联作业不在本次 SCM 路径调整范围内。

## 维护构建配置

- [作业和参数配置](resources/unityci/compatibility/)声明游戏仓库、凭据 ID、默认分支、Unity 版本和项目交付信息。iOS 共用默认值在 [ios.yml](resources/unityci/compatibility/ios.yml)。
- [profiles.yml](resources/unityci/compatibility/profiles.yml) 定义组合。作业 YAML 的 `profile` 选择组合，`delivery` 可按渠道覆盖配置。表单参数仍通过 `parameters.order` 和 `parameters.overrides` 配置。
- `android-build-only` 归档 APK 和 AAB。`android-internal` 另启用 FileTool、NAS 和通知，ArrowOut 关闭 NAS，HexaSort 启用 Firebase 符号配置。`ios-adhoc` 构建和分发 Ad Hoc。`ios-release` 还可通过 `BUILD_APPSTORE` 构建 App Store IPA 并调用 TestFlight。
- 测试工作区复用已有 `Library`。工作区缺少缓存时依次尝试 `~/.jenkins/unity-ci-cache/<项目>/<Unity版本>-<平台>/Library` 和 Unity 自行导入。平台目录后缀为 `android` 或 `ios`。
- [共享入口](vars/unityCompatibility.groovy)执行源码检出和构建阶段。[iOS 打包逻辑](vars/compatibilityIos.groovy)从项目配置读取打包模式和 IPA 文件名。
- 构建节点需要 Git、对应版本的 Unity 和平台支持模块。Android 使用 Jenkins 的 Gradle 工具及 JDK 17，iOS 使用 Xcode、CocoaPods 和本机签名配置。
- 本机镜像位于 `~/.jenkins/pipeline-git/JenkinsBuild.git`。更新共享库时，先提交库代码，再把 Jenkinsfile 的 `@Library` 固定到已验证的完整提交号，最后单独提交入口。

`Unity Build` 试点已经退役。作业和原试点文件的恢复快照见[维护记录](docs/compatibility-acceptance.md#测试作业切换到-scm)。
