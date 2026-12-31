import com.cloudbees.groovy.cps.NonCPS
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper

// 隔离构建默认禁止交付。仅隔离调用可提供独立的交付实现。
def call(Map entry, def isolatedDelivery = null) {
    boolean testProfile = entry.containsKey('profile')
    if (!['job', 'isolated', 'revision', 'metadata', 'ios', 'profile', 'nasFailure'].containsAll(entry.keySet()) ||
        (entry.containsKey('isolated') && !(entry.isolated instanceof Boolean)) ||
        (entry.containsKey('nasFailure') && (!testProfile || !(entry.nasFailure instanceof Boolean))) ||
        (testProfile && (!(entry.profile instanceof String) || !entry.profile.trim() ||
            entry.isolated == false || isolatedDelivery != null))) {
        error('入口参数无效')
    }
    Map spec = compatibilityProfile.loadJob(entry.job, entry.profile)
    boolean isolated = testProfile || entry.isolated == true
    if (!isolated && (env.JOB_NAME != spec.job || entry.containsKey('revision') ||
        entry.containsKey('metadata') || isolatedDelivery != null)) {
        error("正式构建仅可由 ${spec.job} 按项目配置执行")
    }
    if (isolated && env.JOB_NAME == spec.job) {
        error('正式作业不能安装隔离入口')
    }
    if (testProfile) {
        boolean record = spec.deliveryMode == 'record'
        if (entry.nasFailure && (!record || !spec.delivery.nas.enabled)) {
            error('模拟 NAS 失败需要开启交付记录且项目启用 NAS')
        }
        entry = entry + [:]
        def adapter = unityAcceptance.prepareProfile(entry, entry.nasFailure == true)
        isolatedDelivery = record ? adapter : null
    }
    if (entry.containsKey('ios')) {
        if (!isolated || spec.platform != 'ios' || !(entry.ios instanceof Map) ||
            !['buildEngine', 'exportOptionsSource'].containsAll(entry.ios.keySet())) {
            error('只有 iOS 隔离入口可覆盖打包开关')
        }
        spec.ios = spec.ios + entry.ios
        compatibilityProfile.validateIos(spec)
    }
    if (entry.containsKey('metadata')) {
        if (entry.metadata != 'manifest') {
            error('隔离入口仅支持 metadata: manifest')
        }
        spec.unity = spec.unity + [metadata: 'manifest']
    }
    spec.execution = isolated ? 'isolated' : 'standard'
    spec.deliveryMode = !isolated ? 'live' : (isolatedDelivery == null ? 'skip' : 'record')
    if (isolated && isolatedDelivery == null) {
        spec.notification = [enabled: false]
        spec.delivery.each { channel, settings -> settings.enabled = false }
    }

    Map build = [
        isolated: isolated,
        deliveryMode: spec.deliveryMode,
        branch: (params.REMOTE_BRANCH_NAME ?: spec.source.defaultBranch).replaceFirst('^origin/', ''),
        version: params.VERSION_NAME,
        code: spec.platform == 'ios' ? env.BUILD_ID : params.VERSION_CODE,
        custom: params.IS_CUSTOM_VERSION == true,
        environment: params.ENV_NAME,
        network: params.NET_ENV_NAME,
        description: params.DESCRIBE,
        appStore: spec.allowAppStore && params.BUILD_APPSTORE == true,
        output: "compatibility-output/${env.BUILD_NUMBER}"
    ]
    if (spec.platform == 'android' && build.environment == 'Prod') {
        build.network = 'Prod'
    }
    node(spec.agent) {
        if (isolated) {
            ws("${pwd()}@isolated") {
                runInWorkspace(spec, build, entry.revision, isolatedDelivery)
            }
        } else {
            runInWorkspace(spec, build, null, compatibilityDelivery)
        }
    }
}

