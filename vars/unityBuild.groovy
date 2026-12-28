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
                                context.branches = projectBranches(context.config.source)
                            } finally {
                                deleteDir()
                            }
                        }
                        context.platform = platform
                        currentBuild.displayName = "#${env.BUILD_NUMBER} ${context.config.project} / ${platform}"
                    }
                }
            }

            stage('Choose project parameters') {
                steps {
                    script {
                        Map platformConfig = context.config[context.platform]
                        Map selection = input(
                            id: 'unity-build-options',
                            message: "填写 ${context.config.project} / ${context.platform} 构建参数",
                            ok: '开始打包',
                            parameters: projectParameters(context.platform, platformConfig, context.branches)
                        )
                        request = buildRequest(context, selection)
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

private List<String> projectBranches(Map source) {
    String remoteRefs = ''
    withEnv(["UNITY_CI_GIT_URL=${source.url}"]) {
        if (source.credentialsId && (source.url.startsWith('ssh://') || source.url.startsWith('git@'))) {
            sshagent(credentials: [source.credentialsId]) {
                remoteRefs = readRemoteBranches()
            }
        } else if (!source.credentialsId) {
            remoteRefs = readRemoteBranches()
        }
    }
    List<String> branches = remoteRefs.readLines().collect { it.split('\t', 2).last() }
        .findAll { it.startsWith('refs/heads/') }.sort()
    return ([source.ref] + branches).unique()
}

private String readRemoteBranches() {
    sh(label: 'List project branches', returnStdout: true, script: '''
        set +x
        export GIT_TERMINAL_PROMPT=0
        export GIT_SSH_COMMAND='ssh -o BatchMode=yes -o StrictHostKeyChecking=yes -o ConnectTimeout=10 -o ServerAliveInterval=5 -o ServerAliveCountMax=2'
        git ls-remote --heads -- "$UNITY_CI_GIT_URL" || true
    ''')
}

private List projectParameters(String platform, Map config, List<String> branches) {
    Map form = config.form ?: [:]
    List<String> environments = form.environments ?: ['Sandbox', 'Prod']
    List<String> profiles = config.profiles.keySet().toList()
    List fields = [
        choice(name: 'PROFILE', choices: profiles, description: '构建预设。sandbox 固定使用 Sandbox 环境。'),
        choice(name: 'REMOTE_BRANCH_NAME', choices: branches, description: '选择项目 Git 分支。'),
        string(name: 'REF', defaultValue: '', description: '可手动指定分支、标签或提交 SHA，优先于上方分支。'),
        booleanParam(name: 'IS_CUSTOM_VERSION', defaultValue: false,
                     description: '覆盖源码中的版本和环境。sandbox 会自动覆盖。'),
        string(name: 'VERSION_NAME', defaultValue: form.versionName ?: '1.0.0',
               description: '开启版本覆盖时使用的版本名。'),
        string(name: 'VERSION_CODE', defaultValue: form.versionCode ?: '',
               description: platform == 'android' ? '开启版本覆盖时使用的版本号。' : '可选构建号，留空沿用源码中的 iOS 构建号。'),
        choice(name: 'ENV_NAME', choices: environments, description: '包体环境。开启版本覆盖时生效。'),
        choice(name: 'NET_ENV_NAME', choices: environments, description: '网络环境。开启版本覆盖时生效。')
    ]
    if (platform == 'android') {
        fields.add(text(name: 'DESCRIBE', defaultValue: '', description: '构建备注，随构建清单归档。'))
    }
    if (platform == 'ios' && config.profiles.containsKey('app-store')) {
        fields.add(booleanParam(name: 'BUILD_APPSTORE', defaultValue: form.buildAppStore == true,
                                description: '在 Ad Hoc 之外额外导出 App Store IPA。只归档到 Jenkins。'))
    }
    return fields
}

private Map buildRequest(Map context, Map selection) {
    String platform = context.platform
    Map config = context.config
    Map platformConfig = config[platform]
    String profile = selection.PROFILE
    Map preset = platformConfig.profiles[profile]
    if (!preset) {
        error("${config.project} / ${platform} 未配置 PROFILE：${profile}")
    }
    boolean override = preset.override == true || selection.IS_CUSTOM_VERSION == true
    Map profileOptions = preset + [override: override]
    if (override) {
        profileOptions.appEnvironment = preset.appEnvironment ?: selection.ENV_NAME
        profileOptions.networkEnvironment = preset.networkEnvironment ?: selection.NET_ENV_NAME
        if (platformConfig.form?.productionAppUsesProductionNetwork && profileOptions.appEnvironment == 'Prod') {
            profileOptions.networkEnvironment = 'Prod'
        }
    }
    List<String> exportProfiles = [profile]
    if (platform == 'ios' && selection.BUILD_APPSTORE == true && profile != 'app-store' &&
        platformConfig.profiles.containsKey('app-store')) {
        exportProfiles.add('app-store')
    }
    return [
        config: config,
        ref: selection.REF?.trim() ?: selection.REMOTE_BRANCH_NAME,
        pipelineCommit: context.pipelineCommit,
        buildNumber: env.BUILD_NUMBER,
        profile: profile,
        profileOptions: profileOptions,
        versionName: override ? (selection.VERSION_NAME?.trim() ?: '') : '',
        versionCode: (override || platform == 'ios') ? (selection.VERSION_CODE?.trim() ?: '') : '',
        description: selection.DESCRIBE?.trim() ?: '',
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
