# iOS 通用打包管线改造计划书

**状态**　[基线已记录](ios-build-baseline.md)，[本机 Xcode 与离线管线验收通过](ios-build-acceptance.md)，尚未切换正式作业 · **日期**　2026-12-31 · **试点顺序**　ArrowOut → Traffic → HexaSort

将 Xcode 归档、IPA 导出、签名预检和导出配置生成集中到 UnityBuildJenkins。先让三个项目共用一套打包脚本，再迁移签名配置。双包构建的目标是执行一次 Archive，从同一份 `.xcarchive` 导出 Ad Hoc 和 App Store 两个 IPA。

本计划延续[通用管线实施计划](jenkins-build-plan.md)和[隔离验收手册](compatibility-acceptance.md)。本轮仅执行本机 Xcode 和离线管线验收，前后台环境独立取值。真机由项目方验收。暂停在线 Jenkins 作业、正式切换、真实交付、上传工具安装及历史清理。

## 一、目标和范围

- [x] 将 Xcode Archive 和 IPA 导出统一到 iOS 专用脚本 `build-ios.sh`，支持 `AdHoc`、`AppStore`、`Both` 三种模式。
- [x] 按项目生成签名导出配置，预检主应用和扩展的证书及描述文件。
- [x] 统一版本号写入、构建日志、错误处理、产物校验和 DerivedData 缓存管理。
- [ ] 保持 Jenkins 作业名称、表单、默认值、权限、触发方式、构建编号、历史和正式交付顺序。扩展版本、上传失败处理和环境显示的已知偏差须单独验收。
- [ ] 逐步解除 Jenkins 对游戏工程中 `AutoBuild.sh`、`AdHoc.plist`、`AppStore.plist` 的依赖。

Unity 侧继续负责选择版本和环境、导出工程。Traffic 沿用 UnityBuildUPM 和 `manifest` 模式，ArrowOut、HexaSort 保留现有项目导出入口及元数据读取策略。游戏项目保留必要的 Xcode 工程定制，包括主应用和扩展的签名设置。构建机继续管理私钥、证书和描述文件。

**Android 保持现状。** [compatibilityAndroid.groovy](../vars/compatibilityAndroid.groovy) 已直接调用 Gradle 的 `bundleRelease` 和 `assembleRelease`。本次不增加 Android 脚本，不调整 APK、AAB、Firebase 或 NAS 流程。

## 二、改造前后对比

| 环节 | 当前实现 | 目标实现 |
| --- | --- | --- |
| Xcode Archive | 各项目的 AutoBuild.sh | Jenkins 共享库内的 build-ios.sh |
| IPA 导出 | 各项目分别维护导出命令 | 统一参数和导出逻辑，双包复用同一份归档 |
| 签名导出配置 | 游戏仓库的两份 plist | 公共默认值加项目 YAML 覆盖，动态生成 plist |
| 编译缓存 | 各项目自行处理 | 作业独立缓存，支持失效和清理 |
| 产物目录 | 项目自定义桌面路径 | 按构建编号隔离，兼容原有交付路径和包名 |
| Pod Install、TestFlight、FileTool、企微通知 | 共享库或项目内联管线 | 保持顺序和参数约定，修复上传失败误报及环境显示偏差 |

| 项目 | 当前双包实现 | 迁移时要保留的差异 |
| --- | --- | --- |
| [Traffic](../resources/unityci/compatibility/jobs/traffic-ios.yml) | 两次调用项目脚本，分别归档和导出 | TrafficParking.ipa、Traffic 分发前缀、主应用与 Push 扩展签名、上传工具 |
| [ArrowOut](../resources/unityci/compatibility/jobs/arrowout-ios.yml) | 一次归档，两次导出 | ArrowCrush.ipa、缓存复用、版本管理与 Swift 符号选项 |
| [HexaSort](../resources/unityci/compatibility/jobs/hexasort-ios.yml) | 两次调用项目脚本，分别归档和导出 | DreamHex.ipa、HexaSort 分发前缀、原有签名和上传工具 |

