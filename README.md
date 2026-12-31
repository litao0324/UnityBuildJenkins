# UnityBuildJenkins

Jenkins Unity 移动端构建工程。此仓库维护 Jenkins 的 `unity-ci` 共享库、ArrowOut 与 HexaSort 的兼容构建入口和参数配置。实施范围与测试记录见[构建计划](docs/jenkins-build-plan.md)和[隔离验收手册](docs/compatibility-acceptance.md)。

## 目录结构

| 目录 | 用途 |
| --- | --- |
| `pipelines/compatibility/` | ArrowOut 和 HexaSort 各自的 Android、iOS 测试入口 |
| `vars/` | 共享构建入口、profile 解析、Android 打包、iOS 打包和交付逻辑 |
| `resources/unityci/compatibility/` | 项目 YAML、共用参数、profile 和 iOS 符号上传隔离脚本 |
| `jenkins/compatibility/` | 将项目配置同步至 Jenkins 作业的 Groovy 脚本 |
| `docs/` | 实施计划、验收记录和回滚步骤 |
| `.cache/` | 本机验收产物、候选 Git 工作树和作业配置备份，由 Git 忽略 |

游戏工程由各作业从对应的源码仓库检出。Jenkins 本机数据在 `~/.jenkins/`，其中 `jobs/` 存放作业配置和构建历史，`workspace/` 存放源码检出与中间产物，`unity-ci-cache/` 存放 Unity 导入缓存，`tools/` 存放工具链和交付脚本，`pipeline-git/` 存放共享库和流水线入口的 Git 镜像。

退役工作区归档在 `~/.jenkins/workspace-archive/` 下。按日期查阅其中的 `README.md` 即可核对归档原因、原路径和恢复方式。

## Jenkins 测试入口

四个按项目及平台划分的测试作业通过 **Pipeline script from SCM** 读取本机 Git 镜像 `git://127.0.0.1:9419/JenkinsBuild.git` 的 `main` 分支。四个入口均启用轻量检出，Jenkinsfile 固定共享库版本并选择测试 profile。共享库按项目、Unity 版本和平台查找本机构建缓存，表单的分支下拉查询各自的游戏源码仓库。

| 作业 | Script Path |
| --- | --- |
| `ArrowOut_Test` | [pipelines/compatibility/arrowout-android.Jenkinsfile](pipelines/compatibility/arrowout-android.Jenkinsfile) |
| `ArrowOut_iOS_Test` | [pipelines/compatibility/arrowout-ios.Jenkinsfile](pipelines/compatibility/arrowout-ios.Jenkinsfile) |
| `HexaSort_Test` | [pipelines/compatibility/hexasort-android.Jenkinsfile](pipelines/compatibility/hexasort-android.Jenkinsfile) |
| `HexaSort_iOS_Test` | [pipelines/compatibility/hexasort-ios.Jenkinsfile](pipelines/compatibility/hexasort-ios.Jenkinsfile) |

[同步脚本](jenkins/compatibility/sync-jobs.groovy)生成作业表单、登记游戏源码 SCM 并安装 SCM 入口。两个 iOS 测试作业在安装 Pods 后调用共享库，跳过测试工程中的符号上传。

## 维护构建配置

- [作业和参数配置](resources/unityci/compatibility/)声明游戏仓库、凭据 ID、默认分支、Unity 版本和项目交付信息。iOS 共用默认值在 [ios.yml](resources/unityci/compatibility/ios.yml)。
- [profiles.yml](resources/unityci/compatibility/profiles.yml) 定义组合。作业 YAML 的 `profile` 选择组合，`delivery` 可按渠道覆盖配置。表单参数仍通过 `parameters.order` 和 `parameters.overrides` 配置。
- `android-build-only` 归档 APK 和 AAB。`android-internal` 另启用 FileTool、NAS 和通知，ArrowOut 关闭 NAS，HexaSort 启用 Firebase 符号配置。`ios-adhoc` 构建和分发 Ad Hoc。`ios-release` 还可通过 `BUILD_APPSTORE` 构建 App Store IPA 并调用 TestFlight。
- 同一个项目作业可由 Jenkinsfile 选择管线。省略 `profile` 时执行项目 YAML 的默认 profile，显式选 `android-test` 或 `ios-test` 时在独立的 `@isolated` 工作区打包归档，并跳过外部分发、通知及 iOS 符号上传。iOS 测试仍可用 `BUILD_APPSTORE` 选择是否归档 App Store IPA。
- 四个隔离测试入口使用 `unity-ci@v0.6.0-test.14`。在 `_Test` 作业选择 `origin/JenkinsBuild_Test` 时，作业 YAML 的 `unity.manifestTestBranch` 启用导出清单。每次 Unity 导出使用独立目录和 ID。共享库只接受单个完整的 JSON 对象，拒绝重复字段、尾随逗号和多余内容，校验通过后才进入 Gradle 或 iOS 打包。默认分支仍用原方式读取版本和环境。正式作业切换时可单独配置 `unity.metadata: manifest`。
- 测试工作区复用已有 `Library`。工作区缺少缓存时依次尝试 `~/.jenkins/unity-ci-cache/<项目>/<Unity版本>-<平台>/Library` 和 Unity 自行导入。平台目录后缀为 `android` 或 `ios`。
- 同步脚本按项目 YAML 的 `job` 查找 Jenkins 作业，默认读取 `jobs/` 下所有项目 YAML。可用 `targets` 选择部分项目。安装入口时以指定 SCM 分支上的 Jenkinsfile 选择 profile。
- 需要记录交付调用时，可以在验收分支的 Jenkinsfile 选用 `android-delivery-test` 或 `ios-delivery-test`，在隔离工作区归档测试替身的调用参数。
- [共享入口](vars/unityCompatibility.groovy)执行源码检出和构建阶段。[iOS 打包逻辑](vars/compatibilityIos.groovy)从项目配置读取打包模式和 IPA 文件名。
- 构建节点需要 Git、对应版本的 Unity 和平台支持模块。Android 使用 Jenkins 的 Gradle 工具及 JDK 17，iOS 使用 Xcode、CocoaPods 和本机签名配置。
- 本机镜像位于 `~/.jenkins/pipeline-git/JenkinsBuild.git`。修改测试入口后，更新镜像的 `main`，并将 Jenkinsfile 中引用的新共享库标签一并发布。

`Unity Build` 试点已经退役。作业和原试点文件的恢复快照见[维护记录](docs/compatibility-acceptance.md#测试作业切换到-scm)。
