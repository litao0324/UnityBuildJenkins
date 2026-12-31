# iOS 通用打包管线改造计划书

**状态**　方案草案，尚未实施 · **日期**　2026-12-31 · **首批项目**　Traffic、ArrowOut、HexaSort

将 Xcode 归档、IPA 导出、签名预检和导出配置生成集中到 UnityBuildJenkins。先让三个项目共用一套打包脚本，再迁移签名配置。双包构建的目标是执行一次 Archive，从同一份 `.xcarchive` 导出 Ad Hoc 和 App Store 两个 IPA。

本计划延续[通用管线实施计划](jenkins-build-plan.md)和[隔离验收手册](compatibility-acceptance.md)。下文的新文件、配置键和验收项均为拟议改动。

## 一、目标和范围

- [ ] 将 Xcode Archive 和 IPA 导出统一到 iOS 专用脚本 `build-ios.sh`，支持 `AdHoc`、`AppStore`、`Both` 三种模式。
- [ ] 按项目生成签名导出配置，预检主应用和扩展的证书及描述文件。
- [ ] 统一版本号写入、构建日志、错误处理、产物校验和 DerivedData 缓存管理。
- [ ] 保持 Jenkins 作业名称、表单、默认值、权限、触发方式、构建编号、历史和正式交付行为。
- [ ] 逐步解除 Jenkins 对游戏工程中 `AutoBuild.sh`、`AdHoc.plist`、`AppStore.plist` 的依赖。

UnityBuildUPM 继续负责 Unity 工程导出。游戏项目保留必要的 Xcode 工程定制，包括主应用和扩展的签名设置。构建机继续管理私钥、证书和描述文件。Traffic 沿用 `manifest` 模式，其他项目保留原有元数据读取策略。

**Android 保持现状。** [compatibilityAndroid.groovy](../vars/compatibilityAndroid.groovy) 已直接调用 Gradle 的 `bundleRelease` 和 `assembleRelease`。本次不增加 Android 脚本，不调整 APK、AAB、Firebase 或 NAS 流程。

## 二、改造前后对比

| 环节 | 当前实现 | 目标实现 |
| --- | --- | --- |
| Xcode Archive | 各项目的 AutoBuild.sh | Jenkins 共享库内的 build-ios.sh |
| IPA 导出 | 各项目分别维护导出命令 | 统一参数和导出逻辑，双包复用同一份归档 |
| 签名导出配置 | 游戏仓库的两份 plist | 公共默认值加项目 YAML 覆盖，动态生成 plist |
| 编译缓存 | 各项目自行处理 | 作业独立缓存，支持失效和清理 |
| 产物目录 | 项目自定义桌面路径 | 按构建编号隔离，兼容原有交付路径和包名 |
| Pod Install、TestFlight、FileTool、企微通知 | 现有通用管线 | 保持现有行为 |

| 项目 | 当前双包实现 | 迁移时要保留的差异 |
| --- | --- | --- |
| [Traffic](../resources/unityci/compatibility/jobs/traffic-ios.yml) | 两次调用项目脚本，分别归档和导出 | TrafficParking.ipa、Traffic 分发前缀、主应用与 Push 扩展签名、上传工具 |
| [ArrowOut](../resources/unityci/compatibility/jobs/arrowout-ios.yml) | 一次归档，两次导出 | ArrowCrush.ipa、缓存复用、版本管理与 Swift 符号选项 |
| [HexaSort](../resources/unityci/compatibility/jobs/hexasort-ios.yml) | 两次调用项目脚本，分别归档和导出 | DreamHex.ipa、HexaSort 分发前缀、原有签名和上传工具 |

三个项目都使用 `proj.ios`、`Unity-iPhone.xcworkspace` 和 `Unity-iPhone` scheme。Traffic 与 HexaSort 每次运行旧脚本都会调用 `xcodebuild clean`。ArrowOut 已支持一次归档导出双包，可作为实现参考。实际节省时间以相同源码、相同工具链下的测量为准。

## 三、文件修改清单

以下路径相对于 UnityBuildJenkins 仓库根目录。新增脚本随共享库版本发布，通过 `libraryResource` 加载。

