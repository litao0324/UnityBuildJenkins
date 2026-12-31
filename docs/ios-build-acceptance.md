# iOS 共享打包本机验收

[改造计划](ios-build-plan.md) · [历史基线](ios-build-baseline.md)

## 范围与入口

本轮在本机运行 Xcode 和离线 Jenkins CPS 测试。未启动在线 Jenkins 作业，未重新执行 Unity 或 CocoaPods，未触发 TestFlight、FileTool 或企微。真机安装和启动由项目方执行。正式入口、控制器、本机上传工具和游戏仓库保持原样。

公共默认值为 `legacy + project`。隔离入口可显式选择两种共享模式，正式入口拒绝调用方覆盖这两个开关。旧模式仍按原有 stages 执行。`shared + project` 使用游戏仓库的 plist，`shared + generated` 根据项目 YAML 为每种包生成独立 plist。禁止 `legacy + generated`。

以下示例供后续获准运行 Jenkins 时使用。需要先加载固定版本的共享库，并在独立作业运行。Traffic 的游戏提交须支持导出清单。

```groovy
unityCompatibility(job: 'traffic-ios', profile: 'ios-delivery-test',
    revision: '22ba793d109684c7315986fe6fd8cd9d20a27d55',
    ios: [buildEngine: 'shared', exportOptionsSource: 'generated'])
```

`ios-delivery-test` 仅记录交付调用，日常验包用 `ios-test` 跳过交付。关闭 `BUILD_APPSTORE` 时仅生成 Ad Hoc，打开时发布型 profile 生成双包。iOS 前后台环境独立读取。关闭 `IS_CUSTOM_VERSION` 时采用 Unity 值，打开时核对表单与导出值。两种情况下构建号均为本次 `BUILD_ID`。共享脚本检查应用和全部扩展的版本、Bundle ID、签名、描述文件、授权和可执行文件 UUID。

## 离线回归

在仓库根目录执行 `tests/ios/run.sh`。默认使用本机 Homebrew JDK 17，可用 `JENKINS_TEST_JAVA_HOME` 指定等效 JDK。本机的 Jenkins WAR 和插件仅作为测试依赖。执行 `/usr/bin/python3 tests/ios/check-baseline.py` 可另行核对历史产物。

- 配置按公共值、项目值、导出方式依次合并。六份生成的 plist 经解析、规范化后与固定提交的原始文件相同。缺省键、布尔值及固定证书选择保持一致。
- 模拟归档失败、第二次导出失败、重复构建目录、IPA 数量异常、UUID 不匹配和签名异常。失败时不得创建成功标记或开始交付。
- CPS 测试覆盖三个项目的 Android 与 iOS、隔离与正式入口保护、环境四种组合、交付参数、共享模式及回退。模拟上传失败后不继续分发或通知。
- 只提取现有上传工具中处理退出码的代码，用退出码 0、42 模拟上传。ArrowOut 和 HexaSort 的已安装工具会把 42 变为 0，候选处理逻辑保留原退出码。切换前仍须备份并修复实际工具，再做独立验收。

## Xcode 隔离方式

使用基线提交对应的已导出工程副本。ArrowOut、Traffic 来自各自正式工作区，HexaSort 来自旧测试工作区。每个项目使用独立的 DerivedData，首次仅从对应工程复制 Swift Package 缓存。同项目后续场景复用该目录，所有归档和导出目录独立。复制后调用 `disable-ios-symbol-uploads.rb` 替换符号上传阶段。ArrowOut 每次应有两次跳过记录，Traffic 和 HexaSort 各四次。

`build-ios.sh` 接受合并后的 iOS 配置 JSON。使用 `--isolated` 前先在副本禁用符号上传，脚本将拒绝仍含已知上传脚本的工程。项目配置模式的 `--export-options-dir` 指向原 plist 目录，动态模式须指定尚不存在的新目录。构建号 101 至 104 为本机测试编号，与 Jenkins 作业编号无关。输出目录内的 `result.json` 仅在所有 IPA 验证通过后写入。

