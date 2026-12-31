# Profile 管线设计

**`job` 选择要构建的项目和平台，`profile` 决定本次如何运行和交付。** 正式作业使用项目指定的默认策略。独立测试作业复用同一套构建代码和项目配置，可以只验包，也可以检查正式交付会调用哪些工具。

[查看高清策略解析图](profile-pipeline.png) · [返回可插拔管线总览](pluggable-pipeline.md) · [查看全部策略定义](../resources/unityci/compatibility/profiles.yml)

![Jenkinsfile 选择项目，共享库合并项目默认策略和渠道覆盖，校验作业身份后分别执行 live、skip 或 record](profile-pipeline.png)

## 如何选择 Profile

下表列出 [profiles.yml](../resources/unityci/compatibility/profiles.yml) 的默认行为。项目可以逐项覆盖正式策略的渠道和通知。表中“归档”指把安装包保存到 Jenkins，与 Xcode 生成的归档文件是两个独立步骤。

| Profile | 执行与交付 | 安装包归档 | 默认行为 |
| --- | --- | --- | --- |
| `android-build-only` | `standard / live` | 是 | 构建 AAB 和 APK，默认不分发、不通知 |
| `android-internal` | `standard / live` | 是 | FileTool 分发两种包，NAS 上传 APK，发送通知。NAS 上传失败默认标记为 `UNSTABLE` 并继续 |
| `ios-adhoc` | `standard / live` | 否 | 只生成 Ad Hoc IPA，通过 FileTool 分发并通知 |
| `ios-release` | `standard / live` | 否 | 分发 Ad Hoc IPA 并通知。勾选 `BUILD_APPSTORE` 时额外生成 App Store IPA，交给 TestFlight |
| `android-test` | `isolated / skip` | 是 | 构建 AAB 和 APK，关闭交付和通知 |
| `ios-test` | `isolated / skip` | 是 | 按项目允许的范围生成 IPA，关闭交付和通知 |
| `android-delivery-test` | `isolated / record` | 是 | 模拟项目启用的 FileTool、Firebase 符号配置、NAS 和通知 |
| `ios-delivery-test` | `isolated / record` | 是 | 模拟项目启用的 FileTool 和通知，有 App Store 包且启用 TestFlight 时才记录上传 |

**正式策略由项目 YAML 选定。** 例如，默认采用 `ios-release` 的正式作业，单次只想生成 Ad Hoc 包时，取消勾选 `BUILD_APPSTORE` 即可。入口直接改传 `ios-adhoc` 会被拒绝，即使它也是 iOS 正式策略。

## 从配置到一次执行

1. **确定项目。** [共享入口](../vars/unityCompatibility.groovy) 将 `job` 交给 [compatibilityProfile.loadJob](../vars/compatibilityProfile.groovy)，读取 [项目 YAML](../resources/unityci/compatibility/jobs/)。文件名标识项目配置，文件中的 `job` 字段才是要与 Jenkins `JOB_NAME` 比较的正式作业全名。
2. **生成基础配置。** `resolve` 从 `profiles.yml` 读取项目的 `job.profile`，要求平台一致，且默认策略不能声明 `execution` 或 `deliveryMode`。每个渠道从关闭开始，先应用正式策略，再应用项目对该渠道的覆盖。`notification` 独立合并。此时执行方式为 `standard`，交付模式为 `live`。
3. **应用入口选择。** 省略 `profile` 或传入项目默认值时，保留基础配置。其他选择必须同平台，且同时满足 `execution: isolated`、`archive: true`、`deliveryMode: skip` 或 `record`。其中 `skip` 关闭全部渠道和通知，`record` 保留项目实际启用的步骤。
4. **校验作业与参数。** 正式入口只接受 `job` 和可选的 `profile`，作业全名必须匹配。隔离入口要求作业全名不同，可用 `revision` 固定源码、用 `metadata: 'manifest'` 要求导出清单，或在 iOS 上覆盖打包引擎和导出配置来源。入口不能直接传入 `execution` 或 `deliveryMode`。
5. **执行和留痕。** [交付模块](../vars/compatibilityDelivery.groovy) 在调用真实工具前检查非隔离状态和 `live` 模式。两种隔离策略都使用 `@isolated` 工作区，禁用真实分发、通知和 iOS 符号上传。成功后可从 `build-manifest.json` 核对实际的 `profile`、`execution`、`deliveryMode` 和源码提交。

**iOS 打包权限取交集。** 项目默认策略必须允许 App Store 打包，本次还必须勾选 `BUILD_APPSTORE`。隔离构建再额外检查测试策略的 `allowAppStore`。例如，默认采用 `ios-adhoc` 的项目即使选择 `ios-test` 并勾选该参数，也只生成 Ad Hoc 包。

## 三个项目如何复用同一个交付验收策略

以下调用用于独立测试作业。将 `job` 换成同平台的其他项目，即可复用交付验收逻辑。

```groovy
unityCompatibility(job: 'hexasort-android', profile: 'android-delivery-test')
```

三个项目默认都选择 `android-internal`。项目覆盖在模拟交付之前生效，因此下表中的差异不会被测试策略抹掉。

| 项目配置 | 项目对默认策略的覆盖 | 模拟 FileTool | 模拟 Firebase 配置 | 模拟 NAS | 模拟通知 |
| --- | --- | --- | --- | --- | --- |
| [HexaSort](../resources/unityci/compatibility/jobs/hexasort-android.yml) | 开启 Firebase 符号配置 | AAB、APK | 是 | APK | 是 |
| [Traffic](../resources/unityci/compatibility/jobs/traffic-android.yml) | 开启 Firebase 符号配置，关闭 NAS | AAB、APK | 是 | 无 | 是 |
| [ArrowOut](../resources/unityci/compatibility/jobs/arrowout-android.yml) | 关闭 NAS | AAB、APK | 否 | 无 | 是 |

验收时查看 `delivery-calls.json` 中的工具和参数。Firebase 的模拟配置单独写入 `firebase-symbols.json`，NAS 成功时另有 `nas-upload-result.json`。只有 `record` 且项目启用 NAS 时才能传入 `nasFailure: true`，用来验证失败后是终止还是继续。

## 如何扩展和验证

- **现有项目调整单个渠道**，修改项目 YAML 的 `delivery.<渠道>.enabled` 或 `notification.enabled`。例如，关闭某个项目的 NAS 不会影响其他项目。
- **多个项目复用新组合**，在 [profiles.yml](../resources/unityci/compatibility/profiles.yml) 定义同平台策略，再修改目标项目的默认 `profile` 并同步相应正式入口。已有渠道可直接组合，新增渠道需同步修改允许列表、编排、真实调用和模拟实现。
- **验证变更**，在仓库根目录运行 [tests/acceptance/run.sh](../tests/acceptance/run.sh)。[离线用例](../tests/acceptance/checkPipeline.groovy) 检查六组项目与平台的作业限制、两种隔离模式、渠道记录及 NAS 失败行为。实际独立作业的验收步骤见[隔离验收手册](compatibility-acceptance.md)。
