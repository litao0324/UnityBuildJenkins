def call(Map settings) {
    String agentLabel = settings.agentLabel
    String platform = settings.platform ?: 'android'
    if (!(platform in ['android', 'ios'])) {
        error("不支持的构建平台：${platform}")
    }

    pipeline {
        agent { label agentLabel }

        options {
            skipDefaultCheckout()
            disableConcurrentBuilds()
            timestamps()
            timeout(time: 90, unit: 'MINUTES')
        }

        parameters {
            string(name: 'REF', defaultValue: '', description: 'Git 分支、完整 refs/tags/… 或 40 位提交 SHA。留空使用项目配置。')
            string(name: 'PROFILE', defaultValue: 'source', description: '项目构建配置。')
            string(name: 'VERSION_NAME', defaultValue: '', description: '使用覆盖配置时填写应用版本名。')
            string(name: 'VERSION_CODE', defaultValue: '', description: '使用覆盖配置时填写构建号。iOS 也支持单独指定构建号。')
        }

        stages {
            stage('Read project configuration') {
                steps {
                    deleteDir()
                    script {
                        Map config
                        Map pipelineCheckout
                        dir('pipeline') {
                            pipelineCheckout = checkout scm
                            config = readYaml(file: settings.config)
                        }
                        Map platformConfig = config[platform]
                        if (!config.source?.url || !config.source?.projectPath || !platformConfig) {
                            error("项目配置需要 source.url、source.projectPath 和 ${platform} 配置")
                        }
                        String profile = params.PROFILE?.trim() ?: 'source'
                        if (!platformConfig.profiles?.containsKey(profile)) {
                            error("未配置 ${platform} profile：${profile}")
                        }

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
                    script { runPlatform(platform, 'export_project') }
                }
            }

            stage('Package application') {
                steps {
                    script { runPlatform(platform, 'package_project') }
                }
            }

            stage('Verify and archive') {
                steps {
                    script { runPlatform(platform, 'collect') }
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
