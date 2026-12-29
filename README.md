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
- 同一个项目作业可由 Jenkinsfile 选择管线。省略 `profile` 时执行项目 YAML 的默认 profile，显式选 `android-test` 或 `ios-test` 时在独立的 `@isolated` 工作区打包归档，并跳过外部分发、通知及 iOS 符号上传。iOS 测试仍可用 `BUILD_APPSTORE` 选择是否归档 App Store IPA。
- 测试工作区复用已有 `Library`。工作区缺少缓存时依次尝试 `~/.jenkins/unity-ci-cache/<项目>/<Unity版本>-<平台>/Library` 和 Unity 自行导入。平台目录后缀为 `android` 或 `ios`。
- 同步脚本按项目 YAML 的 `job` 查找 Jenkins 作业，默认读取 `jobs/` 下所有项目 YAML。可用 `targets` 选择部分项目。安装入口时以指定 SCM 分支上的 Jenkinsfile 选择 profile。
- 需要记录交付调用时，可以在验收分支的 Jenkinsfile 选用 `android-delivery-test` 或 `ios-delivery-test`，在隔离工作区归档测试替身的调用参数。
- [共享入口](vars/unityCompatibility.groovy)执行源码检出和构建阶段。[iOS 打包逻辑](vars/compatibilityIos.groovy)从项目配置读取打包模式和 IPA 文件名。
- 构建节点需要 Git、对应版本的 Unity 和平台支持模块。Android 使用 Jenkins 的 Gradle 工具及 JDK 17，iOS 使用 Xcode、CocoaPods 和本机签名配置。
- 本机镜像位于 `~/.jenkins/pipeline-git/JenkinsBuild.git`。修改测试入口后，更新镜像的 `jenkins-compatibility-test`，并将 Jenkinsfile 中引用的新共享库标签一并发布。

`Unity Build` 试点已经退役。作业和原试点文件的恢复快照见[维护记录](docs/compatibility-acceptance.md#测试作业切换到-scm)。
