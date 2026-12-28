# Unity Android 构建试点

这个 Git 仓库同时维护 Jenkins 共享库和 HexaSort Android 的试点任务定义。构建流程检出源码、用项目声明的 Unity 版本导出 Gradle 工程、生成并校验 APK 与 AAB，最后把产物、已生成的符号文件、清单和日志归档到 Jenkins。

| 文件 | 用途 |
| --- | --- |
| [Jenkinsfile](Jenkinsfile) | HexaSort 试点入口，固定共享库版本 |
| [projects/HexaSort/android.yml](projects/HexaSort/android.yml) | 游戏仓库、Unity 入口、Gradle 任务、包标识和构建 profile |
| [vars/unityBuild.groovy](vars/unityBuild.groovy) | 通用 Jenkins 编排、参数、检出和归档 |
| [resources/unityci/android_build.py](resources/unityci/android_build.py) | Mac 节点上的 Unity、Gradle 和产物验收 |

## 新建试点任务

Jenkins 需要 Git、Pipeline Shared Groovy Libraries、Pipeline Utility Steps、Gradle 和 Timestamper 插件。标签为 built-in 的构建节点需要 Git、Python 3.9+、JDK 17、Unity Hub 安装的项目版本及其配套的 Android SDK、NDK。试点使用 Jenkins 已有的 Gradle 工具 gradle813 和 HexaSort 源码检出凭证 MavericksCI。APK 与 AAB 沿用项目的 Gradle 签名设置。

HexaSort 的干净导入会在项目的 Sprite Atlas 和 Easy Save 导入回调中反复重导资源。当前试点每次从同一 Unity 版本的 Library 快照复制到独立检出。快照位置由 android.librarySeed 配置，已排除出 Git。更换节点或 Unity 版本时，先从该节点上同版本、已完成 Android 导入的 HexaSort 项目准备快照。

这台 Mac 上的 Jenkins 通过 git://127.0.0.1:9419/JenkinsBuild.git 读取本地镜像。LaunchAgent com.mavl.jenkinsbuild-git 提供只读服务，镜像位于 ~/.jenkins/pipeline-git/JenkinsBuild.git。修改管线后，可以把 main 和新标签推送到本地镜像。

    git push "$HOME/.jenkins/pipeline-git/JenkinsBuild.git" main --follow-tags

其他 Jenkins 实例也可以通过团队 Git 服务读取该仓库。

1. 注册名为 unity-ci 的 Pipeline Shared Library，选择 Modern SCM → Git，填入上述管线仓库地址。默认版本填 v0.1.1，允许 Jenkinsfile 指定版本。
2. 新建独立 Pipeline 任务，例如 HexaSort-Android-Pilot。Definition 选择 Pipeline script from SCM，Git 地址同上，分支填 main，脚本路径填 Jenkinsfile。
3. 运行试点。REF 留空使用配置里的 CI_MASTER。默认 PROFILE 为 source，版本和环境沿用检出提交中的项目设置。PROFILE 为 sandbox 时同时填写 VERSION_NAME 和 VERSION_CODE，Unity 会应用该版本和 Sandbox 环境。REF 也支持分支名、完整 Git tag ref 或 40 位提交 SHA。
4. 在 Jenkins 构建页查看归档。manifest.json 记录源码提交、管线配置提交、Unity 版本、包标识、应用版本和每个安装包的 SHA-256。失败时通过 unity.log 或 gradle.log 定位。

首版范围到 Jenkins 归档为止。NAS、商店、Firebase 符号上传和外部通知继续由各自现有流程处理。

## 接入第二个 Android 项目

复制一份项目配置，填写新项目的源码仓库、Unity 相对路径、导出方法、Gradle 任务、包标识和产物匹配规则。新项目可省略 android.librarySeed。新建一个简短的 Jenkinsfile，传入新配置路径并保留对 unity-ci 版本的引用。当前执行器适用于通过 Unity 导出 Gradle 工程且接收相同构建参数的项目。若另一个项目的 Unity 接口不同，先在该项目中提供兼容入口。