三个项目都使用 `proj.ios`、`Unity-iPhone.xcworkspace` 和 `Unity-iPhone` scheme。Traffic 与 HexaSort 每次运行旧脚本都会调用 `xcodebuild clean`。ArrowOut 已支持一次归档导出双包，可作为实现参考。实际节省时间以相同源码、相同工具链下的测量为准。

### 现有产物与交付风险

2026-12-31 只读抽查了构建机上三个项目的六个历史 IPA。下表按“版本号（构建号）”记录实际值。两种包的主应用版本相同，六个包中有五个 Push 扩展与主应用不一致。

| 项目 | 主应用 | Ad Hoc 的 Push 扩展 | App Store 的 Push 扩展 |
| --- | --- | --- | --- |
| ArrowOut | 1.1.1（141） | 1.1.0（0） | 1.1.1（141） |
| Traffic | 1.6.3（15088） | 1.1.0（0） | 1.1.0（0） |
| HexaSort | 1.5.7（1735） | 1.1.0（0） | 1.1.0（0） |

旧脚本只更新主应用的 `Info.plist`。第二阶段应在归档前同步扩展，并分别检查归档与每个 IPA。自定义开关只决定版本和环境的来源，无论是否勾选，扩展都应与主应用一致。

另有两项交付风险。ArrowOut 和 HexaSort 的旧内联管线会误读环境值 `10`，两个上传工具也会掩盖上传失败。详见第 4.2、4.4 节。以上观察用于确定验收条件，不能替代固定源码和工具链后的基线复测。

## 三、文件修改清单

以下路径相对于 UnityBuildJenkins 仓库根目录。新增脚本随共享库版本发布，通过 `libraryResource` 加载。

| 文件 | 计划改动 |
| --- | --- |
| [vars/compatibilityIos.groovy](../vars/compatibilityIos.groovy) | 选择旧版或共享脚本，传入路径、版本和模式，收集并校验本次产物 |
| [vars/compatibilityProfile.groovy](../vars/compatibilityProfile.groovy) | 合并嵌套配置，校验模式、导出配置来源、签名目标及 profile 组合，兼容旧 YAML |
| [vars/unityCompatibility.groovy](../vars/unityCompatibility.groovy) | 核对 Unity 实际导出值，接入预检、归档及导出阶段，补齐失败日志归档，保持交付顺序和隔离保护 |
| [resources/unityci/compatibility/ios.yml](../resources/unityci/compatibility/ios.yml) | 定义公共构建参数、导出选项及迁移开关默认值 |
| `resources/unityci/compatibility/jobs/{traffic,arrowout,hexasort}-ios.yml` | 按项目配置签名目标、导出差异和迁移开关 |
| `resources/unityci/ios/build-ios.sh` | 同步主应用和扩展版本，统一归档、导出、产物校验、缓存管理、错误处理和耗时记录 |
| `resources/unityci/ios/generate-export-options.py` | 新增基于 Python 标准库 plistlib 的导出配置生成器 |
| `resources/unityci/ios/verify-signing.py` | 新增只读签名预检，检查构建机材料及工程目标 |
| `tests/ios/` | 新增 test-build.sh、test-export-options.py、test-signing.py |
| [tests/acceptance/checkPipeline.groovy](../tests/acceptance/checkPipeline.groovy) | 补充模式选择、兼容回退、交付顺序和隔离回归测试 |

**仓库外依赖。** 正式切换前单独核对构建机 `~/.jenkins/tools/` 下的三个上传工具及其调用方。ArrowOut、HexaSort 需要修复退出码传递，保留原路径、参数顺序和工具备份。工具版本及验证结果随切换记录保存。

## 四、打包与交付

### 4.1 执行流程

1. 读取项目配置和构建参数，检出指定分支，确定本次打包模式和签名需求。
2. 预检构建机签名环境。导出 Unity 工程，按第 4.2 节确定本次有效版本和环境，执行 Pod Install，核对 Xcode 工程各目标的实际签名设置。
3. 读取项目 plist 或由 YAML 生成本次所需的导出配置。将已核定的版本号和构建号同步到主应用及全部嵌入扩展。
4. 调用一次 `xcodebuild archive`。按模式对同一份归档调用一次或两次 `xcodebuild -exportArchive`。
5. 验证所有预期 IPA 的来源、名称、版本和签名。关键步骤失败立即终止，禁止使用历史产物补齐。
6. 正式构建按 profile 执行交付。隔离构建只归档日志和产物，继续禁用真实分发、通知及符号上传。

