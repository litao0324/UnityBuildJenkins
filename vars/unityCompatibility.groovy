def call(Map entry) {
    String id = entry.job
    if (!(id ==~ /[a-z][a-z0-9-]+/)) {
        error('无效的兼容作业配置名')
    }
    Map spec = readYaml(text: libraryResource("unityci/compatibility/jobs/${id}.yml"))
    boolean test = entry.test == true
    String expectedJob = spec.job + (test ? '_Test' : '')
    if (env.JOB_NAME != expectedJob || (!test && (entry.librarySeed || entry.revision || entry.nasFailure))) {
        error("此入口仅可由 ${expectedJob} 使用")
    }

    Map build = [
        test: test,
        nasFailure: entry.nasFailure == true,
        branch: (params.REMOTE_BRANCH_NAME ?: spec.source.defaultBranch).replaceFirst('^origin/', ''),
        version: params.VERSION_NAME,
        code: spec.platform == 'ios' ? env.BUILD_ID : params.VERSION_CODE,
        custom: params.IS_CUSTOM_VERSION == true,
        environment: params.ENV_NAME,
        network: params.NET_ENV_NAME,
        description: params.DESCRIBE,
        appStore: params.BUILD_APPSTORE == true,
        output: "compatibility-output/${env.BUILD_NUMBER}"
    ]
    if (spec.platform == 'android' && build.environment == 'Prod') {
        build.network = 'Prod'
    }
    node(spec.agent) {
        String root = pwd()
        build.outputPath = "${root}/${build.output}"
        build.projectPath = "${root}/${spec.project}"
        try {
            stage('InitTask') {
                if (!(build.branch ==~ /[^\s\x00-\x1f]+/) ||
                    (entry.revision && !(entry.revision ==~ /[a-f0-9]{40}/))) {
                    error('无效的源码分支或提交')
                }
                echo "分支 ${build.branch}，构建 ${env.BUILD_ID}"
                echo "前端环境 ${build.environment}，后台环境 ${build.network}"
                if (test) {
                    dir(build.output) { deleteDir() }
                }
            }
            stage('Pull code') {
                timeout(time: spec.source.timeout, unit: 'MINUTES') {
                    build.commit = checkoutSource(spec.source, build.branch, entry.revision)
                }
                if (test && entry.librarySeed) {
                    withEnv(["COMPAT_SEED=${entry.librarySeed}", "COMPAT_LIBRARY=${build.projectPath}/Library"]) {
                        sh '''set -eu
                            if [ ! -d "$COMPAT_LIBRARY" ]; then
                                test -d "$COMPAT_SEED"
                                cp -cR "$COMPAT_SEED" "$COMPAT_LIBRARY"
                            fi
                        '''
                    }
                }
            }
            if (spec.platform == 'android') {
                buildAndroid(spec, build)
            } else {
                buildIos(spec, build)
            }
            stage('Print Changes') {
                build.changes = describeChanges(spec, build)
                echo build.changes
            }
            stage('Notification') {
                compatibilityDelivery.notify(spec, build)
            }
            if (test) {
                writeJSON(file: "${build.output}/build-manifest.json", pretty: 2, json: [
                    project: spec.project, platform: spec.platform, branch: build.branch, commit: build.commit,
                    unity: spec.unity.version, versionName: build.version, versionCode: build.code,
                    environment: build.environment, network: build.network, appStore: build.appStore,
                    nasVerified: build.nasVerified, buildId: env.BUILD_ID
                ])
            }
        } finally {
            if (test) {
                archiveArtifacts(artifacts: "${build.output}/*.log,${build.output}/*.json,${build.output}/packages/*", allowEmptyArchive: true)
            }
        }
    }
}

