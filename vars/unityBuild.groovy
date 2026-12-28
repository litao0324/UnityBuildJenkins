def call(Map settings) {
    String agentLabel = settings.agentLabel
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

        stages {
            stage('Read project configuration') {
                agent { label agentLabel }
                steps {
                    script {
                        dir('pipeline-configuration') {
                            deleteDir()
                            try {
                                context.pipelineCommit = checkout(scm).GIT_COMMIT
                                Map targets = readYaml(file: 'projects/catalog.yml')
                                String project = params.PROJECT ?: targets.keySet().first()
                                String platform = params.PLATFORM ?: targets[project]?.keySet()?.first()
                                String configPath = targets[project]?.get(platform)
                                if (!configPath || !(platform in ['android', 'ios'])) {
                                    error("未接入工程与平台组合：${project} / ${platform}")
                                }
                                context.config = readYaml(file: configPath)
                                if (context.config.project != project) {
                                    error("工程配置 ${configPath} 的 project 与任务选择不一致")
                                }
                                Map platformConfig = context.config[platform]
                                if (!context.config.source?.url || !context.config.source?.projectPath ||
                                    !context.config.source?.ref || !platformConfig?.profiles) {
                                    error("工程配置缺少 source 或 ${platform} 构建配置")
                                }
                                context.platform = platform
                            } finally {
                                deleteDir()
                            }
                        }
                        request = buildRequest(context, params)
                        currentBuild.displayName = "#${env.BUILD_NUMBER} ${context.config.project} / ${context.platform} / ${request.profile}"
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
        List<String> allowedEnvironments = form.environments ?: ['Sandbox', 'Prod']
        profileOptions.appEnvironment = preset.appEnvironment ?: selection.ENV_NAME ?: allowedEnvironments.first()
        profileOptions.networkEnvironment = preset.networkEnvironment ?: selection.NET_ENV_NAME ?: allowedEnvironments.first()
        if (!(profileOptions.appEnvironment in allowedEnvironments) ||
            !(profileOptions.networkEnvironment in allowedEnvironments)) {
            error("${config.project} / ${platform} 不支持所选环境")
        }
        if (form.productionAppUsesProductionNetwork && profileOptions.appEnvironment == 'Prod') {
            profileOptions.networkEnvironment = 'Prod'
        }
    }
    List<String> exportProfiles = [profile]
    String storeSelection = selection.BUILD_APPSTORE?.toString()?.trim()
    boolean buildAppStore = storeSelection ? storeSelection.toBoolean() : form.buildAppStore == true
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
        description: platform == 'android' && form.buildDescription == true ? (selection.DESCRIBE?.trim() ?: '') : '',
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
    if (!(ref.startsWith('refs/heads/') || ref.startsWith('refs/tags/'))) {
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