private void runInWorkspace(Map spec, Map build, String revision, def delivery) {
    String root = pwd()
    build.outputPath = "${root}/${build.output}"
    build.projectPath = "${root}/${spec.project}"
    try {
        stage('InitTask') {
            if (!(build.branch ==~ /[^\s\x00-\x1f]+/) ||
                (revision && !(revision ==~ /[a-f0-9]{40}/))) {
                error('无效的源码分支或提交')
            }
            echo "分支 ${build.branch}，构建 ${env.BUILD_ID}"
            echo "管线 profile: ${spec.profile}，执行模式: ${spec.execution}，交付模式: ${spec.deliveryMode}"
            echo "前端环境 ${build.environment}，后台环境 ${build.network}"
            if (spec.platform == 'ios' && spec.ios.buildEngine == 'shared') {
                if (fileExists(build.output)) {
                    error('构建目录已存在，请使用新的构建编号，禁止复用旧产物')
                }
                build.sharedIos = true
            } else if (build.isolated) {
                dir(build.output) { deleteDir() }
            }
        }
        stage('Pull code') {
            timeout(time: spec.source.timeout, unit: 'MINUTES') {
                build.commit = checkoutSource(spec.source, build.branch, revision, build.isolated)
            }
            if (build.isolated) {
                restoreUnityLibrary(spec, build)
            }
        }
        if (spec.platform == 'android') {
            buildAndroid(spec, build, delivery)
        } else {
            buildIos(spec, build, delivery)
        }
        stage('Print Changes') {
            build.changes = describeChanges(spec, build)
            echo build.changes
        }
        if (spec.notification.enabled) {
            stage('Notification') {
                delivery.notify(spec, build)
            }
        }
        if (build.isolated) {
            writeJSON(file: "${build.output}/build-manifest.json", pretty: 2, json: [
                project: spec.project, platform: spec.platform, profile: spec.profile,
                execution: spec.execution, deliveryMode: spec.deliveryMode,
                branch: build.branch, commit: build.commit,
                unity: spec.unity.version, versionName: build.version, versionCode: build.code,
                environment: build.environment, network: build.network, appStore: build.appStore,
                nasVerified: build.nasVerified, buildId: env.BUILD_ID
            ])
        }
    } finally {
        if (build.sharedIos || (build.isolated && spec.ios?.buildEngine != 'shared')) {
            String files = "${build.output}/*.log,${build.output}/*.json,${build.output}/unity-export.*/unity-export.json"
            if (build.isolated) files += ",${build.output}/packages/*"
            if (build.sharedIos) files += ",${build.output}/logs/**"
            archiveArtifacts(artifacts: files, allowEmptyArchive: true)
        }
    }
}

private void restoreUnityLibrary(Map spec, Map build) {
    String seed = "${env.HOME}/.jenkins/unity-ci-cache/${spec.project}/${spec.unity.version}-${spec.platform}/Library"
    String staging = "${build.output}/library-seed"
    try {
        withEnv(["COMPAT_SEED=${seed}", "COMPAT_LIBRARY=${build.projectPath}/Library", "COMPAT_STAGING=${staging}"]) {
            sh '''set -eu
                if [ -d "$COMPAT_LIBRARY" ]; then
                    echo '复用隔离工作区的 Unity Library'
                elif [ -d "$COMPAT_SEED" ]; then
                    mkdir -p "$COMPAT_STAGING"
                    cp -cR "$COMPAT_SEED" "$COMPAT_STAGING/Library"
                    mv "$COMPAT_STAGING/Library" "$COMPAT_LIBRARY"
                    echo '已恢复 Unity Library 缓存'
                else
                    echo '未找到 Unity Library 缓存，将由 Unity 导入'
                fi
            '''
        }
    } finally {
        dir(staging) { deleteDir() }
    }
}

private String checkoutSource(Map source, String branch, String revision, boolean isolated) {
    if (!isolated && !source.gitTimeout && !source.depth && !revision) {
        return git(branch: branch, credentialsId: source.credentialsId, url: source.url).GIT_COMMIT
    }
    int minutes = source.gitTimeout ?: 30
    Map remote = [credentialsId: source.credentialsId, url: source.url]
    Map options = [$class: 'CloneOption', shallow: false, noTags: false, reference: '', timeout: minutes]
    // Keep single-branch polling and shallow fetches for jobs that already use them.
    if (source.depth && !isolated && !revision) {
        if (!(source.depth instanceof Integer) || source.depth < 1 || branch.contains(':') || branch.contains('*')) {
            error('无效的浅检出深度或分支')
        }
        remote.refspec = "+refs/heads/${branch}:refs/remotes/origin/${branch}"
        options += [shallow: true, depth: source.depth, noTags: true, honorRefspec: true]
    }
    Map result = checkout(scm: [
        $class: 'GitSCM',
        branches: [[name: revision ?: "*/${branch}"]],
        userRemoteConfigs: [remote],
        extensions: [
            options,
            [$class: 'CheckoutOption', timeout: minutes]
        ]
    ], poll: !isolated, changelog: !isolated)
    return result.GIT_COMMIT
}

