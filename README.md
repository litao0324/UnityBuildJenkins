# Jenkins Unity 移动端构建

此仓库维护 Jenkins 的 `unity-ci` 共享库、ArrowOut 与 HexaSort 的兼容构建入口和参数配置。实施范围与测试记录见[构建计划](docs/jenkins-build-plan.md)和[隔离验收手册](docs/compatibility-acceptance.md)。

## Jenkins 测试入口

四个按项目及平台划分的测试作业通过 **Pipeline script from SCM** 读取本机 Git 镜像 `git://127.0.0.1:9419/JenkinsBuild.git` 的 `jenkins-compatibility-test` 分支。启用了轻量检出。Jenkinsfile 固定共享库版本并声明本机构建缓存，构建表单的分支下拉查询各自的游戏源码仓库。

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
- 现有 `_Test` 作业在 Jenkinsfile 中直接选择 `android-test` 或 `ios-test`，并读取原有项目 YAML。该 profile 启用隔离打包和归档，关闭外部交付与通知。iOS 保留 `BUILD_APPSTORE`，并在测试 Xcode 工程里跳过符号上传。Unity 缓存路径由项目 YAML 的 `testLibrarySeed` 提供。
- 在项目 YAML 的 `testJobFullName` 填写测试作业的 Jenkins 全名，例如 `ArrowOut_Test` 或 `QA/ArrowOut`。同步脚本用它定位作业，共享库用它校验隔离 profile 的 `JOB_NAME`。
- 需要记录交付调用时，可以在验收分支的 Jenkinsfile 选用 `android-delivery-test` 或 `ios-delivery-test`，在隔离工作区归档测试替身的调用参数。
- [共享入口](vars/unityCompatibility.groovy)执行源码检出和构建阶段。[iOS 打包逻辑](vars/compatibilityIos.groovy)从项目配置读取打包模式和 IPA 文件名。
- 构建节点需要 Git、对应版本的 Unity 和平台支持模块。Android 使用 Jenkins 的 Gradle 工具及 JDK 17，iOS 使用 Xcode、CocoaPods 和本机签名配置。
- 本机镜像位于 `~/.jenkins/pipeline-git/JenkinsBuild.git`。修改测试入口后，更新镜像的 `jenkins-compatibility-test`，并将 Jenkinsfile 中引用的新共享库标签一并发布。

`Unity Build` 试点已经退役。作业和原试点文件的恢复快照见[维护记录](docs/compatibility-acceptance.md#测试作业切换到-scm)。
