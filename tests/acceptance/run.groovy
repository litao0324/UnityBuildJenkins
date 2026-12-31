import com.cloudbees.groovy.cps.Continuable
import com.cloudbees.groovy.cps.CpsTransformer
import org.codehaus.groovy.control.CompilerConfiguration

// Execute the shared library and Jenkinsfile bodies with Jenkins CPS semantics.
// Resolve @Library locally, without using a controller or fetching any SCM.
def config = new CompilerConfiguration()
config.addCompilationCustomizers(new CpsTransformer())
def context = new Binding()
def shell = new GroovyShell(this.class.classLoader, context, config)
shell.classLoader.parseClass(new File('src/acceptance/UnityAcceptance.groovy'))
new File('vars').eachFileMatch(~/.*\.groovy/) { file ->
    context.setVariable(file.name - '.groovy', shell.parse(file))
}
def scripts = [:]
new File('pipelines/compatibility').eachFileMatch(~/.*\.Jenkinsfile/) { file ->
    def lines = file.readLines()
    assert lines.first().startsWith("@Library(value = 'unity-ci@")
    scripts[file.name - '.Jenkinsfile'] = shell.parse(lines.drop(1).join('\n'))
}
assert scripts.size() == 4
context.setVariable('entryScripts', scripts)
def production = [:]
for (String id in ['traffic-android', 'traffic-ios']) {
    def lines = new File("pipelines/production/${id}.Jenkinsfile").readLines()
    assert lines.first() ==~ /@Library\(value = 'unity-ci@[a-f0-9]{40}', changelog = false\) _/
    production[id] = shell.parse(lines.drop(1).join('\n'))
}
context.setVariable('productionScripts', production)
def suite = new Continuable(shell.parse(new File('tests/acceptance/checkPipeline.groovy')))
suite.run(null)
assert !suite.isResumable()
