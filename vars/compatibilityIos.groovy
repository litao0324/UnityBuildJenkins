void prepareSymbolPhases(Map ios, Map build) {
    if (!build.isolated) {
        return
    }
    String script = "${build.outputPath}/disable-ios-symbol-uploads.rb"
    writeFile(file: script, text: libraryResource('unityci/compatibility/disable-ios-symbol-uploads.rb'))
    withEnv(["COMPAT_RUBY=${ios.ruby}", "COMPAT_SYMBOL_SCRIPT=${script}", "COMPAT_XCODE_PROJECT=${ios.xcodeProject}",
             "COMPAT_SYMBOL_PHASES=${ios.testDisabledSymbolPhases.join('\n')}"]) {
        sh '"$COMPAT_RUBY" "$COMPAT_SYMBOL_SCRIPT" "$COMPAT_XCODE_PROJECT" "$COMPAT_SYMBOL_PHASES"'
    }
}

Map packageProject(Map spec, Map build) {
    Map ios = spec.ios
    String exportRoot = build.isolated ? "${build.outputPath}/ios-export" : "${env.HOME}/Desktop/${ios.desktopDirectory}"
    for (Map step : ios.stages) {
        stage(step.name) {
            String mode = compatibilityProfile.iosMode(step, build.appStore)
            if (mode) {
                dir(spec.project) {
                    runBuildScript(ios, build, exportRoot, mode)
                }
            }
        }
    }
    String ipa = "${ios.ipaBaseName}.ipa"
    String suffix = "${build.version}-${build.code}-${env.BUILD_ID}-release.ipa"
    return [
        adHoc: "${exportRoot}/AdHoc/${ipa}".toString(),
        appStore: build.appStore ? "${exportRoot}/AppStore/${ipa}".toString() : null,
        named: "${exportRoot}/AdHoc/${ios.adHocPrefix ?: ios.ipaBaseName}-${suffix}".toString(),
        notificationName: "${spec.project}-${suffix}".toString()
    ]
}

void verifyPackages(Map packages) {
    for (String path : [packages.adHoc, packages.appStore].findAll { it }) {
        withEnv(["COMPAT_IPA=${path}"]) {
            sh(script: 'test -f "$COMPAT_IPA"', label: "检查 IPA ${path.tokenize('/').last()}")
        }
    }
}

void renameAdHoc(Map packages) {
    withEnv(["COMPAT_IPA=${packages.adHoc}", "COMPAT_NAMED_IPA=${packages.named}"]) {
        sh 'mv "$COMPAT_IPA" "$COMPAT_NAMED_IPA"'
    }
}

private void runBuildScript(Map ios, Map build, String exportRoot, String mode) {
    String executable = ios.buildScript
    if (build.isolated) {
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
             "COMPAT_BUILD_TYPE=${mode}", "COMPAT_ISOLATED=${build.isolated}"]) {
        sh '''set -eu
            if [ "$COMPAT_ISOLATED" = true ]; then
                mkdir -p "$COMPAT_IOS_EXPORT_ROOT"
            fi
            chmod +x "./$COMPAT_IOS_SCRIPT"
            "./$COMPAT_IOS_SCRIPT" "$COMPAT_VERSION" "$COMPAT_CODE" "$COMPAT_BUILD_TYPE"
        '''
    }
}
