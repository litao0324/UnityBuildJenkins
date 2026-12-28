import com.cloudbees.plugins.credentials.CredentialsProvider
import com.cloudbees.plugins.credentials.common.StandardUsernameCredentials
import com.cloudbees.plugins.credentials.domains.URIRequirementBuilder
import groovy.json.JsonOutput
import groovy.json.JsonSlurperClassic
import hudson.EnvVars
import hudson.model.Item
import hudson.model.TaskListener
import hudson.security.ACL
import hudson.util.AtomicFileWriter
import jenkins.model.Jenkins
import jenkins.util.Timer
import org.jenkinsci.plugins.gitclient.Git

import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.TimeUnit
import java.util.logging.Logger

// The sync script embeds this catalog from the trusted Git checkout.
Map sources = /* SOURCES */ [:]
def selection = binding.variables
if (!selection.PROJECT || !selection.PLATFORM) {
    // API builds without this parameter fall back to the selected project's source.ref.
    return ['': '使用工程默认分支']
}
Map source = sources[selection.PROJECT + '/' + selection.PLATFORM]
if (!source) {
    return ['': '当前工程与平台尚未接入']
}

def jenkins = Jenkins.get()
def job = jenkins.getItemByFullName('Unity Build')
if (!job?.hasPermission(Item.BUILD)) {
    return ['': '使用工程默认分支']
}

String defaultRef = source.ref
String defaultBranch = defaultRef.substring('refs/heads/'.length())
Map unavailable = [(defaultRef): "${defaultBranch}（远端列表暂不可用，可填写 REF）:selected".toString()]
def logger = Logger.getLogger('unityci.branches')
try {
    File cacheDir = new File(jenkins.rootDir, 'caches/unity-build-branches')
    if (!cacheDir.isDirectory() && !cacheDir.mkdirs() && !cacheDir.isDirectory()) {
        return unavailable
    }
    String cacheKey = MessageDigest.getInstance('SHA-256')
        .digest((source.url + '\n' + (source.credentialsId ?: '')).getBytes('UTF-8')).encodeHex().toString()
    File cacheFile = new File(cacheDir, cacheKey + '.json')
    Map snapshot
    synchronized (cacheFile.path.intern()) {
        if (cacheFile.isFile()) {
            snapshot = cacheFile.withReader('UTF-8') { new JsonSlurperClassic().parse(it) }
        }
        long now = System.currentTimeMillis()
        if (!snapshot || now - (snapshot.checkedAt as long) >= (snapshot.available ? 60_000 : 15_000)) {
            def query = Timer.get().submit({
                def client = Git.with(TaskListener.NULL, new EnvVars()).in(cacheDir).using('git').getClient()
                if (source.credentialsId) {
                    def credentials = CredentialsProvider.lookupCredentialsInItem(StandardUsernameCredentials,
                        job, ACL.SYSTEM2, URIRequirementBuilder.fromUri(source.url).build())
                    def credential = credentials.find { it.id == source.credentialsId }
                    if (!credential) {
                        throw new IllegalStateException('Missing configured Git credential')
                    }
                    client.addCredentials(source.url, credential)
                }
                client.getRemoteReferences(source.url, null, true, false).keySet()
                    .findAll { it.startsWith('refs/heads/') }.toList().sort()
            } as Callable<List<String>>)
            try {
                List<String> refs = query.get(8, TimeUnit.SECONDS)
                snapshot = [checkedAt: System.currentTimeMillis(), available: true, refs: refs]
            } catch (InterruptedException interrupted) {
                query.cancel(true)
                Thread.currentThread().interrupt()
                return unavailable
            } catch (Exception failure) {
                query.cancel(true)
                logger.warning("Unable to list Unity Build branches for ${selection.PROJECT}/${selection.PLATFORM}: ${failure.class.simpleName}")
                snapshot = [checkedAt: System.currentTimeMillis(), available: false, refs: []]
            }
            def writer = new AtomicFileWriter(cacheFile)
            try {
                writer.write(JsonOutput.toJson(snapshot))
                writer.commit()
            } finally {
                writer.abort()
            }
        }
    }
    if (!snapshot.available) {
        return unavailable
    }
    String defaultLabel = snapshot.refs.contains(defaultRef) ? defaultBranch : "${defaultBranch}（远端未找到默认分支）"
    Map options = [(defaultRef): defaultLabel + ':selected']
    snapshot.refs.findAll { it != defaultRef }.each { String ref ->
        options[ref] = ref.substring('refs/heads/'.length())
    }
    return options
} catch (Exception failure) {
    logger.warning("Unable to read Unity Build branch options: ${failure.class.simpleName}")
    return unavailable
}
