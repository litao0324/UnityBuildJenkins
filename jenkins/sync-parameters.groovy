import hudson.BulkChange
import hudson.model.BooleanParameterDefinition
import hudson.model.ChoiceParameterDefinition
import hudson.model.ParametersDefinitionProperty
import hudson.model.StringParameterDefinition
import jenkins.model.Jenkins
import org.biouno.unochoice.CascadeChoiceParameter
import org.biouno.unochoice.DynamicReferenceParameter
import org.biouno.unochoice.model.GroovyScript
import org.jenkinsci.plugins.pipeline.modeldefinition.actions.DeclarativeJobPropertyTrackerAction
import org.jenkinsci.plugins.scriptsecurity.sandbox.groovy.SecureGroovyScript
import org.jenkinsci.plugins.scriptsecurity.scripts.ScriptApproval
import org.jenkinsci.plugins.scriptsecurity.scripts.languages.GroovyLanguage
import org.jenkinsci.plugins.workflow.job.WorkflowJob
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor

// Run in the Jenkins Script Console with repoRoot set to a trusted checkout.
File root = new File(repoRoot.toString()).canonicalFile
def jenkins = Jenkins.get()
def job = jenkins.getItem('Unity Build', jenkins, WorkflowJob)
assert job?.definition?.scriptPath == 'Jenkinsfile.unity'
assert !job.isInQueue() && !job.builds.any { it.isBuilding() } : 'Unity Build 正在执行，请在任务空闲时同步表单。'

def yaml = new Yaml(new SafeConstructor(new LoaderOptions()))
def loadConfig = { String path ->
    File file = new File(root, path).canonicalFile
    assert file.toPath().startsWith(root.toPath()) && file.isFile() : "缺少工程配置 ${path}"
    file.withReader('UTF-8') { yaml.load(it) }
}
Map catalog = loadConfig('projects/catalog.yml')
assert catalog

def html = { value ->
    (value ?: '').toString().replace('&', '&amp;').replace('<', '&lt;')
        .replace('>', '&gt;').replace('"', '&quot;').replace("'", '&#39;')
}
def textInput = { placeholder ->
    '<input class="jenkins-input" type="text" name="value" value="" placeholder="' + html(placeholder) + '">'
}
String inactive = '<span>当前工程、平台或 PROFILE 不适用</span><input type="hidden" name="value" value="">'

Map platforms = [:]
Map profiles = [:]
Map sourceRepositories = [:]
Map versions = [:]
Map buildNumbers = [:]
Map appEnvironments = [:]
Map networkEnvironments = [:]
Map descriptions = [:]
Map storeOptions = [:]

catalog.each { String project, Map targets ->
    assert project ==~ /[A-Za-z0-9._-]+/ && targets
    platforms[project] = targets.keySet().toList()
    targets.each { String platform, String configPath ->
        Map config = loadConfig(configPath)
        Map target = config[platform]
        assert project == config.project && platform in ['android', 'ios']
        assert config.source?.ref && target?.profiles?.source
        String key = project + '/' + platform
        Map form = target.form ?: [:]
        List environments = form.environments ?: ['Sandbox', 'Prod']
        profiles[key] = target.profiles.keySet().toList()
        assert config.source.url && config.source.ref.startsWith('refs/heads/')
        sourceRepositories[key] = config.source.subMap(['url', 'credentialsId', 'ref'])
        versions[key] = textInput(form.versionName ?: '沿用源码')
        buildNumbers[key] = textInput(form.versionCode ?: '沿用源码构建号')

        target.profiles.each { String profile, Map preset ->
            String presetKey = key + '/' + profile
            appEnvironments[presetKey] = preset.appEnvironment ? [preset.appEnvironment] : environments
            networkEnvironments[presetKey] = preset.networkEnvironment ? [preset.networkEnvironment] : environments
            storeOptions[presetKey] = (platform == 'ios' && profile != 'app-store' &&
                target.profiles.containsKey('app-store') && form.containsKey('buildAppStore')) ?
                (form.buildAppStore ? ['true': '额外导出 App Store IPA:selected', 'false': '只导出 Ad Hoc IPA'] :
                    ['false': '只导出 Ad Hoc IPA:selected', 'true': '额外导出 App Store IPA']) : ['': '当前设置不适用']
        }
        if (platform == 'android' && form.buildDescription == true) {
            descriptions[key] = '<textarea class="jenkins-input" name="value" placeholder="填写随产物归档的构建备注"></textarea>'
        }
    }
}

String defaultProject = catalog.keySet().first()
String defaultPlatform = platforms[defaultProject].first()
String defaultTarget = defaultProject + '/' + defaultPlatform
String defaultPreset = defaultTarget + '/source'