在共享库入口中，`--cache-root` 使 DerivedData 按 Xcode 版本、应用、构建设置、依赖锁文件及 `cacheRevision` 分目录。ArrowOut 默认复用，另两个项目默认按构建编号隔离。改变 `cacheRevision` 可选择新目录。旧归档只生成报告。冷、热构建之间的耗时还受并发、依赖缓存和系统负载影响，不能直接用历史整次作业耗时估算提速。

## 2026-12-31 验收结果

**本机通过，正式切换待验收。** Xcode 26.4（17E192）完成 12 次独立归档、18 次导出。三个项目先使用原 plist 各跑一次双包，再使用动态 plist 各跑三种模式。每个双包场景只执行一次 Archive。所有包的主应用与 Push 扩展均通过版本、构建号、签名和授权检查，二者的可执行文件 UUID 分别与对应归档一致。隔离日志中的符号上传跳过记录符合预期。

下表为命令实际耗时，单位为秒。横线表示该场景不执行该命令。本轮存在跨项目并发，不能据此判断缓存提速。

| 项目 | 配置 | 模式 | 构建号 | Archive | Ad Hoc | App Store |
| --- | --- | --- | ---: | ---: | ---: | ---: |
| ArrowOut | 项目 | Both | 101 | 445.15 | 22.27 | 21.98 |
| ArrowOut | 动态 | AdHoc | 102 | 536.55 | 20.94 | — |
| ArrowOut | 动态 | AppStore | 103 | 644.26 | — | 22.17 |
| ArrowOut | 动态 | Both | 104 | 552.04 | 19.20 | 22.54 |
| Traffic | 项目 | Both | 101 | 545.78 | 20.88 | 21.05 |
| Traffic | 动态 | AdHoc | 102 | 545.32 | 25.30 | — |
| Traffic | 动态 | AppStore | 103 | 568.99 | — | 23.13 |
| Traffic | 动态 | Both | 104 | 371.29 | 19.45 | 21.82 |
| HexaSort | 项目 | Both | 101 | 636.88 | 21.33 | 23.48 |
| HexaSort | 动态 | AdHoc | 102 | 516.89 | 22.93 | — |
| HexaSort | 动态 | AppStore | 103 | 554.46 | — | 26.74 |
| HexaSort | 动态 | Both | 104 | 574.13 | 23.34 | 64.90 |

离线套件共 29 项 Python 测试通过，另有 Jenkins CPS 回归全部通过。设置不同的模拟工具链、依赖和构建配置后，缓存目录相应变化。只安装了一个可用的 Xcode 版本，本轮未做跨真实 Xcode 版本的构建。实际 Xcode 测试直接传入各自独立的 DerivedData，Jenkins 缓存子目录选择与只读报告通过离线测试验证。

本机产物位于仓库忽略的 `.cache/ios-validation.qkOg1squ/`。其中 `acceptance.json` 含每个目标的 UUID、包大小、SHA-256 和耗时，`offline.log` 为离线回归日志，`device-test/` 含三个 102 号 Ad Hoc 包与校验文件。ArrowOut 1.1.1 和 Traffic 1.6.3 的前后台均为 Prod，HexaSort 1.5.7 的前后台均为 Sandbox。环境来自原始 Unity 工程及构建记录，未在设备上核实。

## 正式切换前仍须完成

- 项目方用已登记设备验证安装、启动和推送。正式环境测试需注意线上数据影响。
- 在单独授权后通过 Jenkins 检出固定源码、重新运行 Unity 和 Pods，在同一工作区连续执行自定义与默认构建，验证实际环境、构建号、日志和回退。
- Xcode 导出出现过开发者账户会话过期提示，本机手动签名与导出均成功。真实交付前独立验证账号状态及上传工具，修复两个旧工具的错误退出码。未执行上传或外部分发。
- 未切换正式入口，未改变历史保留策略，未删除游戏仓库脚本或历史归档。