### 4.2 版本号、构建号与前后台环境

沿用 [Jenkins 表单](../resources/unityci/compatibility/parameters.yml)和[共享入口](../vars/unityCompatibility.groovy)的参数约定。`IS_CUSTOM_VERSION` 默认不勾选，Jenkins 将其作为 `-isCover` 传给 Unity。即使命令行同时传入了版本和环境参数，也由 Unity 根据开关决定是否应用。

| 本次构建的值 | 未勾选（默认） | 勾选 |
| --- | --- | --- |
| 应用版本号 `CFBundleShortVersionString` | 当前源码中 Unity 的 `PlayerSettings.bundleVersion` | Jenkins 的 `VERSION_NAME` |
| 前端环境 | Unity 工程保存的前端配置 | Jenkins 的 `ENV_NAME` |
| 后台环境 | Unity 工程保存的后台配置 | Jenkins 的 `NET_ENV_NAME` |
| iOS 构建号 `CFBundleVersion` | 本次 Jenkins `BUILD_ID` | 本次 Jenkins `BUILD_ID` |

1. **读取实际值。** Traffic 从本次 `unity-export.json` 读取版本、构建号和环境，校验导出标识及构建号。ArrowOut、HexaSort 从 `proj.ios/Info.plist` 读取版本，从 `Assets/Editor/Env.txt` 读取环境，并核对导出的构建号。三者均以本次 `BUILD_ID` 为预期构建号。
2. **检查覆盖结果。** 勾选时将导出值与本次请求逐项比对。未勾选时忽略表单中的版本和环境，导出前确认 Unity 版本设置、环境配置和 `Env.txt` 与本次检出的源码一致，防止沿用上次自定义构建的改动。元数据缺失、无效或与预期不符时，在归档前终止，禁止用表单默认值补齐。
3. **分别读取前后台。** `Env.txt` 第一位代表前端，第二位代表后台，`0` 为 Sandbox，`1` 为 Prod。旧版 ArrowOut、HexaSort 内联脚本按整数阈值判断，会把 `10` 显示为 Prod / Prod。共享管线应按位显示 Prod / Sandbox。当前 iOS 导出链路分别传入两项环境，表单中“前端正式时后台自动转正式”的说明与此不一致，迁移时保留 iOS 的独立传值行为并核对通知。
4. **同步并验证。** 共享脚本只接收核定后的版本号与构建号。按 Release 目标定位主应用与各扩展的版本来源，在本次导出的 Xcode 工程内同步两项值。检查 `.xcarchive` 和每个 IPA 内的 `.app`、`.appex`，任何版本偏差均阻断交付。包名、上传参数、分发及通知统一使用本次核定值。环境由 Unity 设置，Xcode 脚本不再改写。

### 4.3 打包模式

| 模式 | Jenkins 入口 | Archive | Ad Hoc 导出 | App Store 导出 |
| --- | --- | ---: | ---: | ---: |
| `AdHoc` | `BUILD_APPSTORE=false` | 1 | 1 | 0 |
| `Both` | `ios-release` 且 `BUILD_APPSTORE=true` | 1 | 1 | 1 |
| `AppStore` | 仅脚本级测试，暂不开放正式入口 | 1 | 0 | 1 |

`ios-adhoc` 始终只生成 Ad Hoc。现有正式交付依赖 Ad Hoc IPA，未来如需单独交付 App Store 包，需另行适配包校验、通知和分发条件。

隔离脚本接口如下，所有路径由 Jenkins 明确传入。

```bash
./build-ios.sh \
  --config "$IOS_CONFIG_JSON" \
  --isolated \
  --project-path "$PROJECT_PATH" \
  --output-path "$OUTPUT_PATH" \
  --export-options-dir "$EXPORT_OPTIONS_DIR" \
  --derived-data-path "$DERIVED_DATA_PATH" \
  --version "$RESOLVED_VERSION" \
  --build-number "$BUILD_ID" \
  --mode Both
```

### 4.4 正式交付行为

