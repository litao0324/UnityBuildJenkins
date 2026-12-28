def gradle(String project, String gradleHome) {
    dir("${project}/proj.android") {
        withEnv(["COMPAT_GRADLE=${gradleHome}/bin/gradle"]) {
            stage('Build aab') { sh '"$COMPAT_GRADLE" bundleRelease --no-daemon' }
            stage('Build apk') { sh '"$COMPAT_GRADLE" assembleRelease --no-daemon' }
        }
    }
}

Map packages(String project, Map build) {
    String root = "${project}/proj.android/launcher/build/outputs"
    String version = "${project}-${build.version}-${build.code}"
    String numbered = "${version}-${env.BUILD_ID}"
    return [
        apk: [source: "${root}/apk/release/${version}-release.apk".toString(),
              named: "${root}/apk/release/${numbered}-release.apk".toString()],
        aab: [source: "${root}/bundle/release/${version}-release.aab".toString(),
              named: "${root}/bundle/release/${numbered}-release.aab".toString()]
    ]
}

String size(String source) {
    withEnv(["COMPAT_PACKAGE=${source}"]) {
        return sh(script: '''test -f "$COMPAT_PACKAGE" && du -k "$COMPAT_PACKAGE" | awk '{print $1 / 1024}' ''',
            returnStdout: true).trim()
    }
}

void copyPackage(String source, String target) {
    withEnv(["COMPAT_PACKAGE=${source}", "COMPAT_NUMBERED=${target}"]) {
        sh 'cp "$COMPAT_PACKAGE" "$COMPAT_NUMBERED"'
    }
}
