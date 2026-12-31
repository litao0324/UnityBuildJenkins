Map loadJob(String id, String selectedProfile = null) {
    if (!(id ==~ /[a-z][a-z0-9-]+/)) {
        error('无效的兼容作业配置名')
    }
    Map job = readYaml(text: libraryResource("unityci/compatibility/jobs/${id}.yml"))
    return resolve(job, selectedProfile)
}

Map resolve(Map job, String selectedProfile = null) {
    Map profiles = readYaml(text: libraryResource('unityci/compatibility/profiles.yml'))
    Map profile = profiles[job.profile]
    if (!profile || profile.platform != job.platform || profile.containsKey('execution') || profile.containsKey('deliveryMode')) {
        error("作业 ${job.job} 的 profile 无效或与平台不匹配: ${job.profile}")
    }
    // 交付替身复用项目实际启用的渠道和覆盖项。测试配置仅决定如何隔离执行。
    Map spec = [archive: false] + profile + job
    spec.allowAppStore = profile.allowAppStore == true
    spec.notification = [enabled: false] + (profile.notification ?: [:]) + (job.notification ?: [:])
    spec.delivery = resolveDelivery(job, profile)
    spec.execution = 'standard'
    spec.deliveryMode = 'live'
    if (selectedProfile != null && selectedProfile != job.profile) {
        Map test = profiles[selectedProfile]
        if (!test || test.platform != job.platform || test.execution != 'isolated' ||
            !(test.deliveryMode in ['skip', 'record']) || test.archive != true) {
            error("请选择项目默认 profile 或同平台的隔离测试 profile: ${selectedProfile}")
        }
        spec.profile = selectedProfile
        spec.execution = test.execution
        spec.deliveryMode = test.deliveryMode
        spec.archive = test.archive
        spec.allowAppStore = spec.allowAppStore && test.allowAppStore == true
        if (test.deliveryMode == 'skip') {
            spec.notification = [enabled: false]
            spec.delivery.each { channel, settings -> settings.enabled = false }
        }
    }

    if (!(spec.archive instanceof Boolean) || !(spec.notification.enabled instanceof Boolean)) {
        error('archive 和 notification.enabled 必须为布尔值')
    }
    if (spec.notification.enabled && !spec.notifyUrl) {
        error('启用通知时必须配置 notifyUrl')
    }
    if (spec.delivery.nas.enabled &&
        (!spec.android?.nasUrl || !spec.android.nasScript || !spec.android.nasTokenFile)) {
        error('启用 NAS 时必须配置上传地址、脚本和凭据文件路径')
    }
    if (spec.platform == 'ios') {
        Map defaults = readYaml(text: libraryResource('unityci/compatibility/ios.yml'))
        spec.unity = defaults.unity + (job.unity ?: [:])
        spec.ios = mergeIos(defaults.findAll { key, value -> !(key in ['unity', 'parameterOrder']) }, job.ios ?: [:])
        validateIos(spec)
    }
    if (spec.unity?.containsKey('metadata') && spec.unity.metadata != 'manifest') {
        error("作业 ${job.job} 的 unity.metadata 只支持 manifest")
    }
    return spec
}

private Map resolveDelivery(Map job, Map profile) {
    Map overrides = job.delivery ?: [:]
    Map defaults = profile.delivery ?: [:]
    List channels = job.platform == 'android' ? ['fileTool', 'firebaseSymbols', 'nas'] : ['fileTool', 'testFlight']
    if (!(channels.containsAll(overrides.keySet()) && channels.containsAll(defaults.keySet()))) {
        error("作业 ${job.job} 的分发步骤与平台不匹配")
    }

    Map delivery = [:]
    for (String channel : ['fileTool', 'firebaseSymbols', 'nas', 'testFlight']) {
        Map settings = [enabled: false] + (defaults[channel] ?: [:]) + (overrides[channel] ?: [:])
        List keys = channel == 'nas' ? ['enabled', 'onFailure'] : ['enabled']
        if (!keys.containsAll(settings.keySet()) || !(settings.enabled instanceof Boolean) ||
            (settings.containsKey('onFailure') && !(settings.onFailure in ['fail', 'unstable']))) {
            error("作业 ${job.job} 的分发配置无效: ${channel}")
        }
        delivery[channel] = settings
    }
    return delivery
}