private void exportUnity(Map spec, Map build) {
    String target = spec.platform == 'android' ? 'Android' : 'iOS'
    String unity = "/Applications/Unity/Hub/Editor/${spec.unity.version}/Unity.app/Contents/MacOS/Unity"
    String manifestPath = ''
    String exportId = ''
    if (spec.unity.metadata == 'manifest') {
        // 每次启动 Unity 都用新目录及 ID。同一作业重试也有独立的清单位置。
        String attempt = withEnv(["COMPAT_OUTPUT=${build.outputPath}"]) {
            sh(returnStdout: true, script: '''set -eu
                mkdir -p "$COMPAT_OUTPUT"
                mktemp -d "$COMPAT_OUTPUT/unity-export.XXXXXXXXXXXXXXXX"
            ''').trim()
        }
        manifestPath = "${attempt}/unity-export.json"
        exportId = attempt.substring(attempt.lastIndexOf('/') + 1)
    }
    withEnv([
        "COMPAT_UNITY=${unity}", "COMPAT_PROJECT=${build.projectPath}", "COMPAT_TARGET=${target}",
        "COMPAT_METHOD=${spec.unity.method}", "COMPAT_CODE=${build.code}", "COMPAT_VERSION=${build.version}",
        "COMPAT_ENV=${build.environment}", "COMPAT_NETWORK=${build.network}", "COMPAT_COVER=${build.custom}",
        "COMPAT_OUTPUT=${build.outputPath}", "COMPAT_EXPORT_MANIFEST=${manifestPath}", "COMPAT_EXPORT_ID=${exportId}"
    ]) {
        sh '''set -eu
            mkdir -p "$COMPAT_OUTPUT"
            set --
            if [ -n "$COMPAT_EXPORT_MANIFEST" ]; then
                if [ -e "$COMPAT_EXPORT_MANIFEST" ] || [ -L "$COMPAT_EXPORT_MANIFEST" ]; then
                    echo 'Unity 导出清单目标已存在' >&2
                    exit 1
                fi
                set -- -exportManifest "$COMPAT_EXPORT_MANIFEST" -exportManifestId "$COMPAT_EXPORT_ID"
            fi
            "$COMPAT_UNITY" -projectPath "$COMPAT_PROJECT" -nographics -batchmode -quit \
                -buildTarget "$COMPAT_TARGET" -executeMethod "$COMPAT_METHOD" -versionCode "$COMPAT_CODE" \
                -versionName "$COMPAT_VERSION" -envName "$COMPAT_ENV" -isCover "$COMPAT_COVER" \
                -isNetProductEnv "$COMPAT_NETWORK" -logFile "$COMPAT_OUTPUT/unity.log" "$@"
        '''
    }
    if (manifestPath) {
        readExportManifest(spec, build, manifestPath, exportId)
    }
}

