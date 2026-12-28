# Unity 移动端构建试点

这个 Git 仓库维护 Jenkins 共享库和 HexaSort 的 Android、iOS 试点。构建流程检出源码，调用项目声明的 Unity 版本与平台工具，最后把安装包、已生成的符号文件、清单和日志归档到 Jenkins。

| 文件 | 用途 |
| --- | --- |
| [Jenkinsfile.unity](Jenkinsfile.unity) | Unity Build 统一入口和已接入的工程平台 |
| [Jenkinsfile](Jenkinsfile) | HexaSort Android 入口，固定共享库版本 |
| [Jenkinsfile.ios](Jenkinsfile.ios) | HexaSort iOS 入口，固定共享库版本 |
| [projects/HexaSort/android.yml](projects/HexaSort/android.yml) | 游戏仓库、Unity 入口、Gradle 任务、包标识和构建 profile |
| [projects/HexaSort/ios.yml](projects/HexaSort/ios.yml) | iOS 导出入口、Xcode 工作区、包标识和构建 profile |
| [vars/unityBuild.groovy](vars/unityBuild.groovy) | 通用 Jenkins 编排、参数、检出和归档 |
| [resources/unityci/android_build.py](resources/unityci/android_build.py) | Mac 节点上的 Unity、Gradle 和产物验收 |
| [resources/unityci/ios_build.py](resources/unityci/ios_build.py) | Mac 节点上的 Unity、CocoaPods、Xcode 和 IPA 验收 |

## Unity Build 统一任务

Unity Build 使用 main 分支上的 Jenkinsfile.unity。仓库、默认分支、表单默认值、Unity 入口、包标识、Gradle 任务和 iOS 签名导出选项由各工程的平台配置管理。

| PROJECT | PLATFORM | 可用 PROFILE |
| --- | --- | --- |
| HexaSort | android | source、sandbox |
| HexaSort | ios | source、sandbox、app-store |
| ArrowOut | ios | source、sandbox、app-store |

1. 在 Jenkins 点 Build with Parameters，在同一页选择 PROJECT、PLATFORM 和 PROFILE。
2. REMOTE_BRANCH_NAME 留空使用项目默认分支。REF 可手动填分支、标签或提交 SHA，优先于 REMOTE_BRANCH_NAME。
3. 需要自定义版本和环境时，勾选 IS_CUSTOM_VERSION。版本留空使用项目配置的覆盖默认值。sandbox 自动开启覆盖，并固定使用 Sandbox。iOS 构建号留空时沿用源码。
4. DESCRIBE 仅在 Android 生效，备注随 manifest.json 归档。BUILD_APPSTORE 仅在 iOS 生效，默认开启，Ad Hoc 预设会同时导出 App Store IPA。选择 app-store 预设则只导出 App Store IPA。两种 IPA 仅在 Jenkins 归档。
5. 点 Build 开始打包。统一任务串行执行，构建标题显示工程、平台和 PROFILE。

任务在检出游戏源码前核对选择。新增工程或平台时，在 Jenkinsfile.unity 登记项目配置路径，并参考同平台配置填写源码、表单默认值和可用预设。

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

复制同平台的项目配置，填写源码仓库、Unity 相对路径、导出方法、Gradle 任务、包标识和产物匹配规则。新项目可省略 android.librarySeed。在 Jenkinsfile.unity 登记配置路径即可接入。若另一个项目的 Unity 接口不同，先在该项目中提供兼容入口。