| 文件 | 计划改动 |
| --- | --- |
| [vars/compatibilityIos.groovy](../vars/compatibilityIos.groovy) | 选择旧版或共享脚本，传入路径、版本和模式，收集并校验本次产物 |
| [vars/compatibilityProfile.groovy](../vars/compatibilityProfile.groovy) | 校验模式、导出配置来源、签名目标及 profile 组合，兼容旧 YAML |
| [vars/unityCompatibility.groovy](../vars/unityCompatibility.groovy) | 接入预检、归档及导出阶段，保持交付顺序和隔离保护 |
| [resources/unityci/compatibility/ios.yml](../resources/unityci/compatibility/ios.yml) | 定义公共构建参数、导出选项及迁移开关默认值 |
| `resources/unityci/compatibility/jobs/{traffic,arrowout,hexasort}-ios.yml` | 按项目配置签名目标、导出差异和迁移开关 |
| `resources/unityci/ios/build-ios.sh` | 新增通用归档、导出、缓存管理、错误处理和耗时记录 |
| `resources/unityci/ios/generate-export-options.py` | 新增基于 Python 标准库 plistlib 的导出配置生成器 |
| `resources/unityci/ios/verify-signing.py` | 新增只读签名预检，检查构建机材料及工程目标 |
| `tests/ios/` | 新增 test-build.sh、test-export-options.py、test-signing.py |
| [tests/acceptance/checkPipeline.groovy](../tests/acceptance/checkPipeline.groovy) | 补充模式选择、兼容回退、交付顺序和隔离回归测试 |

## 四、打包与交付

### 4.1 执行流程

1. 读取项目配置和构建参数，检出指定分支，确定本次打包模式和签名需求。
2. 预检构建机签名环境。导出 Unity 工程，按项目设置读取并校验元数据，执行 Pod Install，核对 Xcode 工程各目标的实际签名设置。
3. 读取项目 plist 或由 YAML 生成本次所需的导出配置。写入版本号和构建号，检查主应用及扩展的版本一致性。
4. 调用一次 `xcodebuild archive`。按模式对同一份归档调用一次或两次 `xcodebuild -exportArchive`。
5. 验证所有预期 IPA 的来源、名称、版本和签名。关键步骤失败立即终止，禁止使用历史产物补齐。
6. 正式构建按 profile 执行交付。隔离构建只归档日志和产物，继续禁用真实分发、通知及符号上传。

### 4.2 打包模式

| 模式 | Jenkins 入口 | Archive | Ad Hoc 导出 | App Store 导出 |
| --- | --- | ---: | ---: | ---: |
| `AdHoc` | `BUILD_APPSTORE=false` | 1 | 1 | 0 |
| `Both` | `ios-release` 且 `BUILD_APPSTORE=true` | 1 | 1 | 1 |
| `AppStore` | 仅脚本级测试，暂不开放正式入口 | 1 | 0 | 1 |

`ios-adhoc` 始终只生成 Ad Hoc。现有正式交付依赖 Ad Hoc IPA，未来如需单独交付 App Store 包，需另行适配包校验、通知和分发条件。

拟议脚本接口如下，所有路径由 Jenkins 明确传入。

```bash
./build-ios.sh \
  --project-path "$PROJECT_PATH" \
  --output-path "$OUTPUT_PATH" \
  --export-options-dir "$EXPORT_OPTIONS_DIR" \
  --derived-data-path "$DERIVED_DATA_PATH" \
  --version "$VERSION_NAME" \
  --build-number "$VERSION_CODE" \
  --mode Both
```

### 4.3 正式交付行为

| 步骤 | AdHoc | Both |
| --- | --- | --- |
| 产物校验 | 校验 Ad Hoc | 两个 IPA 都通过后才交付 |
| TestFlight | 跳过 | 调用项目现有工具上传 App Store IPA |
| 内部分发 | 将 Ad Hoc 重命名后交给 FileTool | TestFlight 上传命令成功后再分发 Ad Hoc |
| 企微通知 | 一条通知，说明只构建 Ad Hoc | 一条通知，包含 Ad Hoc 下载信息及上传状态 |
| Jenkins 归档 | 遵循原 profile | 遵循原 profile |

