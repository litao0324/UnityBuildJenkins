# Jenkins 兼容作业隔离验收

| 正式基线 | 独立验收作业 | 作业配置 |
| --- | --- | --- |
| [ArrowOut #621](http://10.10.2.182:8080/job/ArrowOut/621/) | [ArrowOut_Test](http://10.10.2.182:8080/job/ArrowOut_Test/) | [arrowout-android.yml](../resources/unityci/compatibility/jobs/arrowout-android.yml) |
| [ArrowOut_iOS #141](http://10.10.2.182:8080/job/ArrowOut_iOS/141/) | [ArrowOut_iOS_Test](http://10.10.2.182:8080/job/ArrowOut_iOS_Test/) | [arrowout-ios.yml](../resources/unityci/compatibility/jobs/arrowout-ios.yml) |
| [HexaSort #2806](http://10.10.2.182:8080/job/HexaSort/2806/) | [HexaSort_Test](http://10.10.2.182:8080/job/HexaSort_Test/) | [hexasort-android.yml](../resources/unityci/compatibility/jobs/hexasort-android.yml) |

正式配置和内联脚本的本机备份位于 `.cache/jenkins-job-backups/compatibility-2026-12-28/`，目录权限为 700，文件权限为 600。ArrowOut iOS 最近一次成功构建使用 `origin/ox150`，正式表单默认值是 `origin/CI_MASTER`。对照构建时应记录实际分支和提交。

## 新建或同步临时作业

在 Jenkins Script Console 中使用管理员账号，指定可信的仓库检出路径及作业配置名。默认预览。使用 `targets` 可以逐一选中对应作业。

```groovy
def root = '/Users/mavl/Documents/JenkinsBuild'
def cfg = new Binding([
    repoRoot: root,
    out: out,
    mode: 'preview',
    targets: ['arrowout-android', 'arrowout-ios', 'hexasort-android'],
    libraryVersion: 'v0.6.0-test.2'
])
def loader = jenkins.model.Jenkins.get().pluginManager.uberClassLoader
new GroovyShell(loader, cfg).evaluate(
    new File(root, 'jenkins/compatibility/sync-jobs.groovy')
)
```

1. `preview` 解析共享、平台和作业定义，显示参数类型、说明、默认值、顺序和仓库匹配。已有正式作业存在时逐项对照。
2. `initialize` 创建管理员专用的 `_Test` 作业并提交仅检出的首次构建。首次构建成功或已排队时，重复初始化会跳过。作业的首次检出只触及 `scm-bootstrap` 子目录。
3. `verify` 调用控制器的 Git Parameter 分支列表接口，要求默认分支及至少一个其他分支。失败时保留测试 ACL，检查首次检出和 Git 凭据后重试。
4. `install` 在测试作业空闲且初始化通过后安装固定标签入口。可以在绑定中传入 `librarySeeds`，按作业配置名给出同版本独立 Library 快照。匹配现有配置时跳过保存。
5. 在 `Build with Parameters` 选择分支并启动测试。验收入口可通过 `testOptions` 固定源码 `revision`，或对 HexaSort 启用 `nasFailure: true`。这些是管理员侧的验证选项，表单字段与正式配置一致。

本机共享库从只读 Git 镜像读取。现有的 Git SCM 检索器使用分支发现，测试标签指向的提交须同时能从 `jenkins-compatibility-test` 找到。保持 `main` 指向 Unity Build 现有版本。每轮候选使用新标签。

## 产物和交付核对

- 在测试构建的 Artifacts 中检查 `compatibility-output/<编号>/packages/`、Unity 日志和 `delivery-calls.json`。工作区使用 Jenkins 的独立作业目录。
- Android 核对 APK、AAB 的包标识、版本和签名，再核对 FileTool 的参数顺序。自定义版本应覆盖版本号和环境，前端选 `Prod` 时后台也使用 `Prod`。
- iOS 调用来源分支的 `AutoBuild.sh`。测试工作区内的脚本副本将输出根目录改为测试目录，供同机并行保护正式导出。打开 `BUILD_APPSTORE` 时应产出 Ad Hoc 和 App Store 两个 IPA，并记录一次 TestFlight 调用。关闭时仅归档 Ad Hoc IPA。
- HexaSort 的 Firebase 配置使用工作区 JSON。NAS 测试替身位于相同阶段。成功构建归档 `nas-upload-result.json`，模拟客户端失败时仍执行后续阶段，NAS 阶段显示 `FAILURE`，构建显示 `UNSTABLE`。
- 交付核对以本机替身记录为依据。真实发布与正式切换须按[实施计划](jenkins-build-plan.md)继续验收。

## 正式配置核对和回滚

切换权限确认后，使用届时空闲作业的最新快照。正式切换需要同步表单和受验收固定版本入口，然后读回核对。若需要回滚，从 Jenkins 管理入口恢复当时备份的完整 `config.xml`，校验原脚本、参数、权限和触发器，并核对恢复后的运行。
