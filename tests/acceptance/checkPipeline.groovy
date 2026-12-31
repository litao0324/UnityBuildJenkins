// Offline regression checks. No Jenkins nodes, commands or network requests are started.
import groovy.json.JsonOutput
import org.yaml.snakeyaml.Yaml

def yaml = new Yaml()
def binding = getBinding()
def ctx = [:]
def reset = { String id, String branch, boolean store ->
    ctx.clear()
    ctx.putAll([id:id, ios:id.endsWith('-ios'), archives:[], files:[:], stages:[], live:[],
                settings:[:], modes:[], workspace:null, unstable:false, exports:0])
    def job = yaml.load(new File("resources/unityci/compatibility/jobs/${id}.yml").text)
    binding.env = [JOB_NAME:job.job+'_Test', BUILD_ID:'101', BUILD_NUMBER:'101', HOME:'/mock']
    binding.params = [REMOTE_BRANCH_NAME:branch, BUILD_APPSTORE:store, VERSION_CODE:'2097',
                      VERSION_NAME:'2.0.7', ENV_NAME:'Prod', NET_ENV_NAME:'Sandbox', IS_CUSTOM_VERSION:true]
    ctx.assignment = job.ios?.outputAssignment
    ctx.job = job.job
}
def runBody = { ignored, body -> body() }
def mocks = [
    error:{ why -> throw new IllegalArgumentException(why.toString()) },
    readYaml:{ opts -> yaml.load(opts.text) },
    libraryResource:{ name -> new File('resources', name.toString()).text },
    node:runBody, dir:runBody, timeout:runBody, echo:{ ignored -> }, deleteDir:{},
    stage:{ name, body -> ctx.stages << name; body() },
    pwd:{ ctx.workspace ?: '/workspace' },
    ws:{ path, body -> ctx.workspace=path.toString(); body() },
    currentBuild:[changeSets:[]], tool:{ opts -> '/gradle' },
    checkout:{ opts -> ctx.checkout=opts.scm.branches[0].name.toString(); [GIT_COMMIT:'abc'] },
    git:{ opts -> ctx.checkout=opts.branch; [GIT_COMMIT:'abc'] },
    withEnv:{ vars, body ->
        def old=ctx.settings
        ctx.settings=old.clone()
        vars.each { pair -> def kv=pair.toString().split('=',2); ctx.settings[kv[0]]=kv[1] }
        try { return body() } finally { ctx.settings=old }
    },
    catchError:{ opts, body ->
        try { body() } catch (IOException ex) {
            assert ex.message=='NAS' && opts.buildResult=='UNSTABLE' && opts.stageResult=='FAILURE'
            ctx.unstable=true
        }
    },
    sh:{ arg ->
        String s=arg instanceof Map ? arg.script : arg
        def env=ctx.settings
        if (s.contains('mktemp -d')) return '/workspace/attempt'
        if (s.contains('-executeMethod')) {
            ctx.exports++
            ctx.manifest=!!env.COMPAT_EXPORT_MANIFEST
            assert env.COMPAT_TARGET==(ctx.ios?'iOS':'Android')
            assert env.COMPAT_METHOD==(ctx.ios?'BuildExportor.ExportIos':'BuildExportor.ExportAndroid')
            if (!ctx.ios) assert env.COMPAT_NETWORK=='Prod'
            if (ctx.manifest) {
                assert env.COMPAT_EXPORT_ID=='attempt'
                ctx.files[env.COMPAT_EXPORT_MANIFEST]=JsonOutput.toJson([schemaVersion:1,exportId:'attempt',
                    platform:ctx.ios?'ios':'android',exportPath:ctx.ios?'proj.ios':'proj.android',
                    versionName:'2.0.7',buildNumber:env.COMPAT_CODE,environment:'Prod',network:'Prod'])+(ctx.suffix ?: '')
            }
        }
        if (s.contains('COMPAT_SYMBOL_SCRIPT')) ctx.symbols=true
        if (s.contains('COMPAT_IOS_SCRIPT')) {
            ctx.modes << env.COMPAT_BUILD_TYPE
            assert (env.COMPAT_ISOLATED=='true')==(ctx.workspace!=null)
        }
        if (s.contains('COMPAT_UPLOAD_TOOL') || s.contains('FileTool') || s.contains('COMPAT_NAS_SCRIPT') || s.contains('curl ')) {
            assert !ctx.workspace
            ctx.live << s
        }
        if (s=='exit 23') throw new IOException('NAS')
        if (s.contains('PlistBuddy')) return '2.0.7'
        return '123'
    },
    fileExists:{ path -> path.toString().endsWith('/symbols') || ctx.files.containsKey(path.toString()) },
    readFile:{ arg ->
        if (arg instanceof Map) return ctx.files[arg.file.toString()]
        if (arg=='AutoBuild.sh') return ctx.assignment+'\n'
        if (arg=='Assets/Editor/Env.txt') return '11'
        assert arg=='proj.android/launcher/build.gradle'
        return 'versionName "2.0.7"\nversionCode 2097'
    },
    writeFile:{ opts -> ctx.files[opts.file.toString()]=opts.text },
    readJSON:{ opts -> ctx.files[opts.file.toString()] ?: [item:[ProduceName:'HexaSort']] },
    writeJSON:{ opts ->
        if (ctx.workspace) assert opts.file.startsWith('compatibility-output/101/')
        ctx.files[opts.file.toString()]=opts.json
    },
    archiveArtifacts:{ opts -> ctx.archives << opts.artifacts.toString() },
    sha256:{ opts -> 'fixture' }
]
mocks.each { k,v -> binding.setVariable(k,v) }
def reject = { body ->
    try { body(); assert false : 'should have failed' } catch (IllegalArgumentException expected) { }
}
def core=binding.unityCompatibility
def acceptance=binding.unityAcceptance
String out='compatibility-output/101/'
for (String id in entryScripts.keySet()) {
    for (branch in [null,'origin/CI_MASTER','origin/other','origin/JenkinsBuild_Test','JenkinsBuild_Test']) {
        for (store in [true,false]) {
            reset(id,branch,store)
            entryScripts[id].run()
            assert ctx.workspace=='/workspace@isolated' && ctx.live.empty
            assert ctx.checkout=='*/'+(branch ?: 'CI_MASTER').replaceFirst('^origin/','')
            assert ctx.files[out+'build-manifest.json'].project==(id.startsWith('arrowout')?'ArrowOut':'HexaSort')
            assert ctx.exports==1 && ctx.manifest==(branch in ['origin/JenkinsBuild_Test','JenkinsBuild_Test'])
            assert ctx.stages.contains('Get VersionName')==!ctx.manifest
            assert ctx.archives.any { it.contains('packages/*') }
            def result=ctx.files[out+'build-manifest.json']
            assert result.execution=='isolated' && result.deliveryMode=='skip'
            assert result.appStore==(store && ctx.ios)
            assert !ctx.files.containsKey(out+'delivery-calls.json')
            if (ctx.ios) {
                assert ctx.symbols && result.versionCode=='101'
                assert ctx.modes==(!store?['AdHoc']:id.startsWith('arrowout')?['Both']:['AppStore','AdHoc'])
            } else {
                assert ctx.stages.containsAll(['Build apk','Build aab'])
            }
        }
    }
    reset(id,'origin/JenkinsBuild_Test',true)
    core.call(job:id,isolated:true)
    assert !ctx.manifest && ctx.workspace && ctx.live.empty
    reset(id,'origin/JenkinsBuild_Test',true)
    reject { core.call(job:id) }
    reject { core.call(job:id,isolated:'false') }
    reject { core.call(job:id,nasFailure:true) }
    reject { core.call(job:id,isolated:true,metadata:'unknown') }
    reject { binding.compatibilityDelivery.file([:], [isolated:true, deliveryMode:'live'], 'mock.apk') }
    reject { binding.compatibilityDelivery.notify([:], [isolated:false, deliveryMode:'skip']) }
    reject { acceptance.call(job:id,nasFailure:true) }
    binding.env.JOB_NAME=ctx.job
    reject { acceptance.call(job:id) }
    reject { core.call(job:id,metadata:'manifest') }
    reject { core.call(job:id,revision:'a'*40) }
    core.call(job:id)
    assert !ctx.workspace && !ctx.manifest && !ctx.symbols
    assert ctx.live.size()==(id=='hexasort-android'?4:3)
    reset(id,'origin/JenkinsBuild_Test',true)
    acceptance.call(job:id,recordDelivery:true,revision:'a'*40)
    assert ctx.checkout=='a'*40 && ctx.live.empty
    assert ctx.files[out+'delivery-calls.json']*.tool==(ctx.ios ? ['TestFlight','FileTool','Notification'] :
        id=='hexasort-android'?['FileTool','FileTool','NAS','Notification']:['FileTool','FileTool','Notification'])
    if (id=='hexasort-android') {
        assert ctx.files[out+'firebase-symbols.json'] && ctx.files[out+'nas-upload-result.json']
        reset(id,'origin/CI_MASTER',false)
        acceptance.call(job:id,recordDelivery:true,nasFailure:true)
        assert ctx.unstable && ctx.live.empty && !ctx.files[out+'build-manifest.json'].nasVerified
    }
    reset(id,'origin/JenkinsBuild_Test',true)
    ctx.suffix='{}'
    reject { entryScripts[id].run() }
    assert !ctx.stages.intersect(['Get VersionName','Build aab','Pos install','ArchiveArtifacts'])
    assert ctx.archives && ctx.live.empty
    println "${id}: isolation, branch selection, production guard, delivery and failure handling OK"
}