保持串行失败处理。TestFlight 上传失败时停止后续分发和通知。上传命令成功仅表示提交成功，Apple 处理结果需独立确认。如发生部分交付，重试前先核对外部结果，防止重复上传或重复通知。

## 五、签名配置和预检

### 5.1 公共默认值与项目覆盖

以下为拟议 YAML 结构。迁移时逐项对照原始 plist，保留显式布尔值和字段缺省之间的差异。公共默认值须经三个项目验证后再启用。

```yaml
build:
  workspace: Unity-iPhone.xcworkspace
  scheme: Unity-iPhone
  configuration: Release
  destination: generic/platform=iOS

export:
  signingStyle: manual
  signingCertificate: Apple Distribution
  destination: export
  manageAppVersionAndBuildNumber: false
  stripSwiftSymbols: false
  uploadSymbols: false
  methods:
    AdHoc: release-testing
    AppStore: app-store-connect
```

Traffic 目标配置示例。描述文件名称取自原项目，实际可用性以构建机预检结果为准。

```yaml
ios:
  buildEngine: shared
  exportOptionsSource: generated
  ipaBaseName: TrafficParking
  adHocPrefix: Traffic
  signing:
    teamId: V32C7LV3U3
    targets:
      - bundleId: traffic.parking.jam.escape.car3d.games.ios
        profiles:
          AdHoc: Traffic 3D Parking_ADHoc
          AppStore: Traffic 3D Parking_Appstore
      - bundleId: traffic.parking.jam.escape.car3d.games.ios.push
        profiles:
          AdHoc: Traffic 3D Parking_Push_ADHoc
          AppStore: Traffic 3D Parking_Push_Appstore
```

支持按项目和导出方式覆盖选项。特别核对 ArrowOut 的 `stripSwiftSymbols`、App Store 的 `manageAppVersionAndBuildNumber` 以及 Ad Hoc 的 `thinning`。不向 YAML 写入私钥、密码或证书文件内容。

### 5.2 预检规则

| 检查项 | 处理规则 |
| --- | --- |
| 归档与导出所需的描述文件 | 缺失、过期或无法确定正确版本时终止，并提示对应目标与用途 |
| Team ID、Bundle ID、签名证书、Entitlements | 与主应用或任一扩展不匹配时终止 |
| 密钥串中的签名身份 | 证书无效、缺少匹配私钥或描述文件未包含该证书时终止 |
| 归档阶段的工程设置 | 核对 Release 配置的实际签名需求，即使只导出 Ad Hoc 也检查归档所需的 App Store 描述文件 |
| 即将过期 | 建议提前 30 天在日志中警告，阈值可配置 |

生成导出 plist 只影响 Export 阶段。若 Archive 所需的工程签名设置或描述文件有误，应单独处理并重新预检。预检工具只输出诊断信息，不修改钥匙串、开发者账号或工程签名配置。

## 六、工作区和缓存

拟使用 Jenkins 分配的独立工作区。迁移期间保留正式交付所依赖的文件名和路径，由适配层处理新旧路径。

```text
${WORKSPACE}/
├── <游戏工程>/
├── .xcode-derived-data/
└── compatibility-output/
    └── ${BUILD_NUMBER}/
        ├── Archive/
        ├── AdHoc/
        ├── AppStore/
        ├── export-options/
        └── logs/
```

- 正式与隔离工作区分别维护缓存。每次打包使用独立产物目录，重试前检查或隔离上一次尝试的文件。
- 先保留各项目现有清理策略。验证冷构建、热构建及缓存失效后，再启用共享的缓存复用策略。
- Xcode 版本或关键构建配置变化时重建对应缓存。提供显式清理能力，仅清理本作业管理的目录。
- 新脚本直接接受输出路径。旧脚本的路径替换逻辑保留到旧实现退役，避免影响隔离验收。
- 项目切换完成后，逐步移除旧版专用的 `outputAssignment`、`stages` 等字段，由 profile 和构建参数决定打包模式。

## 七、分阶段实施和验收

各阶段独立提交。进入下一阶段前记录共享库提交、源码提交、Unity 与 Xcode 版本、作业编号及验收结果。

