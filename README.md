# Jenkins Unity 移动端构建

这个仓库维护 Jenkins 的 `unity-ci` 共享库、各项目的构建配置和接入脚本。`Jenkinsfile.unity` 是现有 **Unity Build** 试点在 Jenkins 中登记的脚本路径。兼容作业的实施和验收见 [构建计划](docs/jenkins-build-plan.md) 和 [隔离验收手册](docs/compatibility-acceptance.md)。

| 文件 | 用途 |
| --- | --- |
| [Jenkinsfile.unity](Jenkinsfile.unity) | Unity Build 统一入口和共享库版本 |
| [projects/catalog.yml](projects/catalog.yml) | 工程、平台和对应配置路径，由表单和构建共用 |
| [jenkins/sync-parameters.groovy](jenkins/sync-parameters.groovy) | 根据 Git 配置同步 Jenkins 参数和界面联动 |
| [hexasort-android.Jenkinsfile](pipelines/pilot/hexasort-android.Jenkinsfile) | HexaSort Android 入口，固定共享库版本 |
| [hexasort-ios.Jenkinsfile](pipelines/pilot/hexasort-ios.Jenkinsfile) | HexaSort iOS 入口，固定共享库版本 |
| [projects/HexaSort/android.yml](projects/HexaSort/android.yml) | 游戏仓库、Unity 入口、Gradle 任务、包标识和构建 profile |
| [projects/HexaSort/ios.yml](projects/HexaSort/ios.yml) | iOS 导出入口、Xcode 工作区、包标识和构建 profile |
| [arrowout-ios.Jenkinsfile](pipelines/pilot/arrowout-ios.Jenkinsfile) | ArrowOut iOS 旧试点入口 |
| [pipelines/compatibility/](pipelines/compatibility/) | 独立的 `_Test` 入口，分别固定版本 |
| [resources/unityci/compatibility/](resources/unityci/compatibility/) | 兼容作业配置和三层参数定义 |
| [jenkins/compatibility/sync-jobs.groovy](jenkins/compatibility/sync-jobs.groovy) | 预览、创建、初始化和同步独立测试作业 |
| [vars/unityCompatibility.groovy](vars/unityCompatibility.groovy) | 按正式作业阶段编排的兼容入口 |
| [vars/compatibilityIos.groovy](vars/compatibilityIos.groovy) | 按项目配置运行 iOS 打包阶段、输出隔离和交付 |
| [vars/unityBuild.groovy](vars/unityBuild.groovy) | 通用 Jenkins 编排、参数校验、检出和归档 |
| [resources/unityci/android_build.py](resources/unityci/android_build.py) | Mac 节点上的 Unity、Gradle 和产物验收 |
| [resources/unityci/ios_build.py](resources/unityci/ios_build.py) | Mac 节点上的 Unity、CocoaPods、Xcode 和 IPA 验收 |

## Unity Build 统一任务

Unity Build 使用 main 分支上的 Jenkinsfile.unity。仓库、默认分支、表单默认值、Unity 入口、包标识、Gradle 任务和 iOS 签名导出选项由各工程的平台配置管理。

| PROJECT | PLATFORM | 可用 PROFILE |
| --- | --- | --- |
| HexaSort | android | source、sandbox |
| HexaSort | ios | source、sandbox、app-store |
| ArrowOut | ios | source、sandbox、app-store |

在 Jenkins 点 **Build with Parameters**。共享字段会按工程、平台和 PROFILE 刷新可用选项。表单下方展示工程私有字段。

| 分类 | 字段 |
| --- | --- |
| 工程共享 | PROJECT、PLATFORM、PROFILE、REF、IS_CUSTOM_VERSION、VERSION_NAME、VERSION_CODE、ENV_NAME、NET_ENV_NAME |
| 工程私有 | REMOTE_BRANCH_NAME、Android 的 DESCRIBE、iOS 的 BUILD_APPSTORE |

1. 先选工程，再选平台和 PROFILE。表单根据工程配置更新可选项、默认分支和版本提示。
2. 在 REMOTE_BRANCH_NAME 的搜索框输入关键词，再从下拉选择分支。切换工程或平台时会刷新该仓库的分支并选中工程默认值。REF 可手动填分支、完整 Git tag ref 或提交 SHA，优先于下拉。远端分支列表暂不可用时，表单会提示，仍可填写 REF。
3. 需要自定义版本和环境时，勾选 IS_CUSTOM_VERSION。版本留空使用项目配置的覆盖默认值。sandbox 自动开启覆盖，并固定使用 Sandbox。iOS 构建号留空时沿用源码。
4. Android 的 DESCRIBE 随 manifest.json 归档。iOS 通过 BUILD_APPSTORE 选择是否在 Ad Hoc 之外额外导出 App Store IPA。app-store 预设直接导出 App Store IPA。两种 IPA 均归档到 Jenkins。
5. 点 Build 开始打包。统一任务串行执行，构建标题显示工程、平台和 PROFILE。

