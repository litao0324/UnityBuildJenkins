def call(Map settings) {
    String agentLabel = settings.agentLabel
    Map targets = settings.targets ?: [:]
    String fixedPlatform = settings.platform ?: 'android'
    List<String> projectChoices = targets ? targets.keySet().toList() : ['默认工程']
    List<String> platformChoices = targets ? ['android', 'ios'] : [fixedPlatform]
    List<String> profileChoices = settings.profiles ?: ['source', 'sandbox', 'app-store']

    pipeline {
        agent { label agentLabel }

        options {
            skipDefaultCheckout()
            disableConcurrentBuilds()
            timestamps()
            timeout(time: 90, unit: 'MINUTES')
        }

        parameters {
            choice(name: 'PROJECT', choices: projectChoices, description: '选择要打包的 Unity 工程。')
            choice(name: 'PLATFORM', choices: platformChoices, description: '选择目标平台。支持的平台由项目配置决定。')
            choice(name: 'PROFILE', choices: profileChoices, description: 'source 使用项目默认设置。sandbox 覆盖版本并使用 Sandbox。app-store 用于 iOS 导出。')
            string(name: 'REF', defaultValue: '', description: 'Git 分支、完整 refs/tags/… 或 40 位提交 SHA。留空使用项目配置。')
            string(name: 'VERSION_NAME', defaultValue: '', description: '使用覆盖配置时填写应用版本名。')
            string(name: 'VERSION_CODE', defaultValue: '', description: '使用覆盖配置时填写构建号。iOS 也支持单独指定构建号。')
        }

        stages {
            stage('Read project configuration') {
                steps {
                    deleteDir()
                    script {
                        String project = params.PROJECT ?: projectChoices.first()
                        String platform = targets ? (params.PLATFORM ?: platformChoices.first()) : fixedPlatform
                        if (!(platform in ['android', 'ios'])) {
                            error("不支持的构建平台：${platform}")
                        }
                        String configPath = settings.config
                        if (targets) {
                            configPath = targets[project]?.get(platform)
                            if (!configPath) {
                                error("未接入工程与平台组合：${project} / ${platform}")
                            }
                        }
                        Map config
                        Map pipelineCheckout
                        dir('pipeline') {
                            pipelineCheckout = checkout scm
                            config = readYaml(file: configPath)
                        }
                        if (targets && config.project != project) {
                            error("工程配置 ${configPath} 的 project 与任务选择不一致")
                        }
                        Map platformConfig = config[platform]
                        if (!config.source?.url || !config.source?.projectPath || !platformConfig) {
                            error("项目配置需要 source.url、source.projectPath 和 ${platform} 配置")
                        }
                        String profile = params.PROFILE?.trim() ?: profileChoices.first()
                        if (!platformConfig.profiles?.containsKey(profile)) {
                            error("${config.project} / ${platform} 未配置 PROFILE：${profile}")
                        }

                        env.UNITY_CI_PLATFORM = platform
                        currentBuild.displayName = "#${env.BUILD_NUMBER} ${config.project} / ${platform} / ${profile}"
                        String requestedRef = params.REF?.trim() ?: config.source.ref
                        String ref = checkoutRef(requestedRef)
                        List<Map> remote = [[url: config.source.url]]
                        if (config.source.credentialsId) {
                            remote[0].credentialsId = config.source.credentialsId
                        }
                        Map clone = [$class: 'CloneOption', timeout: 30]
                        if (config.source.reference) {
                            clone.reference = config.source.reference
                        }
                        Map sourceCheckout
                        dir('source') {
                            timeout(time: 40, unit: 'MINUTES') {
                                sourceCheckout = checkout(
                                    changelog: false,
                                    poll: false,
                                    scm: [
                                        $class: 'GitSCM',
                                        branches: [[name: ref]],
                                        userRemoteConfigs: remote,
                                        extensions: [clone, [$class: 'CheckoutOption', timeout: 30]]
                                    ]
                                )
                            }
                        }
                        if (platform == 'android') {
                            env.UNITY_CI_GRADLE_HOME = tool(
                                name: platformConfig.gradleTool,
                                type: 'hudson.plugins.gradle.GradleInstallation'
                            )
                        }
                        writeJSON(file: 'build-input.json', json: [
                            config: config,
                            ref: requestedRef,
                            commit: sourceCheckout.GIT_COMMIT,
                            pipelineCommit: pipelineCheckout.GIT_COMMIT,
                            buildNumber: env.BUILD_NUMBER,
                            profile: profile,
                            versionName: params.VERSION_NAME?.trim() ?: '',
                            versionCode: params.VERSION_CODE?.trim() ?: ''
                        ])
                        writeFile(file: 'build_common.py', text: libraryResource('unityci/build_common.py'))
                        writeFile(file: "${platform}_build.py", text: libraryResource("unityci/${platform}_build.py"))
                        runPlatform(platform, 'preflight')
                    }
                }
            }

            stage('Export Unity project') {
                steps {
                    script { runPlatform(env.UNITY_CI_PLATFORM, 'export_project') }
                }
            }

            stage('Package application') {
                steps {
                    script { runPlatform(env.UNITY_CI_PLATFORM, 'package_project') }
                }
            }

            stage('Verify and archive') {
                steps {
                    script { runPlatform(env.UNITY_CI_PLATFORM, 'collect') }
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