| 步骤 | AdHoc | Both |
| --- | --- | --- |
| 产物校验 | 校验 Ad Hoc | 两个 IPA 都通过后才交付 |
| TestFlight | 跳过 | 调用项目现有工具上传 App Store IPA |
| 内部分发 | 将 Ad Hoc 重命名后交给 FileTool | TestFlight 上传命令成功后再分发 Ad Hoc |
| 企微通知 | 一条通知，说明只构建 Ad Hoc | 一条通知，包含 Ad Hoc 下载信息及上传状态 |
| Jenkins 归档 | 遵循原 profile | 遵循原 profile |

保持串行失败处理。TestFlight 上传失败时停止后续分发和通知。上传命令成功仅表示提交成功，Apple 处理结果需独立确认。如发生部分交付，重试前先核对外部结果，防止重复上传或重复通知。

**切换前置条件。** 本地将上传命令替换为返回 `42` 的模拟命令后，ArrowOut 的 `UploadAppStoreTool.sh` 和 HexaSort 的 `UploadAppStoreToolLongWind.sh` 均打印失败但返回 `0`，Traffic 的 `UploadAppStoreToolOrangeOne.sh` 返回 `42`。两个异常脚本须保留上传命令退出码，并在输出诊断后原样返回。先用替身验证工具本身，再验证 Jenkins 收到非零退出码后构建失败、不标记上传成功、不调用 FileTool 或企微通知。未通过的项目不得正式切换。

## 五、签名配置和预检

### 5.1 公共默认值与项目覆盖

首轮迁移以六份原始 plist 为基准。以下差异须显式保留，表中“缺省”表示生成的 plist 中不应出现该键。

| 导出字段 | ArrowOut | Traffic | HexaSort |
| --- | --- | --- | --- |
| `signingCertificate`（两种包） | `Apple Distribution` | 原证书指纹 | 原证书指纹 |
| `stripSwiftSymbols`（两种包） | `true` | `false` | `false` |
| `manageAppVersionAndBuildNumber`（Ad Hoc / App Store） | 缺省 / `true` | `false` / `false` | `false` / `false` |
| `uploadSymbols`（Ad Hoc / App Store） | 缺省 / `false` | `false` / `false` | `false` / `false` |
| `thinning`（Ad Hoc / App Store） | `<none>` / 缺省 | 缺省 / 缺省 | 缺省 / 缺省 |

以下为共享模式的公共配置。证书选择由各项目明确提供。固定指纹失效时中止并提示更新，禁止自动改用通用选择器。ArrowOut 保留 App Store 自动版本管理选项，仍须逐包检查实际版本。

```yaml
build:
  workspace: Unity-iPhone.xcworkspace
  scheme: Unity-iPhone
  configuration: Release
  destination: generic/platform=iOS

export:
  signingStyle: manual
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
  export:
    signingCertificate: "AF97FF36D71B1BCC785CE51E5CF6B807D0C952C2"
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

ArrowOut 的导出选项覆盖示例如下。两种包各自从公共配置和项目配置生成，避免前一种包的选项影响后一种。

```yaml
ios:
  export:
    signingCertificate: Apple Distribution
    stripSwiftSymbols: true
    overrides:
      AdHoc:
        manageAppVersionAndBuildNumber: null
        uploadSymbols: null
        thinning: "<none>"
      AppStore:
        manageAppVersionAndBuildNumber: true
```

### 5.2 合并与生成规则

- 当前 [compatibilityProfile.groovy](../vars/compatibilityProfile.groovy) 使用顶层浅合并。拟对新增 iOS 嵌套配置按“公共默认值 → 项目配置 → 本次导出方式覆盖”逐层合并，旧配置和 Android 保持原行为。
- Map 按键递归合并，列表整体替换。未写的键继承上层值，显式 `false` 保留，显式 `null` 删除可选键。必填项被删除、类型不符、目标重复或缺失时拒绝构建。
- 将 `methods` 中本次方式对应的值写入 `method`，将 `teamId` 写入 `teamID`，根据目标的 Bundle ID 和本次描述文件生成 `provisioningProfiles`。`methods`、`overrides` 等内部配置不写入 plist。
- 解析并比较每份新旧 plist 的键集合、类型和值。差异须逐项记录并复核。YAML 和日志不得包含私钥、密码或证书文件内容。

### 5.3 预检规则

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
        ├── packages/
        └── logs/
```