任务在检出游戏源码前核对选择。自动化调用可向 `buildWithParameters` 提交相同的参数名，并明确传入 PROJECT、PLATFORM 和 PROFILE。

### 从 Git 同步参数

新增工程或平台时，在 [projects/catalog.yml](projects/catalog.yml) 登记配置路径，并参考同平台配置填写源码、表单默认值和可用预设。Android 配置用 `form.buildDescription` 启用备注。iOS 配置用 `form.buildAppStore` 启用 App Store 额外导出开关并指定默认值。

控制器使用 Active Choices 插件。Jenkins 2.492.1 上验证的是 2.8.3。修改参数脚本、目录或项目表单配置后，管理员在任务空闲时从 Jenkins Script Console 执行下面的同步命令。使用与 Unity Build 的 SCM 分支相同的受信任 Git 提交。

```groovy
def binding = new Binding([repoRoot: '/Users/mavl/Documents/JenkinsBuild', out: out])
def loader = jenkins.model.Jenkins.get().pluginManager.uberClassLoader
new GroovyShell(loader, binding).evaluate(
    new File(binding.repoRoot, 'jenkins/sync-parameters.groovy')
)
```

同步会写入 Unity Build 的参数属性，刷新构建页即可看到结果。表单选项由同步时生成的沙盒脚本计算。分支查询脚本由管理员按内容批准，使用工程已有的 Git 凭据，只查询登记仓库的远端分支。分支列表按仓库缓存一分钟，刷新表单或切换工程、平台可重新读取。

## Android 试点

Jenkins 需要 Git、Pipeline Shared Groovy Libraries、Pipeline Utility Steps、Gradle 和 Timestamper 插件。标签为 built-in 的构建节点需要 Git、Python 3.9+、JDK 17、Unity Hub 安装的项目版本及其配套的 Android SDK、NDK。试点使用 Jenkins 已有的 Gradle 工具 gradle813 和 HexaSort 源码检出凭证 MavericksCI。APK 与 AAB 沿用项目的 Gradle 签名设置。

HexaSort 的干净导入会在项目的 Sprite Atlas 和 Easy Save 导入回调中反复重导资源。当前试点每次从同一 Unity 版本的 Library 快照复制到独立检出。快照位置由 android.librarySeed 配置，已排除出 Git。更换节点或 Unity 版本时，先从该节点上同版本、已完成 Android 导入的 HexaSort 项目准备快照。

这台 Mac 上的 Jenkins 通过 git://127.0.0.1:9419/JenkinsBuild.git 读取本地镜像。LaunchAgent com.mavl.jenkinsbuild-git 提供只读服务，镜像位于 ~/.jenkins/pipeline-git/JenkinsBuild.git。修改管线后，可以把 main 和新标签推送到本地镜像。

    git push "$HOME/.jenkins/pipeline-git/JenkinsBuild.git" main --follow-tags

其他 Jenkins 实例也可以通过团队 Git 服务读取该仓库。

在 Unity Build 选择 HexaSort 和 android。默认分支为 CI_MASTER。构建产物为 APK 和 AAB。manifest.json 记录源码提交、管线配置提交、Unity 版本、包标识、应用版本和每个安装包的 SHA-256。失败时通过 unity.log 或 gradle.log 定位。

首版范围到 Jenkins 归档为止。NAS、商店、Firebase 符号上传和外部通知继续由各自现有流程处理。

## iOS 试点

在 Unity Build 选择工程和 ios。节点需要对应版本的 Unity iOS Build Support、Xcode、CocoaPods，以及项目 ExportOptions.plist 所需的本机签名证书和描述文件。Library 快照路径由 ios.librarySeed 声明。source.reference 可提供本地 Git 对象缓存，实际源码提交仍从远端解析。

Xcode 工程、DerivedData 和 xcarchive 都在试点工作区内生成。归档包括 IPA、存在时的 dSYM 压缩包、manifest.json 和构建日志。两种 IPA 均以本地导出为流程终点。

ArrowOut iOS 的默认分支为 ox150，由 [项目配置](projects/ArrowOut/ios.yml) 声明。共享执行器在工作区复制导出选项，固定归档版本和构建号，并使用项目自己的签名设置。

## 接入第二个 Android 项目

复制同平台的项目配置，填写源码仓库、Unity 相对路径、导出方法、Gradle 任务、包标识和产物匹配规则。新项目可省略 android.librarySeed。在 projects/catalog.yml 登记配置路径并同步 Jenkins 参数。若另一个项目的 Unity 接口不同，先在该项目中提供兼容入口。