// Embed form options in the sandboxed scripts. The branch lookup has its own limited catalog.
def sandboxed = { String source -> new SecureGroovyScript(source, true, []) }
def lookup = { Map data, String index, Object fallback, Object unmatched = fallback ->
    new GroovyScript(
        sandboxed("return ${data.inspect()}[${index}] ?: ${unmatched.inspect()}"),
        sandboxed("return ${fallback.inspect()}")
    )
}
String projectPlatform = "PROJECT + '/' + PLATFORM"
String projectPlatformProfile = projectPlatform + " + '/' + PROFILE"
String targetInputs = 'PROJECT,PLATFORM'
String presetInputs = targetInputs + ',PROFILE'
def choices = { String name, String description, GroovyScript script, String refs ->
    new CascadeChoiceParameter(name, description, "unity-ci-${name}".toString(), script,
        'PT_SINGLE_SELECT', refs, false, 1)
}
def field = { String name, String description, Map options, String fallback ->
    new DynamicReferenceParameter(name, description, "unity-ci-${name}".toString(),
        lookup(options, projectPlatform, fallback, inactive), 'ET_FORMATTED_HTML', targetInputs, true)
}
String shared = '工程共享参数 · '
String privateField = '工程私有参数 · '
String branchScript = new File(root, 'jenkins/remote-branches.groovy').getText('UTF-8')
    .replace('/* SOURCES */ [:]', sourceRepositories.inspect())
def approvals = ScriptApproval.get()
def groovy = GroovyLanguage.get()
if (!approvals.isScriptApproved(branchScript, groovy)) {
    approvals.preapprove(branchScript, groovy)
    approvals.save()
}
def branchChoices = new GroovyScript(new SecureGroovyScript(branchScript, false, []),
    sandboxed("return ['': '分支列表暂不可用，可填写 REF']"))

def sharedParameters = [
    new ChoiceParameterDefinition('PROJECT', catalog.keySet() as String[], shared + '要打包的 Unity 工程。'),
    choices('PLATFORM', shared + '随工程更新。',
        lookup(platforms, 'PROJECT', platforms[defaultProject]), 'PROJECT'),
    choices('PROFILE', shared + '随工程和平台更新。source 使用源码设置。sandbox 固定 Sandbox。',
        lookup(profiles, projectPlatform, profiles[defaultTarget]), targetInputs),
    new StringParameterDefinition('REF', '', shared + '可填分支、完整 Git tag ref 或提交 SHA，优先于源码分支。'),
    new BooleanParameterDefinition('IS_CUSTOM_VERSION', false, shared + '覆盖源码版本和环境。sandbox 自动开启覆盖。'),
    field('VERSION_NAME', shared + '开启覆盖时生效。留空使用提示中的项目默认值。', versions, versions[defaultTarget]),
    field('VERSION_CODE', shared + '留空使用提示中的项目默认值。iOS 留空沿用源码构建号。', buildNumbers, buildNumbers[defaultTarget]),
    choices('ENV_NAME', shared + '包体环境，随工程、平台和 PROFILE 更新。',
        lookup(appEnvironments, projectPlatformProfile, appEnvironments[defaultPreset]), presetInputs),
    choices('NET_ENV_NAME', shared + '网络环境，随工程、平台和 PROFILE 更新。',
        lookup(networkEnvironments, projectPlatformProfile, networkEnvironments[defaultPreset]), presetInputs)
]
def privateParameters = [
    new CascadeChoiceParameter('REMOTE_BRANCH_NAME', privateField + '搜索并选择远端源码分支。切换工程或平台时恢复默认分支。',
        'unity-ci-REMOTE_BRANCH_NAME', branchChoices, 'PT_SINGLE_SELECT', targetInputs, true, 1),
    field('DESCRIBE', privateField + 'Android 构建备注。', descriptions, descriptions[defaultTarget] ?: inactive),
    choices('BUILD_APPSTORE', privateField + 'iOS Ad Hoc 构建可额外归档 App Store IPA。',
        lookup(storeOptions, projectPlatformProfile, ['': '当前设置不适用']), presetInputs)
]

def property = new ParametersDefinitionProperty(sharedParameters + privateParameters)
def installedProperty = job.getProperty(ParametersDefinitionProperty)
def tracker = job.getAction(DeclarativeJobPropertyTrackerAction)
if (installedProperty && !tracker?.parameters &&
        Jenkins.XSTREAM2.toXML(installedProperty) == Jenkins.XSTREAM2.toXML(property)) {
    println('Unity Build 表单已是最新版本。')
    return
}

def change = new BulkChange(job)
try {
    // Older versions declared these fields in Pipeline. The form is managed here now.
    if (tracker?.parameters) {
        job.removeAction(tracker)
    }
    job.removeProperty(ParametersDefinitionProperty)
    job.addProperty(property)
    change.commit()
} finally {
    change.abort()
}
println("Unity Build 表单已同步。共享参数 ${sharedParameters.size()} 项，私有参数 ${privateParameters.size()} 项。")