private String checkoutSource(Map source, String branch, String revision) {
    if (!source.gitTimeout && !revision) {
        return git(branch: branch, credentialsId: source.credentialsId, url: source.url).GIT_COMMIT
    }
    int minutes = source.gitTimeout ?: 30
    Map result = checkout(scm: [
        $class: 'GitSCM',
        branches: [[name: revision ?: "*/${branch}"]],
        userRemoteConfigs: [[credentialsId: source.credentialsId, url: source.url]],
        extensions: [
            [$class: 'CloneOption', shallow: false, noTags: false, reference: '', timeout: minutes],
            [$class: 'CheckoutOption', timeout: minutes]
        ]
    ], poll: true, changelog: true)
    return result.GIT_COMMIT
}

private void exportUnity(Map spec, Map build) {
    String target = spec.platform == 'android' ? 'Android' : 'iOS'
    String unity = "/Applications/Unity/Hub/Editor/${spec.unity.version}/Unity.app/Contents/MacOS/Unity"
    withEnv([
        "COMPAT_UNITY=${unity}", "COMPAT_PROJECT=${build.projectPath}", "COMPAT_TARGET=${target}",
        "COMPAT_METHOD=${spec.unity.method}", "COMPAT_CODE=${build.code}", "COMPAT_VERSION=${build.version}",
        "COMPAT_ENV=${build.environment}", "COMPAT_NETWORK=${build.network}", "COMPAT_COVER=${build.custom}",
        "COMPAT_OUTPUT=${build.outputPath}"
    ]) {
        sh '''set -eu
            mkdir -p "$COMPAT_OUTPUT"
            "$COMPAT_UNITY" -projectPath "$COMPAT_PROJECT" -nographics -batchmode -quit \
                -buildTarget "$COMPAT_TARGET" -executeMethod "$COMPAT_METHOD" -versionCode "$COMPAT_CODE" \
                -versionName "$COMPAT_VERSION" -envName "$COMPAT_ENV" -isCover "$COMPAT_COVER" \
                -isNetProductEnv "$COMPAT_NETWORK" -logFile "$COMPAT_OUTPUT/unity.log"
        '''
    }
}

private void buildAndroid(Map spec, Map build) {
    stage('Export Android Project') {
        exportUnity(spec, build)
    }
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
    String gradle = tool(name: spec.android.gradle, type: 'hudson.plugins.gradle.GradleInstallation')
    compatibilityAndroid.gradle(spec.project, gradle)
    Map packages = compatibilityAndroid.packages(spec.project, build)
    stage('GetSize') {
        build.apkSize = compatibilityAndroid.size(packages.apk.source)
        build.aabSize = compatibilityAndroid.size(packages.aab.source)
    }
    stage('ArchiveArtifacts') {
        packages.each { kind, item ->
            compatibilityAndroid.copyPackage(item.source, item.named)
        }
        packages.each { kind, item ->
            compatibilityDelivery.file(spec, build, item.named)
        }
        build.packageName = packages.apk.named.tokenize('/').last()
    }
    if (spec.android.firebaseSymbolConfig) {
        stage('Modify Firebase Symbol Config') {
            compatibilityDelivery.firebase(spec, build)
        }
    }
    if (spec.android.nas) {
        stage('Upload APK to NAS') {
            build.nasVerified = false
            catchError(buildResult: 'UNSTABLE', stageResult: 'FAILURE', catchInterruptions: false) {
                timeout(time: 65, unit: 'MINUTES') {
                    build.shareUrl = compatibilityDelivery.nas(spec, build, packages.apk.named)
                    build.nasVerified = true
                }
            }
        }
    }
}

