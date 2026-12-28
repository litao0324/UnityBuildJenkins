def call(Map settings) {
    String agentLabel = settings.agentLabel
    Map targets = settings.targets ?: [:]
    String fixedPlatform = settings.platform ?: 'android'
    List<String> projectChoices = targets ? targets.keySet().toList() : ['默认工程']
    List<String> platformChoices = targets ? ['android', 'ios'] : [fixedPlatform]
    Map context = [:]
    Map request = [:]

    pipeline {
        agent none

        options {
            skipDefaultCheckout()
            disableConcurrentBuilds()
            timestamps()
            timeout(time: 90, unit: 'MINUTES')
        }

        parameters {
            choice(name: 'PROJECT', choices: projectChoices, description: '选择要打包的 Unity 工程。')
            choice(name: 'PLATFORM', choices: platformChoices, description: '选择平台。ArrowOut 当前接入 iOS。')
            choice(name: 'PROFILE', choices: ['source', 'sandbox', 'app-store'],
                   description: 'source 使用项目默认设置。sandbox 固定 Sandbox。app-store 仅适用于 iOS。')
            string(name: 'REMOTE_BRANCH_NAME', defaultValue: '',
                   description: '游戏源码分支。留空由工程配置决定。HexaSort 默认 CI_MASTER，ArrowOut iOS 默认 ox150。')
            string(name: 'REF', defaultValue: '',
                   description: '可填分支、完整 Git tag ref 或提交 SHA，优先于 REMOTE_BRANCH_NAME。')
            booleanParam(name: 'IS_CUSTOM_VERSION', defaultValue: false,
                         description: '勾选后覆盖源码中的版本和环境。sandbox 会自动覆盖。')
            string(name: 'VERSION_NAME', defaultValue: '',
                   description: '开启覆盖后使用。留空使用项目表单默认值。')
            string(name: 'VERSION_CODE', defaultValue: '',
                   description: 'Android 覆盖时留空使用项目默认值。iOS 留空沿用源码构建号。')
            choice(name: 'ENV_NAME', choices: ['Sandbox', 'Prod'], description: '包体环境，开启覆盖时生效。')
            choice(name: 'NET_ENV_NAME', choices: ['Sandbox', 'Prod'], description: '网络环境，开启覆盖时生效。')
            text(name: 'DESCRIBE', defaultValue: '', description: '仅 Android 生效。构建备注随清单归档。')
            booleanParam(name: 'BUILD_APPSTORE', defaultValue: true,
                         description: '仅 iOS 生效。在 Ad Hoc 之外额外导出 App Store IPA，归档到 Jenkins。')
        }

        stages {
            stage('Read project configuration') {
                agent { label agentLabel }
                steps {
                    script {
                        String project = params.PROJECT ?: projectChoices.first()
                        String platform = targets ? (params.PLATFORM ?: platformChoices.first()) : fixedPlatform
                        if (!(platform in ['android', 'ios'])) {
                            error("不支持的构建平台：${platform}")
                        }
                        String configPath = targets ? targets[project]?.get(platform) : settings.config
                        if (!configPath) {
                            error("未接入工程与平台组合：${project} / ${platform}")
                        }

                        dir('pipeline-configuration') {
                            deleteDir()
                            try {
                                context.pipelineCommit = checkout(scm).GIT_COMMIT
                                context.config = readYaml(file: configPath)
                                if (targets && context.config.project != project) {
                                    error("工程配置 ${configPath} 的 project 与任务选择不一致")
                                }
                                Map platformConfig = context.config[platform]
                                if (!context.config.source?.url || !context.config.source?.projectPath ||
                                    !context.config.source?.ref || !platformConfig?.profiles) {
                                    error("工程配置缺少 source 或 ${platform} 构建配置")
                                }
                            } finally {
                                deleteDir()
                            }
                        }
                        context.platform = platform
                        request = buildRequest(context, params)
                        currentBuild.displayName = "#${env.BUILD_NUMBER} ${context.config.project} / ${platform} / ${request.profile}"
                    }
                }
            }

            stage('Build and archive') {
                agent { label agentLabel }
                stages {
                    stage('Check out project') {
                        steps {
                            deleteDir()
                            script {
                                request.commit = checkoutProject(context.config.source, request.ref)
                                if (context.platform == 'android') {
                                    env.UNITY_CI_GRADLE_HOME = tool(
                                        name: context.config.android.gradleTool,
                                        type: 'hudson.plugins.gradle.GradleInstallation'
                                    )
                                }
                                writeJSON(file: 'build-input.json', json: request)
                                writeFile(file: 'build_common.py', text: libraryResource('unityci/build_common.py'))
                                String runner = "${context.platform}_build.py"
                                writeFile(file: runner, text: libraryResource("unityci/${runner}"))
                                runPlatform(context.platform, 'preflight')
                            }
                        }
                    }
                    stage('Export Unity project') {
                        steps {
                            script { runPlatform(context.platform, 'export_project') }
                        }
                    }
                    stage('Package application') {
                        steps {
                            script { runPlatform(context.platform, 'package_project') }
                        }
                    }
                    stage('Verify and archive') {
                        steps {
                            script { runPlatform(context.platform, 'collect') }
                            archiveArtifacts(artifacts: 'output/*.apk,output/*.aab,output/*.ipa,output/symbols.zip,output/manifest.json',
                                             onlyIfSuccessful: true)
                        }
                    }
                }
                post {
                    always {
                        archiveArtifacts(artifacts: 'output/logs/*.log', allowEmptyArchive: true)
                    }
                    cleanup {
                        deleteDir()
                    }
                }
            }
        }
    }
}