- 正式与隔离工作区分别维护缓存。每次打包使用独立产物目录，重试前检查或隔离上一次尝试的文件。
- 先保留各项目现有清理策略。验证冷构建、热构建及缓存失效后，再启用共享的缓存复用策略。
- Xcode 版本或关键构建配置变化时重建对应缓存。提供显式清理能力，仅清理本作业管理的目录。
- 新脚本直接接受输出路径。旧脚本的路径替换逻辑保留到旧实现退役，避免影响隔离验收。
- 项目切换完成后，逐步移除旧版专用的 `outputAssignment`、`stages` 等字段，由 profile 和构建参数决定打包模式。

### 日志归档与磁盘清理

- 在 `finally` 中保留现有归档匹配规则，并为共享脚本增加 `compatibility-output/${BUILD_NUMBER}/logs/**`。成功和失败均保留脱敏的预检、Archive、分方式 Export 及校验日志，记录耗时和退出码。正式 IPA 归档仍由 profile 决定。
- **本轮只报告，不删除。** 工作区中带有本次脚本成功标记的历史归档列入 `logs/archive-report.json`，供人工核对。当前不修改 Jenkins 日志保留策略，也不按构建数量或天数自动删除。
- 清理前确认日志及应留产物已保存，仅处理本作业已结束的构建目录，跳过当前构建、并发构建、受保护目录及符号链接。预估空间不足时先报告占用，无法满足构建需求则停止。缓存失效与产物过期分别处理。

## 七、分阶段实施和验收

各阶段独立提交。进入下一阶段前记录共享库提交、源码提交、Unity 与 Xcode 版本、作业编号及验收结果。

| 阶段 | 工作内容 | 通过条件 |
| --- | --- | --- |
| 1. 兼容基线 | 固定三个项目的源码、打包脚本及六份 plist，记录签名、包名、路径、耗时和交付参数 | 能复现版本与环境差异、上传失败退出码，签名阻塞项及保留策略已明确 |
| 2. 统一 Archive 和 Export | 新增共享脚本，沿用项目 plist，按第 4.2 节同步主应用与扩展版本 | 开关两态取值正确，归档和每个 IPA 版本一致，双包仅归档一次 |
| 3. 统一签名配置 | 实现配置合并、生成器和只读预检，逐份比较新旧 plist | 六份配置差异均已复核，Ad Hoc 真机安装及签名校验通过 |
| 4. 隔离回归与缓存优化 | 完成九组打包、失败回归、冷构建与热构建对比和缓存失效测试 | 无跨作业污染，失败日志可查，清理范围正确，有各阶段耗时对照 |
| 5. 正式切换 | 先修复上传工具并验证失败处理，再固定已验收版本，按项目切换 | 工具与管线两层测试均通过，经授权的真实交付、表单、通知和链接核对通过 |
| 6. 历史清理 | 调查本地打包、其他 CI 和旧分支依赖，更新文档 | 确认无依赖且回滚方案可用后，再单独移除旧逻辑和冗余文件 |

先在 ArrowOut 验证已有的一次归档双包流程，再用 Traffic 验证清单读取与固定证书指纹，最后迁移 HexaSort。建议先完成第 1 至 3 阶段。每个项目须先通过隔离验收及回退演练，再进入正式切换。

## 八、测试矩阵

先在隔离环境完成 9 组打包场景。ArrowOut、HexaSort 沿用现有隔离入口，Traffic 需准备独立验收入口，禁止直接使用正式作业测试。单独的 App Store 模式通过脚本级测试入口执行，同样须在归档前禁用外部符号上传。下表仅记录本机 Xcode 结果。真机安装、Unity 重新导出及在线 Jenkins 验收另行记录。

| 项目 | AdHoc | AppStore | Both |
| --- | --- | --- | --- |
| Traffic | 通过 | 通过 | 通过 |
| ArrowOut | 通过 | 通过 | 通过 |
| HexaSort | 通过 | 通过 | 通过 |

### 每组必查

