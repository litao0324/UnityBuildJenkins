def call(Map settings) {
    String agentLabel = settings.agentLabel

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
            string(name: 'PROFILE', defaultValue: 'source', description: '构建配置。HexaSort 支持 source 和 sandbox。')
            string(name: 'VERSION_NAME', defaultValue: '', description: '启用覆盖的配置需要填写 Android 版本名。')
            string(name: 'VERSION_CODE', defaultValue: '', description: '启用覆盖的配置需要填写 Android 版本号。')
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
                        if (!config.source?.url || !config.source?.projectPath || !config.android?.gradleTool) {
                            error('项目配置需要 source.url、source.projectPath 和 android.gradleTool')
                        }
                        String profile = params.PROFILE?.trim() ?: 'source'
                        if (!config.android.profiles?.containsKey(profile)) {
                            error("未配置 Android profile：${profile}")
                        }

                        String requestedRef = params.REF?.trim() ?: config.source.ref
                        String ref = checkoutRef(requestedRef)
                        List<Map> remote = [[url: config.source.url]]
                        if (config.source.credentialsId) {
                            remote[0].credentialsId = config.source.credentialsId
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
                                        extensions: [[$class: 'CloneOption', timeout: 30],
                                                     [$class: 'CheckoutOption', timeout: 30]]
                                    ]
                                )
                            }
                        }
                        env.UNITY_CI_GRADLE_HOME = tool(
                            name: config.android.gradleTool,
                            type: 'hudson.plugins.gradle.GradleInstallation'
                        )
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
                        writeFile(file: 'android_build.py', text: libraryResource('unityci/android_build.py'))
                        runAndroid('preflight')
                    }
                }
            }

            stage('Export Android project') {
                steps {
                    script { runAndroid('export_project') }
                }
            }

            stage('Build APK and AAB') {
                steps {
                    script { runAndroid('package_project') }
                }
            }

            stage('Verify and archive') {
                steps {
                    script { runAndroid('collect') }
                    archiveArtifacts(artifacts: 'output/*.apk,output/*.aab,output/symbols.zip,output/manifest.json',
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

private void runAndroid(String phase) {
    withEnv(["UNITY_CI_PHASE=${phase}"]) {
        sh(label: phase, script: '''
            set -eu
            python3 android_build.py "$UNITY_CI_PHASE" \
                --input build-input.json --source source --output output \
                --gradle "$UNITY_CI_GRADLE_HOME/bin/gradle"
        ''')
    }
}