private void readExportManifest(Map spec, Map build, String manifestPath, String exportId) {
    if (!fileExists(manifestPath)) {
        error('Unity 导出成功退出，但没有生成本次导出清单')
    }
    def manifest = parseExportManifest(readFile(file: manifestPath, encoding: 'UTF-8'))
    if (!(manifest instanceof Map) || manifest.schemaVersion != 1) {
        error('Unity 导出清单的 schemaVersion 无效')
    }
    if (manifest.exportId != exportId) {
        error('Unity 导出清单的 exportId 不匹配')
    }
    if (manifest.platform != spec.platform) {
        error('Unity 导出清单的平台与作业不匹配')
    }

    String expectedPath = spec.platform == 'android' ? 'proj.android' : spec.ios.exportPath
    def exportPath = manifest.exportPath
    if (!(exportPath instanceof String) || exportPath != expectedPath || exportPath.contains('\\') ||
        exportPath.split('/', -1).any { it in ['', '.', '..'] }) {
        error('Unity 导出清单的目录与作业配置不匹配')
    }
    if (!(manifest.versionName instanceof String) || !manifest.versionName.trim() ||
        !(manifest.buildNumber instanceof String) || !(manifest.buildNumber ==~ /[0-9]+/) ||
        !(manifest.environment in ['Prod', 'Sandbox']) || !(manifest.network in ['Prod', 'Sandbox'])) {
        error('Unity 导出清单的版本、Build 号或环境无效')
    }
    if (spec.platform == 'ios' && manifest.buildNumber != build.code.toString()) {
        error('Unity iOS 导出清单的 Build 号与本次 BUILD_ID 不匹配')
    }

    // 在构建节点解析真实路径，避免输出目录经符号链接指到 Unity 工程外。
    withEnv(["COMPAT_PROJECT=${build.projectPath}", "COMPAT_MANIFEST_EXPORT=${exportPath}"]) {
        sh '''set -eu
            project_dir=$(cd "$COMPAT_PROJECT" && pwd -P)
            export_dir=$(cd "$project_dir/$COMPAT_MANIFEST_EXPORT" && pwd -P)
            case "$export_dir" in
                "$project_dir"/*) ;;
                *) echo 'Unity 导出目录不在工程内' >&2; exit 1 ;;
            esac
        '''
    }

    build.version = manifest.versionName
    build.code = manifest.buildNumber
    build.environment = manifest.environment
    build.network = manifest.network
    echo "Unity export ${exportId}, version ${build.version}, build ${build.code}, environment ${build.environment} / ${build.network}"
}

@NonCPS
private Object parseExportManifest(String content) {
    try {
        return new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .readValue(content, Object)
    } catch (JsonProcessingException ignored) {
        throw new IllegalArgumentException('Unity 导出清单必须是完整且无重复字段的单个 JSON 对象')
    }
}

