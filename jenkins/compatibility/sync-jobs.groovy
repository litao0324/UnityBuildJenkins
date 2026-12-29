import groovy.json.JsonOutput
import hudson.BulkChange
import hudson.plugins.git.BranchSpec
import hudson.plugins.git.GitSCM
import hudson.plugins.git.UserRemoteConfig
import hudson.model.BooleanParameterDefinition
import hudson.model.ChoiceParameterDefinition
import hudson.model.ParametersDefinitionProperty
import hudson.model.StringParameterDefinition
import hudson.model.TextParameterDefinition
import hudson.security.AuthorizationMatrixProperty
import jenkins.model.Jenkins
import jenkins.model.ModifiableTopLevelItemGroup
import jenkins.scm.api.SCMFileSystem
import net.uaznia.lukanus.hudson.plugins.gitparameter.GitParameterDefinition
import net.uaznia.lukanus.hudson.plugins.gitparameter.SelectedValue
import net.uaznia.lukanus.hudson.plugins.gitparameter.SortMode
import org.jenkinsci.plugins.matrixauth.inheritance.NonInheritingStrategy
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition
import org.jenkinsci.plugins.workflow.cps.CpsScmFlowDefinition
import org.jenkinsci.plugins.workflow.flow.FlowDefinition
import org.jenkinsci.plugins.workflow.job.WorkflowJob
import org.jenkinsci.plugins.workflow.job.properties.DisableConcurrentBuildsJobProperty
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor

import java.util.regex.Pattern

// Use a trusted checkout in the Jenkins Script Console. Default mode previews.
def jenkins = Jenkins.get()
def root = new File(repoRoot.toString(), 'resources/unityci/compatibility').canonicalFile
String action = binding.hasVariable('mode') ? mode : 'preview'
assert action in ['preview', 'initialize', 'install', 'verify']
def yamlOptions = new LoaderOptions()
yamlOptions.allowDuplicateKeys = false
def yaml = new Yaml(new SafeConstructor(yamlOptions))
def readYaml = { File file -> file.withReader('UTF-8') { yaml.load(it) } }
Map definitions = readYaml(new File(root, 'parameters.yml'))
Map iosDefaults = readYaml(new File(root, 'ios.yml'))
List<String> targets = binding.hasVariable('targets') ? binding.targets :
    ['arrowout-android', 'arrowout-ios', 'hexasort-android', 'hexasort-ios']
Map pipelineScm = binding.hasVariable('pipelineScm') ? binding.pipelineScm :
    [url: 'git://127.0.0.1:9419/JenkinsBuild.git', branch: 'jenkins-compatibility-test']
if (action == 'install') {
    assert pipelineScm.url && pipelineScm.branch ==~ /[A-Za-z0-9_][A-Za-z0-9._\/-]*/
}

def serialize = { value -> Jenkins.XSTREAM2.toXML(value) }
def describe = { p ->
    Map value = [type: p.class.name, name: p.name, description: p.description]
    if (p instanceof GitParameterDefinition) {
        return value + [default: p.defaultValue, gitType: p.parameterType, branch: p.branch ?: '',
            branchFilter: p.branchFilter, tagFilter: p.tagFilter, sort: p.sortMode, selected: p.selectedValue,
            listSize: p.listSize, required: p.requiredParameter, quickFilter: p.quickFilterEnabled,
            repository: p.useRepository]
    }
    if (p instanceof ChoiceParameterDefinition) {
        return value + [choices: p.choices.toList()]
    }
    value.default = p.defaultParameterValue.value
    if (p instanceof StringParameterDefinition) {
        value.trim = p.trim
        value.default = p.defaultValue
    }
    return value
}
def xml = { Object value -> groovy.xml.XmlUtil.escapeXml(value.toString()) }