| 阶段 | 工作内容 | 通过条件 |
| --- | --- | --- |
| 1. 兼容基线 | 收集三个项目脚本及六份导出 plist，记录签名、包名、路径、耗时和交付参数 | 具备可复现的旧版对照结果，签名阻塞项已明确 |
| 2. 统一 Archive 和 Export | 新增共享脚本，保留项目 plist，按项目启用 | 三个项目可生成预期 IPA，双包仅归档一次 |
| 3. 统一签名配置 | 实现生成器和预检，逐份比较新旧 plist 的解析结果 | 六份配置差异已解释，Ad Hoc 真机安装及签名校验通过 |
| 4. 缓存优化 | 对比冷、热构建，切换工具链并测试缓存失效 | 产物正确、无跨作业污染，形成各阶段耗时对照 |
| 5. 正式切换 | 固定已验收版本，按项目逐个迁移，保留回退入口 | 经授权的真实交付符合原有行为，表单、通知和链接核对通过 |
| 6. 历史清理 | 调查本地打包、其他 CI 和旧分支依赖，更新文档 | 确认无依赖且回滚方案可用后，再单独移除旧逻辑和冗余文件 |

建议先完成第 1 至 3 阶段。性能优化、正式交付和游戏仓库清理分别验收，避免将多类变更一次上线。

## 八、测试矩阵

先在隔离环境完成 9 组打包场景。单独的 App Store 模式通过脚本级测试入口执行。所有结果初始均为待验收。

| 项目 | AdHoc | AppStore | Both |
| --- | --- | --- | --- |
| Traffic | 待验收 | 待验收 | 待验收 |
| ArrowOut | 待验收 | 待验收 | 待验收 |
| HexaSort | 待验收 | 待验收 | 待验收 |

### 每组必查

- [ ] 归档次数、导出次数、IPA 数量及文件名符合模式约定。双包来自同一份归档。
- [ ] 主应用和扩展的 Bundle ID、版本号、构建号与预期一致。
- [ ] 验证签名、描述文件、证书和 Entitlements。Ad Hoc 在已登记设备上验证安装与启动。
- [ ] 保留导出日志及阶段耗时。检查项目原有符号处理、包名和输出约定。
- [ ] 隔离构建未触发 TestFlight、FileTool、企微通知或外部符号上传。

### 失败与回归测试

- [ ] 缺失或过期的主应用及 Push 描述文件、错误团队、证书不匹配、无法访问私钥。
- [ ] 配置缺少目标、非法模式、清单损坏、归档失败、第二个 IPA 导出失败、旧包残留。
- [ ] 通过交付替身测试 TestFlight 和 FileTool 失败，核对后续步骤是否按约定停止。
- [ ] 复测旧项目配置、现有隔离入口及 Android 回归用例。确认未启用新配置的作业行为保持一致。

## 九、迁移开关与回滚

迁移期在项目 YAML 的 `ios` 下引入两个独立开关。未填写时默认采用旧实现。

| buildEngine | exportOptionsSource | 用途 |
| --- | --- | --- |
| `legacy` | `project` | 原游戏脚本和原项目 plist，作为基线与回退路径 |
| `shared` | `project` | 先验证通用脚本，沿用原签名导出配置 |
| `shared` | `generated` | 通用脚本与动态导出配置均已启用 |
| `legacy` | `generated` | 不支持，配置校验时拒绝 |

1. 切换前保存作业配置、流水线入口和共享库固定版本，记录对应的游戏源码提交及可用签名环境。
2. 若生成的配置有问题，先退回 `shared + project`。若归档或导出异常，退回 `legacy + project`。通过已验证的 Git 版本切换，保持 Jenkinsfile 和共享库引用配套。
3. 若签名材料过期或缺失，先修复签名环境。回退打包代码无法恢复已过期的描述文件。
4. 隔离验证回退版本的打包、签名及产物。核对已发生的外部交付后，按授权范围恢复正式构建。
5. 回滚窗口结束前保留游戏仓库里的 `AutoBuild.sh`、`AdHoc.plist`、`AppStore.plist`。移除前确认本地开发及其他流水线不再依赖这些文件，并保留可恢复的源码版本。