private void buildAndroid(Map spec, Map build, def delivery) {
    stage('Export Android Project') {
        exportUnity(spec, build)
    }
    if (spec.unity.metadata != 'manifest') {
        stage('Get VersionName') {
            dir(spec.project) {
                List lines = readFile('proj.android/launcher/build.gradle').readLines().collect { it.trim() }
                String version = lines.find { it.startsWith('versionName ') }
                String code = lines.find { it.startsWith('versionCode ') }
                if (!version || !code) {
                    error('Gradle 导出缺少 versionName 或 versionCode')
                }
                build.version = version.substring('versionName '.length()).trim().replaceAll(/['"]/, '').tokenize().first()
                build.code = code.substring('versionCode '.length()).trim().tokenize().first()
            }
            echo "Version Name: ${build.version}, Version Code: ${build.code}"
        }
        stage('Get EnvName') {
            readEnvironments(spec, build)
        }
    }
    String gradle = tool(name: spec.android.gradle, type: 'hudson.plugins.gradle.GradleInstallation')
    compatibilityAndroid.gradle(spec.project, gradle)
    Map packages = compatibilityAndroid.packages(spec.project, build)
    stage('GetSize') {
        build.apkSize = compatibilityAndroid.size(packages.apk.source)
        build.aabSize = compatibilityAndroid.size(packages.aab.source)
    }
    stage('ArchiveArtifacts') {
        Map archive = [:]
        packages.each { kind, item ->
            compatibilityAndroid.copyPackage(item.source, item.named)
            archive[item.named.tokenize('/').last()] = item.named
        }
        compatibilityDelivery.archivePackages(spec, build, archive)
        if (spec.delivery.fileTool.enabled) {
            packages.each { kind, item ->
                delivery.file(spec, build, item.named)
            }
        }
        build.packageName = packages.apk.named.tokenize('/').last()
    }
    if (spec.delivery.firebaseSymbols.enabled) {
        stage('Modify Firebase Symbol Config') {
            delivery.firebase(spec, build)
        }
    }
    if (spec.delivery.nas.enabled) {
        stage('Upload APK to NAS') {
            build.nasVerified = false
            def upload = {
                timeout(time: 65, unit: 'MINUTES') {
                    build.shareUrl = delivery.nas(spec, build, packages.apk.named)
                    build.nasVerified = true
                }
            }
            if (spec.delivery.nas.onFailure == 'unstable') {
                catchError(buildResult: 'UNSTABLE', stageResult: 'FAILURE', catchInterruptions: false) {
                    upload()
                }
            } else {
                upload()
            }
        }
    }
}

private void buildIos(Map spec, Map build, def delivery) {
    String exportPath = "${spec.project}/${spec.ios.exportPath}"
    if (build.sharedIos) {
        stage('Prepare iOS') {
            compatibilityIos.prepareShared(spec, build)
        }
    }
    stage('Clean Previous Export') {
        dir(exportPath) { deleteDir() }
    }
    stage('Export iOS Project') {
        exportUnity(spec, build)
    }
    if (spec.unity.metadata != 'manifest') {
        stage('Get VersionName') {
            dir(exportPath) {
                withEnv(["COMPAT_INFO_PLIST=${spec.ios.infoPlist}"]) {
                    build.version = sh(script: '''/usr/libexec/PlistBuddy -c 'Print :CFBundleShortVersionString' "$COMPAT_INFO_PLIST"''',
                        returnStdout: true).trim()
                }
            }
        }
        stage('Get EnvName') {
            readEnvironments(spec, build)
        }
    }
    if (build.sharedIos) {
        stage('Verify Unity metadata') {
            compatibilityIos.verifyUnity(spec, build)
        }
    }
    stage('Pos install') {
        dir(exportPath) {
            withEnv(["COMPAT_POD=${spec.ios.pod}", 'LANG=en_US.UTF-8']) {
                sh '"$COMPAT_POD" install'
            }
            compatibilityIos.prepareSymbolPhases(spec.ios, build)
        }
    }
    Map packages = compatibilityIos.packageProject(spec, build)
    stage('ArchiveArtifacts') {
        compatibilityIos.verifyPackages(packages)
        if (packages.appStore && spec.delivery.testFlight.enabled) {
            delivery.testFlight(spec, build, packages.appStore)
            build.testFlightDelivered = true
        }
        compatibilityIos.renameAdHoc(packages)
        Map archive = [(packages.named.tokenize('/').last()): packages.named]
        if (packages.appStore) {
            archive["AppStore-${spec.ios.ipaBaseName}.ipa".toString()] = packages.appStore
        }
        compatibilityDelivery.archivePackages(spec, build, archive)
        if (spec.delivery.fileTool.enabled) {
            delivery.file(spec, build, packages.named)
        }
        build.packageName = packages.notificationName
    }
}

private void readEnvironments(Map spec, Map build) {
    dir(spec.project) {
        String setting = readFile('Assets/Editor/Env.txt').trim()
        if (!(setting ==~ /[01]{2}/)) {
            error('Assets/Editor/Env.txt 必须是 00、01、10 或 11')
        }
        build.environment = setting[0] == '1' ? 'Prod' : 'Sandbox'
        build.network = setting[1] == '1' ? 'Prod' : 'Sandbox'
    }
    echo "Env Name: ${build.environment}, Net Env Name: ${build.network}"
}

private String describeChanges(Map spec, Map build) {
    String prefix = ''
    if (spec.delivery.nas.enabled) {
        prefix = !build.nasVerified ? '⚠️ 成都 NAS APK 上传或校验失败，请使用上方公网或北京内网链接下载。\n' :
            build.shareUrl ? "成都内网apk链接：${build.shareUrl}\n" :
                '成都 NAS APK 已上传并校验，可从共享文件夹获取；分享链接暂不可用。\n'
    }
    String header = spec.notification.changeHeader ?:
        (spec.delivery.nas.enabled ? '🧩Last Change:' : spec.platform == 'ios' ? '🀄Last Change:' : '🔠Last Change:')
    String changes = ''
    for (def changeSet : currentBuild.changeSets) {
        changeSet.items.eachWithIndex { item, index ->
            changes += "${index + 1}. ${item.msg}\n"
        }
    }
    if (!changes) {
        changes = '无内容改动。\n'
    }
    String environments = "\n🌏\n当前前端环境为： ${build.environment}\n当前后台环境为： ${build.network}\n"
    String iosDelivery = build.testFlightDelivered ? '已上传testflight。' :
        (build.appStore ? '已生成 Ad Hoc 和 App Store 包。' : '本次只构建Adhoc包。')
    String delivery = spec.platform == 'ios' ? iosDelivery :
        "\n💻\n当前APK大小为： ${build.apkSize}MB\n当前AAB大小为： ${build.aabSize}MB\n"
    String note = build.description?.trim()
    return prefix + header + '\n' + changes + environments + delivery + (note ? "\n\n❗❗❗  ${note} ❗❗❗\n" : '')
}