targets.each { String id ->
    assert id ==~ /[a-z][a-z0-9-]+/
    Map spec = readYaml(new File(root, "jobs/${id}.yml"))
    assert spec.job ==~ /[A-Za-z][A-Za-z0-9_]+/ && spec.platform in ['android', 'ios']
    assert spec.source.url && spec.source.credentialsId
    assert spec.source.defaultBranch ==~ /origin\/[A-Za-z0-9_.\/-]+/
    assert spec.testJobFullName instanceof String && spec.testJobFullName.trim() &&
        spec.testJobFullName != spec.job : "${id} 必须配置独立测试作业的 Jenkins 全名 testJobFullName"
    String name = spec.testJobFullName
    String description = "JenkinsBuild 隔离验收（${id}）"
    Map shared = definitions.shared
    Map platform = definitions[spec.platform]
    Map overrides = spec.parameters?.overrides ?: [:]
    Set allowed = (shared.keySet() + platform.keySet()) as Set
    List<String> order = spec.parameters?.order ?: (spec.platform == 'ios' ? iosDefaults.parameterOrder : null)
    assert order && order.unique(false) == order && allowed.containsAll(order) && order.containsAll(shared.keySet())
    assert allowed.containsAll(overrides.keySet()) && order.containsAll(overrides.keySet())

    List parameters = order.collect { String key ->
        assert key ==~ /[A-Z][A-Z0-9_]*/
        Map field = (shared[key] ?: [:]) + (platform[key] ?: [:]) + (overrides[key] ?: [:])
        assert field.description instanceof String
        switch (field.type) {
            case 'boolean':
                assert field.default instanceof Boolean
                return new BooleanParameterDefinition(key, field.default, field.description)
            case 'string':
            case 'text':
                assert (!field.containsKey('default') || field.default instanceof String) && field.trim instanceof Boolean
                if (field.type == 'text') {
                    def parameter = new TextParameterDefinition(key, field.default, field.description)
                    parameter.trim = field.trim
                    return parameter
                }
                return new StringParameterDefinition(key, field.default, field.description, field.trim)
            case 'choice':
                assert field.choices instanceof List && field.choices && field.choices.every { it instanceof String && it }
                assert field.choices.unique(false) == field.choices
                if (field.containsKey('default')) {
                    assert field.default in field.choices
                    field.choices = [field.default] + (field.choices - field.default)
                }
                return new ChoiceParameterDefinition(key, field.choices as String[], field.description)
            case 'git':
                assert key == 'REMOTE_BRANCH_NAME' && field.gitType == 'PT_BRANCH'
                assert field.listSize ==~ /[1-9][0-9]*/ && field.quickFilter instanceof Boolean && field.required instanceof Boolean
                Pattern.compile(field.branchFilter)
                String branch = field.default ?: spec.source.defaultBranch
                assert branch == spec.source.defaultBranch && branch ==~ field.branchFilter
                def parameter = new GitParameterDefinition(key, field.gitType, branch, field.description, field.branch,
                    field.branchFilter, field.tagFilter, SortMode.valueOf(field.sort), SelectedValue.valueOf(field.selected),
                    null, field.quickFilter)
                parameter.useRepository = '^' + Pattern.quote(spec.source.url) + '$'
                parameter.listSize = field.listSize
                parameter.requiredParameter = field.required
                return parameter
            default:
                throw new IllegalArgumentException("不支持的参数类型 ${key}: ${field.type}")
        }
    }

    def baseline = jenkins.getItemByFullName(spec.job, WorkflowJob)
    List original = baseline?.getProperty(ParametersDefinitionProperty)?.parameterDefinitions
    if (original) {
        assert original*.name == parameters*.name : "${spec.job} 参数名称或顺序有差异"
        parameters.eachWithIndex { p, i ->
            def previous = original[i]
            def withoutRepo = { parameter -> describe(parameter).findAll { key, value -> key != 'repository' } }
            assert withoutRepo(previous) == withoutRepo(p) : "${spec.job} 参数定义有差异: ${p.name}"
        }
    }

    WorkflowJob job = jenkins.getItemByFullName(name, WorkflowJob)
    if (job) {
        assert job.description == description : "${name} 已存在且不属于本次验收"
    }
    println "${action}: ${name}; ${parameters*.name.join(', ')}; ${spec.source.defaultBranch}; ${spec.source.url}"
    if (action == 'preview') {
        parameters.each { p ->
            println "  ${describe(p)}"
        }
        return
    }

    if (action == 'verify') {
        assert job
        def branch = job.getProperty(ParametersDefinitionProperty).getParameterDefinition('REMOTE_BRANCH_NAME')
        def choices = branch.descriptor.doFillValueItems(job, branch.name)
        assert !choices.errors && spec.source.defaultBranch in choices.values*.value :
            "${name} 未能查询默认分支: ${choices.errors}"
        println "  源码分支数 ${choices.values.size()}，包括 ${spec.source.defaultBranch}"
        return
    }

    def parameterProperty = new ParametersDefinitionProperty(parameters)
    def matchesParameters = {
        def existing = job.getProperty(ParametersDefinitionProperty)
        existing?.parameterDefinitions?.collect(describe) == parameters.collect(describe)
    }
    def applyDefinition = { FlowDefinition definition, boolean sameParameters ->
        def change = new BulkChange(job)
        try {
            if (!sameParameters) {
                job.removeProperty(ParametersDefinitionProperty)
                job.addProperty(parameterProperty)
            }
            job.definition = definition
            change.commit()
        } finally {
            change.abort()
        }
    }
    if (action == 'initialize') {
        if (job && (job.lastSuccessfulBuild || job.isInQueue() || job.builds.any { it.isBuilding() })) {
            println '  跳过初始化构建'
            return
        }
        String branch = spec.source.defaultBranch.substring('origin/'.length())
        def quote = { String value -> JsonOutput.toJson(value).replace('$', '\\$') }
        String bootstrap = """// JenkinsBuild SCM bootstrap
node(${quote(spec.agent)}) {
    stage('Initialize source SCM') {
        dir('scm-bootstrap') {
            try {
                checkout(changelog: false, poll: false, scm: [\$class: 'GitSCM',
                    branches: [[name: ${quote("refs/heads/${branch}")}]],
                    userRemoteConfigs: [[url: ${quote(spec.source.url)}, credentialsId: ${quote(spec.source.credentialsId)},
                        refspec: ${quote("+refs/heads/${branch}:refs/remotes/origin/${branch}")}]],
                    extensions: [[\$class: 'CloneOption', shallow: true, depth: 1, noTags: true,
                        honorRefspec: true, timeout: 30]]])
            } finally {
                deleteDir()
            }
        }
    }
}
"""
        if (!job) {
            int separator = name.lastIndexOf('/')
            def parent = separator < 0 ? jenkins : jenkins.getItemByFullName(name.substring(0, separator))
            assert parent instanceof ModifiableTopLevelItemGroup : "${name} 的 Jenkins 文件夹不存在或不支持创建作业"
            String itemName = name.substring(separator + 1)
            def acl = new AuthorizationMatrixProperty([])
            acl.inheritanceStrategy = new NonInheritingStrategy()
            String config = """<flow-definition>
  <description>${xml(description)}</description>
  <properties>
    ${serialize(acl)}
    ${serialize(new DisableConcurrentBuildsJobProperty())}
    ${serialize(parameterProperty)}
  </properties>
  ${serialize(new CpsFlowDefinition(bootstrap, true)).replaceFirst(/^<[^>]+>/, '<definition class="org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition">').replaceFirst(/<\/org\.jenkinsci\.plugins\.workflow\.cps\.CpsFlowDefinition>$/, '</definition>')}
  <disabled>false</disabled>
</flow-definition>"""
            job = parent.createProjectFromXML(itemName, new ByteArrayInputStream(config.getBytes('UTF-8')))
        } else {
            assert job.definition.script.startsWith('// JenkinsBuild SCM bootstrap')
            boolean sameParameters = matchesParameters()
            if (!sameParameters || job.definition.script != bootstrap) {
                applyDefinition(new CpsFlowDefinition(bootstrap, true), sameParameters)
            }
        }
        assert job.scheduleBuild2(0, new hudson.model.CauseAction(new hudson.model.Cause.UserIdCause()))
        println '  源码初始化已入队'
        return
    }
    assert job

    String scriptPath = "pipelines/compatibility/${id}.Jenkinsfile"
    def repository = new UserRemoteConfig(pipelineScm.url, null, null, pipelineScm.credentialsId)
    def scm = new GitSCM([repository], [new BranchSpec("*/${pipelineScm.branch}")], null, null, [])
    def definition = new CpsScmFlowDefinition(scm, scriptPath)
    definition.lightweight = true
    boolean sameParameters = matchesParameters()
    if (sameParameters && serialize(job.definition) == serialize(definition)) {
        println '  配置一致，跳过保存'
        return
    }
    assert !job.isInQueue() && !job.builds.any { it.isBuilding() } && job.lastSuccessfulBuild
    File script = new File(repoRoot.toString(), scriptPath)
    assert script.isFile() : "缺少入口 ${scriptPath}"
    def files = SCMFileSystem.of(job, scm)
    assert files != null : "${name} 无法轻量读取 Jenkinsfile"
    try {
        assert files.child(scriptPath).contentAsString() == script.getText('UTF-8') :
            "${name} 的 SCM 入口与当前检出内容不同"
    } finally {
        files.close()
    }
    applyDefinition(definition, sameParameters)
    println "  已安装 SCM 入口 ${pipelineScm.branch}:${scriptPath}"
}
