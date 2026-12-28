void prepareSymbolPhases(Map ios, Map build) {
    if (build.test != true) {
        return
    }
    String script = "${build.outputPath}/disable-ios-symbol-uploads.rb"
    writeFile(file: script, text: libraryResource('unityci/compatibility/disable-ios-symbol-uploads.rb'))
    withEnv(["COMPAT_RUBY=${ios.ruby}", "COMPAT_SYMBOL_SCRIPT=${script}", "COMPAT_XCODE_PROJECT=${ios.xcodeProject}",
             "COMPAT_SYMBOL_PHASES=${ios.testDisabledSymbolPhases.join('\n')}"]) {
        sh '"$COMPAT_RUBY" "$COMPAT_SYMBOL_SCRIPT" "$COMPAT_XCODE_PROJECT" "$COMPAT_SYMBOL_PHASES"'
    }
}

void packageProject(Map spec, Map build) {
    Map ios = spec.ios
    String exportRoot = build.test ? "${build.outputPath}/ios-export" : "${env.HOME}/Desktop/${ios.desktopDirectory}"
    for (Map step : ios.stages) {
        stage(step.name) {
            if (step.appStoreOnly != true || build.appStore) {
                String mode = build.appStore && step.appStoreMode ? step.appStoreMode : step.mode
                dir(spec.project) {
                    runBuildScript(ios, build, exportRoot, mode)
                }
            }
        }
    }
    stage('ArchiveArtifacts') {
        String ipa = "${ios.ipaBaseName}.ipa"
        if (build.appStore) {
            compatibilityDelivery.testFlight(spec, build, "${exportRoot}/AppStore/${ipa}")
        }
        String suffix = "${build.version}-${build.code}-${env.BUILD_ID}-release.ipa"
        String renamed = "${exportRoot}/AdHoc/${ios.adHocPrefix ?: ios.ipaBaseName}-${suffix}"
        withEnv(["COMPAT_IPA=${exportRoot}/AdHoc/${ipa}", "COMPAT_NAMED_IPA=${renamed}"]) {
            sh 'mv "$COMPAT_IPA" "$COMPAT_NAMED_IPA"'
        }
        compatibilityDelivery.file(spec, build, renamed)
        build.packageName = "${spec.project}-${suffix}"
    }
}

private void runBuildScript(Map ios, Map build, String exportRoot, String mode) {
    String executable = ios.buildScript
    if (build.test) {
        // Leave HOME available to the signing tools. Rebase only the known output assignment.
        List<String> lines = readFile(executable).readLines()
        String assignment = ios.outputAssignment
        if (!(assignment ==~ /[A-Za-z_][A-Za-z0-9_]*=.+/) || lines.count { it.trim() == assignment } != 1) {
            error('项目打包脚本的输出路径已变化，无法安全隔离')
        }
        String variable = assignment.substring(0, assignment.indexOf('='))
        executable = '.jenkins-autobuild-test.sh'
        writeFile(file: executable, text: lines.collect { line ->
            line.trim() == assignment ? variable + '="${COMPAT_IOS_EXPORT_ROOT:?}"' : line
        }.join('\n') + '\n')
    }
    withEnv(["COMPAT_IOS_EXPORT_ROOT=${exportRoot}", "COMPAT_IOS_SCRIPT=${executable}",
             "COMPAT_VERSION=${build.version}", "COMPAT_CODE=${build.code}",
             "COMPAT_BUILD_TYPE=${mode}", "COMPAT_IS_TEST=${build.test}"]) {
        sh '''set -eu
            if [ "$COMPAT_IS_TEST" = true ]; then
                mkdir -p "$COMPAT_IOS_EXPORT_ROOT"
            fi
            chmod +x "./$COMPAT_IOS_SCRIPT"
            "./$COMPAT_IOS_SCRIPT" "$COMPAT_VERSION" "$COMPAT_CODE" "$COMPAT_BUILD_TYPE"
        '''
    }
}