// Keep null in per-mode overrides until Python applies it to the inherited options.
Map mergeIos(Map defaults, Map job) {
    Map result = defaults + [:]
    for (def key in job.keySet()) {
        def value = job[key]
        if (value == null) {
            result.remove(key)
        } else if (value instanceof Map && defaults[key] instanceof Map) {
            result[key] = mergeIos(defaults[key], value)
        } else {
            result[key] = value
        }
    }
    return result
}

void validateIos(Map spec) {
    if (!(spec.ios.buildEngine in ['legacy', 'shared']) ||
        !(spec.ios.exportOptionsSource in ['project', 'generated']) ||
        (spec.ios.buildEngine == 'legacy' && spec.ios.exportOptionsSource != 'project')) {
        error('无效的 iOS 打包引擎或导出配置来源')
    }
    if (spec.ios.buildEngine == 'shared') {
        if (!(spec.ios.ipaBaseName ==~ /[A-Za-z0-9_.-]+/) || !spec.ios.bundleId ||
            (spec.ios.adHocPrefix && !(spec.ios.adHocPrefix ==~ /[A-Za-z0-9_.-]+/)) ||
            !(spec.ios.reuseDerivedData instanceof Boolean) ||
            spec.ios.build?.configuration != 'Release' || !spec.ios.build.workspace ||
            !spec.ios.build.scheme || !spec.ios.build.destination) {
            error('共享打包缺少 Release 工程配置或应用标识')
        }
        Map signing = spec.ios.signing
        if (!(signing?.teamId ==~ /[A-Z0-9]{10}/) || !(signing.targets instanceof List) ||
            !spec.ios.export?.signingCertificate) {
            error('共享打包需要团队、签名目标和证书')
        }
        List ids = []
        for (Map target in signing.targets) {
            if (!target.bundleId || ids.contains(target.bundleId) || !target.profiles?.AdHoc ||
                !target.profiles?.AppStore) {
                error('签名目标重复或缺少描述文件')
            }
            ids.add(target.bundleId)
        }
        if (!ids.contains(spec.ios.bundleId)) error('签名目标缺少主应用')
    } else {
        validateLegacyStages(spec)
    }
    if (spec.delivery.testFlight.enabled &&
        (!spec.allowAppStore || !spec.ios.appId || !spec.ios.bundleId || !spec.ios.uploadTool)) {
        error('启用 TestFlight 时需要支持 App Store 的 profile、应用标识和上传工具')
    }
}

private void validateLegacyStages(Map spec) {
    List stages = spec.ios.stages
    if (!stages) {
        error('iOS 作业必须配置打包阶段')
    }
    for (Map stage : stages) {
        if (!stage.name || !(stage.mode in ['AdHoc', 'AppStore', 'Both']) ||
            (stage.appStoreMode && !(stage.appStoreMode in ['AdHoc', 'AppStore', 'Both']))) {
            error("iOS 打包阶段配置无效: ${stage.name}")
        }
    }
    List adhocModes = iosModes(stages, false)
    if (!adhocModes.contains('AdHoc') || adhocModes.any { it in ['AppStore', 'Both'] }) {
        error('关闭 BUILD_APPSTORE 时应只生成 Ad Hoc IPA')
    }
    if (spec.allowAppStore) {
        List storeModes = iosModes(stages, true)
        if (!storeModes.contains('Both') && !storeModes.containsAll(['AdHoc', 'AppStore'])) {
            error('开启 BUILD_APPSTORE 时应生成 Ad Hoc 和 App Store IPA')
        }
    }
}

String iosMode(Map stage, boolean appStore) {
    if (stage.appStoreOnly == true && !appStore) {
        return null
    }
    return appStore && stage.appStoreMode ? stage.appStoreMode : stage.mode
}

private List iosModes(List stages, boolean appStore) {
    return stages.collect { iosMode(it, appStore) }.findAll { it }
}