- [x] 归档次数、导出次数、IPA 数量及文件名符合模式约定。双包来自同一份归档。
- [x] 分别检查归档和各 IPA。主应用与扩展各自的 Bundle ID 正确，版本号均为本次有效版本，构建号均为本次 `BUILD_ID`。
- [x] 验证签名、描述文件、证书和 Entitlements。
- [ ] 由项目方在已登记设备上验证 Ad Hoc 安装与启动。
- [x] 保留导出日志及阶段耗时。检查项目原有符号处理、包名和输出约定。
- [x] 隔离构建未触发 TestFlight、FileTool、企微通知或外部符号上传。

### 自定义开关与环境回归

以下用例在三个项目的 Jenkins 隔离入口分别执行，可复用上表的 AdHoc 和 Both 构建。单独的 AppStore 脚本测试使用已核定的元数据。

| 用例 | 输入与检查点 | 预期结果 |
| --- | --- | --- |
| 默认构建 | 不勾选，故意让表单版本、环境与源码不同 | 使用 Unity 工程值，忽略表单值 |
| 自定义构建 | 勾选，指定与源码不同的版本、前端和后台环境 | 导出值与请求一致，命名、交付替身参数和通知一致 |
| 同工作区连续构建 | 固定同一源码，先勾选再取消 | 第二次恢复 Unity 源码值，两个构建各用自己的 `BUILD_ID` |
| 环境解析 | 覆盖 `00`、`01`、`10`、`11`，核对工程配置、元数据和通知 | 前后台分别判定，保留前导零，`10` 显示 Prod / Sandbox |

### 失败与回归测试

下列勾选项是离线测试结果。上传工具只模拟了退出码，未替换构建机上的脚本。

- [x] 缺失或过期的主应用及 Push 描述文件、错误团队、证书不匹配、无法访问私钥。
- [x] 配置缺少目标、非法模式、清单损坏、归档失败、第二个 IPA 导出失败、旧包残留。
- [x] 自定义值未生效、元数据损坏、扩展版本遗漏、导出后版本变化时均阻断交付。
- [x] 验证嵌套覆盖保留同级字段、列表整体替换、`false` 与缺省值区分、固定证书失效、两种导出配置互不影响。
- [x] 对三个上传工具分别模拟返回 `0` 和 `42`，核对退出码。再用交付替身验证 TestFlight 失败后不分发、不通知，FileTool 失败后不通知。
- [ ] 模拟第二次导出失败、空间不足及并发构建，确认失败日志仍可归档，清理不影响其他作业、运行中的构建或保留产物。
- [x] 复测旧项目配置、现有隔离入口及 Android 回归用例。确认未启用新配置的作业行为保持一致。

## 九、迁移开关与回滚

迁移期在项目 YAML 的 `ios` 下引入两个独立开关。未填写时默认采用旧实现。

| buildEngine | exportOptionsSource | 用途 |
| --- | --- | --- |
| `legacy` | `project` | 原游戏脚本和原项目 plist，作为基线与回退路径 |
| `shared` | `project` | 先验证通用脚本，沿用原签名导出配置 |
| `shared` | `generated` | 通用脚本与动态导出配置均已启用 |
| `legacy` | `generated` | 不支持，配置校验时拒绝 |

1. 切换前保存作业配置、流水线入口、共享库固定版本和上传工具版本，记录对应的游戏源码提交及可用签名环境。Traffic 记录 SCM 入口与库提交，ArrowOut、HexaSort 另存原内联脚本。
2. 若生成的配置有问题，先退回 `shared + project`。若归档或导出异常，退回 `legacy + project`。通过已验证的 Git 版本切换，保持 Jenkinsfile 和共享库引用配套。
3. 若签名材料过期或缺失，先修复签名环境。回退打包代码无法恢复已过期的描述文件。
4. 隔离验证回退版本的打包、签名、扩展版本和上传失败处理。共享库回退不应撤销已验证的上传工具修复。若回退后再次出现版本不一致或上传失败误报，暂停正式交付。核对已发生的外部交付后，按授权范围恢复正式构建。
5. 回滚窗口结束前保留游戏仓库里的 `AutoBuild.sh`、`AdHoc.plist`、`AppStore.plist`。移除前确认本地开发及其他流水线不再依赖这些文件，并保留可恢复的源码版本。