private Map buildRequest(Map context, Map selection) {
    String platform = context.platform
    Map config = context.config
    Map platformConfig = config[platform]
    Map form = platformConfig.form ?: [:]
    String profile = selection.PROFILE ?: 'source'
    Map preset = platformConfig.profiles[profile]
    if (!preset) {
        error("${config.project} / ${platform} 未配置 PROFILE：${profile}")
    }
    boolean override = preset.override == true || selection.IS_CUSTOM_VERSION == true
    Map profileOptions = preset + [override: override]
    if (override) {
        profileOptions.appEnvironment = preset.appEnvironment ?: selection.ENV_NAME
        profileOptions.networkEnvironment = preset.networkEnvironment ?: selection.NET_ENV_NAME
        List<String> allowedEnvironments = form.environments ?: ['Sandbox', 'Prod']
        if (!(profileOptions.appEnvironment in allowedEnvironments) ||
            !(profileOptions.networkEnvironment in allowedEnvironments)) {
            error("${config.project} / ${platform} 不支持所选环境")
        }
        if (form.productionAppUsesProductionNetwork && profileOptions.appEnvironment == 'Prod') {
            profileOptions.networkEnvironment = 'Prod'
        }
    }
    List<String> exportProfiles = [profile]
    boolean buildAppStore = selection.containsKey('BUILD_APPSTORE') ? selection.BUILD_APPSTORE == true : form.buildAppStore == true
    if (platform == 'ios' && buildAppStore && profile != 'app-store' &&
        platformConfig.profiles.containsKey('app-store')) {
        exportProfiles.add('app-store')
    }
    String versionCode = selection.VERSION_CODE?.trim() ?: ''
    if (platform == 'android') {
        versionCode = override ? (versionCode ?: form.versionCode ?: '') : ''
    }
    return [
        config: config,
        ref: selection.REF?.trim() ?: selection.REMOTE_BRANCH_NAME?.trim() ?: config.source.ref,
        pipelineCommit: context.pipelineCommit,
        buildNumber: env.BUILD_NUMBER,
        profile: profile,
        profileOptions: profileOptions,
        versionName: override ? (selection.VERSION_NAME?.trim() ?: form.versionName ?: '') : '',
        versionCode: versionCode,
        description: platform == 'android' ? (selection.DESCRIBE?.trim() ?: '') : '',
        exportProfiles: exportProfiles
    ]
}

private String checkoutProject(Map source, String requestedRef) {
    String ref = checkoutRef(requestedRef)
    Map remote = [url: source.url]
    if (source.credentialsId) {
        remote.credentialsId = source.credentialsId
    }
    Map clone = [$class: 'CloneOption', timeout: 30]
    if (source.reference) {
        clone.reference = source.reference
    }
    Map revision
    dir('source') {
        timeout(time: 40, unit: 'MINUTES') {
            revision = checkout(
                changelog: false,
                poll: false,
                scm: [
                    $class: 'GitSCM',
                    branches: [[name: ref]],
                    userRemoteConfigs: [remote],
                    extensions: [clone, [$class: 'CheckoutOption', timeout: 30]]
                ]
            )
        }
    }
    return revision.GIT_COMMIT
}

private String checkoutRef(String value) {
    if (value ==~ /[0-9a-fA-F]{40}/) {
        return value
    }
    String ref = value
    if (ref.startsWith('origin/')) {
        ref = ref.substring('origin/'.length())
    }
    if (!ref.startsWith('refs/')) {
        ref = "refs/heads/${ref}"
    }
    if (!(ref ==~ /refs\/(heads|tags)\/[a-zA-Z0-9._\/-]+/)) {
        error("无效的 Git ref：${value}")
    }
    withEnv(["UNITY_CI_REF=${ref}"]) {
        sh(label: 'Validate source ref', script: 'git check-ref-format "$UNITY_CI_REF"')
    }
    return ref.replaceFirst('^refs/heads/', 'refs/remotes/origin/')
}

private void runPlatform(String platform, String phase) {
    withEnv(["UNITY_CI_PLATFORM=${platform}", "UNITY_CI_PHASE=${phase}"]) {
        sh(label: phase, script: '''
            set -eu
            set -- "$UNITY_CI_PHASE" --input build-input.json --source source --output output
            if [ "$UNITY_CI_PLATFORM" = android ]; then
                set -- "$@" --gradle "$UNITY_CI_GRADLE_HOME/bin/gradle"
            fi
            python3 "$UNITY_CI_PLATFORM"_build.py "$@"
        ''')
    }
}
