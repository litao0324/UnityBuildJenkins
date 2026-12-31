# Unity 可插拔构建管线

**共享库维护构建顺序，项目选择已有策略，并通过 Unity 回调实现自己的导出逻辑。** 例如，接入新游戏时可以复用 Android 打包流程，只在项目 YAML 里关闭 NAS。要增加一个全新的上传渠道，则需要在共享库中实现它。

下图描述[仓库入口](../pipelines/)固定的 `unity-ci@1853adf`。Unity 侧以接入 `UnityBuildExporter v0.1.0` 的项目为例。图中箭头表示模块间的调用和数据流，具体作业的部署版本见 [README](../README.md#jenkins-作业与脚本路径)。

[查看高清架构图](pluggable-pipeline.png) · [Profile 管线设计](profile-pipeline.md) · [策略解析图](profile-pipeline.png)

![项目与策略配置汇入 Jenkins 共享库，经 Unity 导出后按平台打包，再按正式、跳过或模拟模式处理交付](pluggable-pipeline.png)

## 哪些地方可以替换

| 改动 | 修改位置 | 保持不变的约定 |
| --- | --- | --- |
| 接入游戏或切换源码仓库 | [项目 YAML](../resources/unityci/compatibility/jobs/) 与 [Jenkinsfile](../pipelines/) | `job` 选择项目和平台，正式作业全名必须匹配配置 |
| 组合已有交付能力 | [profiles.yml](../resources/unityci/compatibility/profiles.yml) 和项目的 `delivery`、`notification` | 先取项目默认策略，再按渠道覆盖，最后应用隔离限制 |
| 改版本设置、资源构建或导出前准备 | 游戏项目的 `unity.method` 入口及其传给 UPM 的回调 | UPM 按顺序调用 `applySettings`、切换平台、调用 `buildAssetBundles` 和可选的 `preparePlayer`，再导出工程 |
| 切换 iOS 打包引擎 | [ios.yml](../resources/unityci/compatibility/ios.yml) 与 [compatibilityIos](../vars/compatibilityIos.groovy) | 默认 `legacy + project` 调用项目脚本。`shared` 复用一次 Xcode 归档。两者都生成 Ad Hoc 包，策略允许且勾选 `BUILD_APPSTORE` 才会额外生成 App Store 包 |
| 新增平台或全新渠道 | [配置校验](../vars/compatibilityProfile.groovy)、[共享编排](../vars/unityCompatibility.groovy)、[交付实现](../vars/compatibilityDelivery.groovy) 和[回归用例](../tests/acceptance/checkPipeline.groovy) | 平台分支和允许的渠道由代码显式定义。YAML 不能挂载任意脚本或重排阶段 |

## 模块之间传什么

1. **构建配置与运行状态。** `compatibilityProfile` 合并项目和策略，生成 `spec`。`unityCompatibility` 用 `build` 记录本次检出的提交、实际版本、环境、输出目录和交付结果。分支只决定检出的源码。
2. **Unity 导出结果。** Jenkins 通过 `-executeMethod` 启动项目入口。启用 `unity.metadata: manifest` 时，Jenkins 为每次导出分配独立路径和 ID，校验 `unity-export.json` 的 ID、平台、目录、版本和环境。清单缺失或无效立即失败。未启用时从导出工程和 `Env.txt` 读取信息。
3. **原生包与交付。** [Android](../vars/compatibilityAndroid.groovy) 用 Gradle 生成 AAB 和 APK，FileTool 可分发两者，NAS 只接收 APK。[iOS](../vars/compatibilityIos.groovy) 用 FileTool 分发 Ad Hoc 包，TestFlight 只接收已生成的 App Store 包。各平台在自己的流程中调用交付模块，最后由共享入口汇总变更并按配置通知。

## Profile 如何控制交付

共享库先读取项目默认的正式 Profile，再叠加项目对渠道和通知的覆盖。独立测试作业选择隔离 Profile 时，`skip` 关闭所有交付，`record` 则模拟合并后仍启用的步骤。详见 [Profile 管线设计](profile-pipeline.md)，其中列出了八个 Profile 的默认行为、作业限制和 iOS 打包条件。

### 同一份 HexaSort Android 配置，三种运行方式

[项目配置](../resources/unityci/compatibility/jobs/hexasort-android.yml)继承 `android-internal` 的 FileTool、NAS 和通知，并启用 Firebase 符号路径配置。下表列出三种入口的预期行为。仓库里的 [HexaSort Android Jenkinsfile](../pipelines/hexasort-android.Jenkinsfile) 选用第二行。

| 作业与 profile | 模式 | 交付行为（三种模式都归档 APK 和 AAB） |
| --- | --- | --- |
| 正式作业 · `android-internal` | `live` | FileTool 分发两种包，更新 Firebase 符号路径，上传 APK 到 NAS，发送通知 |
| 独立测试作业 · `android-test` | `skip` | 跳过上述交付步骤和通知 |
| 独立测试作业 · `android-delivery-test` | `record` | 模拟启用的步骤，留下 `delivery-calls.json`、`firebase-symbols.json` 和模拟 NAS 结果，不对外发送 |

正式作业只能用项目默认策略。独立测试作业使用同平台的隔离策略和 `@isolated` 工作区，强制归档，不能扩大 App Store 打包权限。隔离构建成功后，`build-manifest.json` 记录实际使用的策略、提交和产物版本，便于复核。

对比 [ArrowOut Android](../resources/unityci/compatibility/jobs/arrowout-android.yml)，它沿用相同的正式策略，但在项目 YAML 中关闭了 NAS。因此，交付验收也会跳过 NAS，无需为 ArrowOut 复制整条管线。

更多示例见[隔离验收手册](compatibility-acceptance.md)。在仓库根目录运行 [tests/acceptance/run.sh](../tests/acceptance/run.sh) 可离线验证策略组合、作业限制及模拟交付。
