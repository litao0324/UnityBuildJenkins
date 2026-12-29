Map loadJob(String id) {
    if (!(id ==~ /[a-z][a-z0-9-]+/)) {
        error('无效的兼容作业配置名')
    }
    Map job = readYaml(text: libraryResource("unityci/compatibility/jobs/${id}.yml"))
    if (!job.containsKey('extends')) {
        return resolve(job)
    }

    String parentId = job.extends
    if (parentId + '-test' != id || !(parentId ==~ /[a-z][a-z0-9-]+/) ||
        !['extends', 'profile', 'librarySeed'].containsAll(job.keySet())) {
        error("无效的测试作业配置: ${id}")
    }
    Map parent = readYaml(text: libraryResource("unityci/compatibility/jobs/${parentId}.yml"))
    if (parent.containsKey('extends')) {
        error("测试作业必须直接继承项目配置: ${id}")
    }
    Map spec = resolve(parent + job, parent)
    if (spec.execution != 'isolated') {
        error("测试作业必须使用隔离 profile: ${id}")
    }
    return spec
}

Map resolve(Map job, Map parent = [:]) {
    Map profiles = readYaml(text: libraryResource('unityci/compatibility/profiles.yml'))
    Map profile = profiles[job.profile]
    if (!profile || profile.platform != job.platform) {
        error("作业 ${job.job} 的 profile 无效或与平台不匹配: ${job.profile}")
    }

    Map spec = [archive: false] + profile + job
    spec.execution = profile.execution ?: 'standard'
    spec.deliveryMode = profile.deliveryMode ?: 'live'
    spec.allowAppStore = profile.allowAppStore == true
    if (!((spec.execution == 'standard' && spec.deliveryMode == 'live') ||
          (spec.execution == 'isolated' && spec.deliveryMode in ['skip', 'record']))) {
        error("作业 ${job.job} 的执行模式与交付模式不兼容")
    }
    if (spec.deliveryMode == 'skip') {
        spec.notification = [enabled: false]
        spec.delivery = resolveDelivery([job: job.job, platform: job.platform], [:])
    } else {
        Map deliveryProfile = profile
        if (spec.deliveryMode == 'record') {
            deliveryProfile = profiles[parent.profile]
            if (!deliveryProfile || deliveryProfile.platform != job.platform || deliveryProfile.execution) {
                error('交付记录 profile 必须继承同平台的正式项目配置')
            }
        }
        spec.notification = [enabled: false] + (deliveryProfile.notification ?: [:]) + (job.notification ?: [:])
        spec.delivery = resolveDelivery(job, deliveryProfile)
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
        spec.ios = defaults.findAll { key, value -> !(key in ['unity', 'parameterOrder']) } + (job.ios ?: [:])
        validateIos(spec)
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

private void validateIos(Map spec) {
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
    if (spec.delivery.testFlight.enabled &&
        (!spec.allowAppStore || !spec.ios.appId || !spec.ios.bundleId || !spec.ios.uploadTool)) {
        error('启用 TestFlight 时需要支持 App Store 的 profile、应用标识和上传工具')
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
