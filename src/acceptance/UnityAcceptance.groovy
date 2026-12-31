package acceptance

// Jenkins 共享库从 src/ 加载类。每次调用使用独立实例，不在作业之间共享状态。
class UnityAcceptance implements Serializable {
    private final def steps
    private boolean nasFailure

    UnityAcceptance(steps) {
        this.steps = steps
    }

    void run(Map entry) {
        if (!['job', 'revision', 'recordDelivery', 'nasFailure', 'ios'].containsAll(entry.keySet()) ||
            (entry.containsKey('recordDelivery') && !(entry.recordDelivery instanceof Boolean)) ||
            (entry.containsKey('nasFailure') && !(entry.nasFailure instanceof Boolean))) {
            steps.error('验收入口仅接受 job、revision、ios 和布尔值 recordDelivery、nasFailure')
        }
        Map options = [job: entry.job, isolated: true]
        if (entry.containsKey('ios')) {
            options.ios = entry.ios
        }
        if (entry.revision) {
            options.revision = entry.revision
        }
        if (entry.nasFailure && (!entry.recordDelivery || !steps.compatibilityProfile.loadJob(entry.job).delivery.nas.enabled)) {
            steps.error('模拟 NAS 失败需要开启交付记录且项目启用 NAS')
        }
        prepare(options, entry.nasFailure == true)
        steps.unityCompatibility(options, entry.recordDelivery ? this : null)
    }

    void prepare(Map options, boolean failNas) {
        // 仅迁移期验收根据产品分支选择清单，后续由产品 YAML 声明。
        if (!options.containsKey('metadata') &&
            steps.params.REMOTE_BRANCH_NAME?.replaceFirst('^origin/', '') == 'JenkinsBuild_Test') {
            options.metadata = 'manifest'
        }
        nasFailure = failNas
    }

    void file(Map spec, Map build, String path) {
        record(build, 'FileTool', [path, spec.project, build.branch, build.environment,
            spec.platform == 'ios' ? 'iOS' : 'Android', build.version, build.code])
    }

    void testFlight(Map spec, Map build, String path) {
        record(build, 'TestFlight', [path, spec.ios.appId, spec.ios.bundleId, build.version, build.code],
            [executable: spec.ios.uploadTool])
    }

    void firebase(Map spec, Map build) {
        String symbols = "${build.projectPath}/proj.android/unityLibrary/symbols"
        if (!steps.fileExists(symbols)) {
            steps.error('未找到 Android 符号目录')
        }
        steps.writeJSON(file: "${build.output}/firebase-symbols.json",
            json: [fixture: [ProduceName: spec.project, SymbolPath: symbols]])
    }

    String nas(Map spec, Map build, String apk) {
        record(build, 'NAS', [apk, spec.project, build.branch, build.environment, 'Android',
            build.version, build.code, steps.env.BUILD_ID])
        if (nasFailure) {
            steps.sh(script: 'exit 23', label: '模拟 NAS 客户端失败')
        }
        String url = 'https://nas.example.invalid/compatibility-test'
        String result = "${build.output}/nas-upload-result.json"
        long bytes = steps.withEnv(["COMPAT_PACKAGE=${apk}"]) {
            steps.sh(script: 'stat -f %z "$COMPAT_PACKAGE"', returnStdout: true).trim().toLong()
        }
        steps.writeJSON(file: result, json: [status: 'succeeded', simulated: true, result: [
            share_url: url, filename: apk.tokenize('/').last(), bytes: bytes, sha256: steps.sha256(file: apk)
        ]])
        steps.archiveArtifacts(artifacts: result, fingerprint: true)
        return url
    }

    void notify(Map spec, Map build) {
        String route = steps.compatibilityDelivery.notificationRoute(spec, build)
        record(build, 'Notification', [route, spec.delivery.nas.enabled ? 'link_labels=1' : ''])
    }

    private void record(Map build, String tool, List arguments, Map details = [:]) {
        String journal = "${build.output}/delivery-calls.json"
        List calls = steps.fileExists(journal) ? steps.readJSON(file: journal, returnPojo: true) : []
        calls.add([tool: tool, arguments: arguments] + details)
        steps.writeJSON(file: journal, json: calls, pretty: 2)
    }
}