private void buildIos(Map spec, Map build) {
    stage('Clean Previous Export') {
        dir("${spec.project}/proj.ios") { deleteDir() }
    }
    stage('Export iOS Project') {
        exportUnity(spec, build)
    }
    stage('Get VersionName') {
        dir("${spec.project}/proj.ios") {
            build.version = sh(script: "/usr/libexec/PlistBuddy -c 'Print :CFBundleShortVersionString' Info.plist",
                returnStdout: true).trim()
        }
    }
    stage('Get EnvName') {
        readEnvironments(spec, build)
    }
    stage('Pos install') {
        dir("${spec.project}/proj.ios") {
            withEnv(["COMPAT_POD=${spec.ios.pod}", 'LANG=en_US.UTF-8']) {
                sh '"$COMPAT_POD" install'
            }
        }
    }
    String exportRoot = build.test ? "${build.outputPath}/ios-export" : "${env.HOME}/Desktop/AutoArrowOut"
    stage('Build iOS') {
        dir(spec.project) {
            String executable = spec.ios.buildScript
            if (build.test) {
                // Rebase only the output directory in a workspace copy. Keep HOME for Apple signing.
                String original = readFile(executable)
                String location = 'OUTPUT_ROOT="${HOME}/Desktop/AutoArrowOut"'
                if (original.readLines().count { it == location } != 1) {
                    error('AutoBuild.sh 的输出路径已变化，无法安全隔离此分支的导出')
                }
                executable = '.jenkins-autobuild-test.sh'
                writeFile(file: executable, text: original.replace(location, 'OUTPUT_ROOT="${COMPAT_IOS_EXPORT_ROOT:?}"'))
            }
            withEnv(["COMPAT_IOS_EXPORT_ROOT=${exportRoot}", "COMPAT_IOS_SCRIPT=${executable}",
                     "COMPAT_VERSION=${build.version}", "COMPAT_CODE=${build.code}",
                     "COMPAT_BUILD_TYPE=${build.appStore ? 'Both' : 'AdHoc'}"]) {
                sh '''set -eu
                    chmod +x "./$COMPAT_IOS_SCRIPT"
                    "./$COMPAT_IOS_SCRIPT" "$COMPAT_VERSION" "$COMPAT_CODE" "$COMPAT_BUILD_TYPE"
                '''
            }
        }
    }
    stage('ArchiveArtifacts') {
        if (build.appStore) {
            compatibilityDelivery.testFlight(spec, build, "${exportRoot}/AppStore/ArrowCrush.ipa")
        }
        String suffix = "${build.version}-${build.code}-${env.BUILD_ID}-release.ipa"
        String renamed = "${exportRoot}/AdHoc/ArrowCrush-${suffix}"
        withEnv(["COMPAT_IPA=${exportRoot}/AdHoc/ArrowCrush.ipa", "COMPAT_NAMED_IPA=${renamed}"]) {
            sh 'mv "$COMPAT_IPA" "$COMPAT_NAMED_IPA"'
        }
        compatibilityDelivery.file(spec, build, renamed)
        build.packageName = "${spec.project}-${suffix}"
    }
}

private void readEnvironments(Map spec, Map build) {
    dir(spec.project) {
        int setting = readFile('Assets/Editor/Env.txt').trim().toInteger()
        build.environment = setting >= 10 ? 'Prod' : 'Sandbox'
        build.network = setting >= 1 ? 'Prod' : 'Sandbox'
    }
    echo "Env Name: ${build.environment}, Net Env Name: ${build.network}"
}

private String describeChanges(Map spec, Map build) {
    String prefix = ''
    if (spec.android?.nas) {
        prefix = !build.nasVerified ? '⚠️ 成都 NAS APK 上传或校验失败，请使用上方公网或北京内网链接下载。\n' :
            build.shareUrl ? "成都内网apk链接：${build.shareUrl}\n" :
                '成都 NAS APK 已上传并校验，可从共享文件夹获取；分享链接暂不可用。\n'
    }
    String header = spec.android?.nas ? '🧩Last Change:' : spec.platform == 'ios' ? '🀄Last Change:' : '🔠Last Change:'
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
    String delivery = spec.platform == 'ios' ? (build.appStore ? '已上传testflight。' : '本次只构建Adhoc包。') :
        "\n💻\n当前APK大小为： ${build.apkSize}MB\n当前AAB大小为： ${build.aabSize}MB\n"
    String note = build.description?.trim()
    return prefix + header + '\n' + changes + environments + delivery + (note ? "\n\n❗❗❗  ${note} ❗❗❗\n" : '')
}
