import com.cloudbees.groovy.cps.Continuable
import com.cloudbees.groovy.cps.CpsTransformer
import org.codehaus.groovy.control.CompilerConfiguration

// Execute the shared library and Jenkinsfile bodies with Jenkins CPS semantics.
// Resolve @Library locally, without using a controller or fetching any SCM.
def config = new CompilerConfiguration()
config.addCompilationCustomizers(new CpsTransformer())
def context = new Binding()
def shell = new GroovyShell(this.class.classLoader, context, config)
new File('vars').eachFileMatch(~/.*\.groovy/) { file ->
    context.setVariable(file.name - '.groovy', shell.parse(file))
}
def scripts = [:]
def manifestEntries = [] as Set
def pins = [] as Set
def pipelineDir = new File('pipelines')
pipelineDir.eachFileRecurse(groovy.io.FileType.FILES) { file ->
    if (!file.name.endsWith('.Jenkinsfile')) return
    assert file.parentFile == pipelineDir
    def lines = file.readLines()
    assert lines.first() ==~ /@Library\(value = 'unity-ci@[a-f0-9]{40}', changelog = false\) _/
    pins << lines.first()
    String id = file.name - '.Jenkinsfile'
    def body = lines.drop(1).join('\n').trim()
    assert body ==~ /unityCompatibility\(job: '${id}', profile: '[a-z-]+'(, metadata: 'manifest')?\)/
    if (body.contains("metadata: 'manifest'")) manifestEntries << id
    scripts[id] = shell.parse(body)
}
assert pins.size() == 1
assert scripts.keySet() == ['arrowout-android','arrowout-ios','hexasort-android','hexasort-ios',
                            'traffic-android','traffic-ios'] as Set
context.setVariable('entryScripts', scripts)
context.setVariable('manifestEntries', manifestEntries)
def suite = new Continuable(shell.parse(new File('tests/acceptance/checkPipeline.groovy')))
suite.run(null)
assert !suite.isResumable()
