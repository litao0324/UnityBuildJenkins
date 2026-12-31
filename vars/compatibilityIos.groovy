void prepareSymbolPhases(Map ios, Map build) {
    if (!build.isolated) {
        return
    }
    String script = "${build.outputPath}/disable-ios-symbol-uploads.rb"
    writeFile(file: script, text: libraryResource('unityci/compatibility/disable-ios-symbol-uploads.rb'))
    withEnv(["COMPAT_RUBY=${ios.ruby}", "COMPAT_SYMBOL_SCRIPT=${script}", "COMPAT_XCODE_PROJECT=${ios.xcodeProject}",
             "COMPAT_SYMBOL_PHASES=${ios.disabledSymbolPhases.join('\n')}"]) {
        sh '"$COMPAT_RUBY" "$COMPAT_SYMBOL_SCRIPT" "$COMPAT_XCODE_PROJECT" "$COMPAT_SYMBOL_PHASES"'
    }
}

void prepareShared(Map spec, Map build) {
    if (!build.custom) {
        dir(spec.project) {
            sh '''set -eu
                for item in ProjectSettings/ProjectSettings.asset Assets/MainGame/Scene/EnterScene.unity Assets/Editor/Env.txt; do
                    git ls-files --error-unmatch "$item" >/dev/null
                    git diff --quiet HEAD -- "$item" || { echo "Unity 源文件有残留改动: $item" >&2; exit 1; }
                done
            '''
        }
    }
    for (String name : ['build-ios.sh', 'ios_build.py', 'ios_packages.py', 'ios_cache.py', 'signing.py',
                        'verify-signing.py', 'generate-export-options.py', 'export_options.py']) {
        writeFile(file: "${build.output}/tools/${name}", text: libraryResource("unityci/ios/${name}"))
    }
    writeJSON(file: "${build.output}/tools/config.json", json: spec.ios)
    withEnv(["IOS_OUT=${build.outputPath}", "IOS_MODE=${build.appStore ? 'Both' : 'AdHoc'}"]) {
        sh '''#!/bin/bash
            set -euo pipefail
            mkdir -p "$IOS_OUT/logs"
            /usr/bin/python3 "$IOS_OUT/tools/verify-signing.py" --config "$IOS_OUT/tools/config.json" \
                --mode "$IOS_MODE" 2>&1 | tee "$IOS_OUT/logs/preflight.log"
        '''
    }
}

void verifyUnity(Map spec, Map build) {
    if (!build.version || (build.custom && (build.version != params.VERSION_NAME ||
        build.environment != params.ENV_NAME || build.network != params.NET_ENV_NAME))) {
        error('Unity 导出的版本或前后台环境与自定义参数不符')
    }
    withEnv(["IOS_INFO=${build.projectPath}/${spec.ios.exportPath}/${spec.ios.infoPlist}",
             "IOS_VERSION=${build.version}", "IOS_CODE=${build.code}"]) {
        sh '''set -eu
            test "$(/usr/libexec/PlistBuddy -c 'Print :CFBundleShortVersionString' "$IOS_INFO")" = "$IOS_VERSION"
            test "$(/usr/libexec/PlistBuddy -c 'Print :CFBundleVersion' "$IOS_INFO")" = "$IOS_CODE"
        '''
    }
}

private void runShared(Map ios, Map build) {
    String options = ios.exportOptionsSource == 'generated' ? "${build.outputPath}/export-options" : build.projectPath
    withEnv(["IOS_OPTIONS=${options}", "IOS_PROJECT=${build.projectPath}/${ios.exportPath}",
             "IOS_OUT=${build.outputPath}", "IOS_DD=${pwd()}/.xcode-derived-data",
             "IOS_VERSION=${build.version}", "IOS_CODE=${build.code}",
             "IOS_MODE=${build.appStore ? 'Both' : 'AdHoc'}", "IOS_ISOLATED=${build.isolated}"]) {
        sh '''#!/bin/bash
            set -euo pipefail
            mkdir -p "$IOS_OUT/logs"
            set --
            if [ "$IOS_ISOLATED" = true ]; then set -- --isolated; fi
            bash "$IOS_OUT/tools/build-ios.sh" "$@" --project-path "$IOS_PROJECT" --output-path "$IOS_OUT" \
                --config "$IOS_OUT/tools/config.json" --export-options-dir "$IOS_OPTIONS" \
                --cache-root --derived-data-path "$IOS_DD" --version "$IOS_VERSION" --build-number "$IOS_CODE" \
                --mode "$IOS_MODE" 2>&1 | tee "$IOS_OUT/logs/build.log"
            test -s "$IOS_OUT/result.json"
        '''
    }
}

Map packageProject(Map spec, Map build) {
    Map ios = spec.ios
    String exportRoot
    if (build.sharedIos) {
        exportRoot = build.outputPath
        stage('Build iOS') { runShared(ios, build) }
    } else {
        exportRoot = packageLegacy(spec, build)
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

private String packageLegacy(Map spec, Map build) {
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
    return exportRoot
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
        executable = '.jenkins-autobuild-isolated.sh'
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
