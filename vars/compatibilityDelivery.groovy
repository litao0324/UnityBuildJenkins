void archivePackages(Map spec, Map build, Map packages) {
    if (build.isolated || spec.archive) {
        packages.each { name, path ->
            withEnv(["COMPAT_PACKAGE=${path}", "COMPAT_COPY=${build.outputPath}/packages/${name}"]) {
                sh 'mkdir -p "$(dirname "$COMPAT_COPY")" && cp "$COMPAT_PACKAGE" "$COMPAT_COPY"'
            }
        }
        if (!build.isolated) {
            archiveArtifacts(artifacts: "${build.output}/packages/*")
        }
    }
}

void file(Map spec, Map build, String path) {
    if (recording(build)) {
        record(build, 'FileTool', [path, spec.project, build.branch, build.environment,
            spec.platform == 'ios' ? 'iOS' : 'Android', build.version, build.code])
        return
    }
    requireLive(build)
    withEnv(packageEnv(spec, build, path)) {
        sh '''"${FileTool:-$HOME/.jenkins/tools/FileTool.sh}" "$COMPAT_PACKAGE" "$PROJECT_NAME" \
            "$BRANCH_NAME" "$ENV_NAME" "$PLATFORM_NAME" "$VERSION_NAME" "$VERSION_CODE"'''
    }
}

void testFlight(Map spec, Map build, String path) {
    if (recording(build)) {
        record(build, 'TestFlight', [path, spec.ios.appId, spec.ios.bundleId, build.version, build.code],
            [executable: spec.ios.uploadTool])
        return
    }
    requireLive(build)
    withEnv(packageEnv(spec, build, path) + ["APP_ID=${spec.ios.appId}", "BUNDLE_ID=${spec.ios.bundleId}",
        "COMPAT_UPLOAD_TOOL=${env.HOME}/.jenkins/tools/${spec.ios.uploadTool}"]) {
        sh '''"$COMPAT_UPLOAD_TOOL" "$COMPAT_PACKAGE" "$APP_ID" "$BUNDLE_ID" \
            "$VERSION_NAME" "$VERSION_CODE"'''
    }
}

void firebase(Map spec, Map build) {
    boolean simulate = recording(build)
    if (!simulate) requireLive(build)
    String symbols = "${build.projectPath}/proj.android/unityLibrary/symbols"
    if (!fileExists(symbols)) {
        error('未找到 Android 符号目录')
    }
    if (simulate) {
        writeJSON(file: "${build.output}/firebase-symbols.json",
            json: [fixture: [ProduceName: spec.project, SymbolPath: symbols]])
        return
    }
    String configFile = "${env.HOME}/Desktop/AutoUploadSymbol/config.json"
    Map config = readJSON(file: configFile, returnPojo: true)
    def item = config.find { key, value -> value.ProduceName == spec.project }
    if (!item) {
        error('未找到匹配项')
    }
    item.value.SymbolPath = symbols
    writeJSON(file: configFile, json: config)
}

String nas(Map spec, Map build, String apk) {
    if (recording(build)) {
        return recordNas(spec, build, apk)
    }
    requireLive(build)
    String url
    withEnv(packageEnv(spec, build, apk) + [
        "NAS_UPLOAD_URL=${spec.android.nasUrl}", "NAS_UPLOAD_TOKEN_FILE=${spec.android.nasTokenFile}",
        "COMPAT_NAS_SCRIPT=${spec.android.nasScript}"
    ]) {
        url = sh(script: '/usr/bin/python3 "$COMPAT_NAS_SCRIPT" --file "$COMPAT_PACKAGE"', returnStdout: true).trim()
    }
    archiveArtifacts(artifacts: 'nas-upload-result.json', fingerprint: true)
    return url
}

void notify(Map spec, Map build) {
    if (recording(build)) {
        record(build, 'Notification', [notificationRoute(spec, build), spec.delivery.nas.enabled ? 'link_labels=1' : ''])
        return
    }
    requireLive(build)
    String route = notificationRoute(spec, build)
    writeFile(file: 'notification-route.txt', text: route, encoding: 'UTF-8')
    withEnv(["COMPAT_INFORM=${spec.notifyUrl}", "COMPAT_NAS_LABELS=${spec.delivery.nas.enabled}"]) {
        sh '''set -eu
            if [ "$COMPAT_NAS_LABELS" = true ]; then
                set -- --fail --show-error --silent --connect-timeout 10 --max-time 120 --data-urlencode 'link_labels=1'
            else
                set --
            fi
            curl "$@" --get --data-urlencode 'route@notification-route.txt' "$COMPAT_INFORM"
        '''
    }
}

String notificationRoute(Map spec, Map build) {
    String platform = spec.platform == 'ios' ? 'iOS' : 'Android'
    String bundleId = spec.ios?.bundleId ?: ''
    return "${spec.project}@${build.branch}@${build.environment}@${platform}@${build.version}@${build.code}@${build.packageName}@@${bundleId}@${build.changes}"
}

private void requireLive(Map build) {
    if (build.isolated != false || build.deliveryMode != 'live') {
        error('当前执行模式禁止外部交付')
    }
}

private List packageEnv(Map spec, Map build, String path) {
    return ["COMPAT_PACKAGE=${path}", "PROJECT_NAME=${spec.project}", "BRANCH_NAME=${build.branch}",
        "ENV_NAME=${build.environment}", "PLATFORM_NAME=${spec.platform == 'ios' ? 'iOS' : 'Android'}",
        "VERSION_NAME=${build.version}", "VERSION_CODE=${build.code}"]
}

// 模拟交付只写当前构建的归档目录，不使用真实凭据或外部工具。
private boolean recording(Map build) {
    return build.isolated == true && build.deliveryMode == 'record'
}

private String recordNas(Map spec, Map build, String apk) {
    record(build, 'NAS', [apk, spec.project, build.branch, build.environment, 'Android',
        build.version, build.code, env.BUILD_ID])
    if (build.nasFailure) {
        sh(script: 'exit 23', label: '模拟 NAS 客户端失败')
    }
    String url = 'https://nas.example.invalid/compatibility-test'
    String result = "${build.output}/nas-upload-result.json"
    long bytes = withEnv(["COMPAT_PACKAGE=${apk}"]) {
        sh(script: 'stat -f %z "$COMPAT_PACKAGE"', returnStdout: true).trim().toLong()
    }
    writeJSON(file: result, json: [status: 'succeeded', simulated: true, result: [
        share_url: url, filename: apk.tokenize('/').last(), bytes: bytes, sha256: sha256(file: apk)
    ]])
    archiveArtifacts(artifacts: result, fingerprint: true)
    return url
}

private void record(Map build, String tool, List arguments, Map details = [:]) {
    String journal = "${build.output}/delivery-calls.json"
    List calls = fileExists(journal) ? readJSON(file: journal, returnPojo: true) : []
    calls.add([tool: tool, arguments: arguments] + details)
    writeJSON(file: journal, json: calls, pretty: 2)
}
