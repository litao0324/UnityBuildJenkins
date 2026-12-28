@Library(value = 'unity-ci@v0.6.0-test.7', changelog = false) _

if (env.JOB_NAME != 'iOS_SymbolIsolation_Test') {
    error('此入口仅供 iOS_SymbolIsolation_Test 使用')
}
String fixtureRoot = params.IOS_FIXTURE_ROOT?.trim()
if (!fixtureRoot?.startsWith('/')) {
    error('IOS_FIXTURE_ROOT 需要指向可读的本地 Xcode 工程快照目录')
}

node('built-in') {
    dir("symbol-isolation-${env.BUILD_NUMBER}") {
        Map ios = readYaml(text: libraryResource('unityci/compatibility/ios.yml'))
        String root = pwd()
        Map fixtures = [ArrowOut: [2, 0, 0], HexaSort: [2, 1, 1]]
        writeFile(file: 'verify-ios-symbol-phases.rb',
            text: libraryResource('unityci/compatibility/verify-ios-symbol-phases.rb'))

        for (String project : fixtures.keySet().toList()) {
            List counts = fixtures[project]
            stage("Verify ${project} symbol phases") {
                dir(project) {
                    String outputPath = pwd()
                    withEnv(["PROBE_FIXTURE=${fixtureRoot}/${project}/project.pbxproj",
                             "PROBE_XCODE_PROJECT=${ios.xcodeProject}"]) {
                        sh '''set -eu
                            mkdir -p "$PROBE_XCODE_PROJECT" "control/$PROBE_XCODE_PROJECT"
                            cp "$PROBE_FIXTURE" "$PROBE_XCODE_PROJECT/project.pbxproj"
                            cp "$PROBE_FIXTURE" "control/$PROBE_XCODE_PROJECT/project.pbxproj"
                        '''
                    }
                    dir('control') {
                        compatibilityIos.prepareSymbolPhases(ios, [test: false, outputPath: pwd()])
                        withEnv(["PROBE_FIXTURE=${fixtureRoot}/${project}/project.pbxproj",
                                 "PROBE_XCODE_PROJECT=${ios.xcodeProject}"]) {
                            sh '''cmp "$PROBE_FIXTURE" "$PROBE_XCODE_PROJECT/project.pbxproj"
                                echo 'test: false preserved the original project'
                            '''
                        }
                    }
                    compatibilityIos.prepareSymbolPhases(ios, [test: true, outputPath: outputPath])
                    withEnv(["PROBE_RUBY=${ios.ruby}", "PROBE_SCRIPT=${root}/verify-ios-symbol-phases.rb",
                             "PROBE_XCODE_PROJECT=${ios.xcodeProject}",
                             "PROBE_PHASES=${ios.testDisabledSymbolPhases.join('\n')}",
                             "PROBE_COVERAGE=${counts.join(',')}", "PROBE_EXPECTED=${counts.sum()}"]) {
                        sh '''set -eu
                            "$PROBE_RUBY" "$PROBE_SCRIPT" "control/$PROBE_XCODE_PROJECT" "$PROBE_XCODE_PROJECT" \
                                SymbolIsolation.xcodeproj "$PROBE_PHASES" "$PROBE_COVERAGE" > coverage.log
                            cat coverage.log
                            /usr/bin/xcodebuild -project SymbolIsolation.xcodeproj -target SymbolIsolation \
                                -configuration Release CODE_SIGNING_ALLOWED=NO \
                                "SYMROOT=$PWD/build/products" "OBJROOT=$PWD/build/objects" > symbol-build.log 2>&1 || {
                                    cat symbol-build.log
                                    exit 1
                                }
                            cat symbol-build.log
                            actual=$(grep -Fxc 'Jenkins test: skipping symbol upload' symbol-build.log)
                            test "$actual" = "$PROBE_EXPECTED"
                            echo "Executed $actual isolated symbol phases"
                        '''
                    }
                }
            }
        }
        archiveArtifacts(artifacts: '*/coverage.log,*/symbol-build.log')
    }
}
