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
    checkout:{ opts -> ctx.gitOptions=opts; ctx.checkout=opts.scm.branches[0].name.toString(); [GIT_COMMIT:'abc'] },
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
                    versionName:'2.0.7',buildNumber:env.COMPAT_CODE,environment:ctx.front ?: 'Prod',network:ctx.network ?: 'Prod'])+(ctx.suffix ?: '')
            }
        }
        if (s.contains('COMPAT_SYMBOL_SCRIPT')) ctx.symbols=true
        if (s.contains('/tools/build-ios.sh')) {
            assert ctx.symbols || !ctx.workspace
            assert env.IOS_VERSION=='2.0.7' && env.IOS_CODE=='101'
            ctx.modes << env.IOS_MODE
            if (ctx.failBuild) throw new IllegalArgumentException('export failed')
        }
        if (s.contains('COMPAT_IOS_SCRIPT')) {
            ctx.modes << env.COMPAT_BUILD_TYPE
            assert (env.COMPAT_ISOLATED=='true')==(ctx.workspace!=null)
        }
        if (s.contains('COMPAT_UPLOAD_TOOL') || s.contains('FileTool') || s.contains('COMPAT_NAS_SCRIPT') || s.contains('curl ')) {
            assert !ctx.workspace
            ctx.live << s
            if (ctx.failAt && s.contains(ctx.failAt)) throw new IllegalArgumentException('delivery failed')
        }
        if (s=='exit 23') throw new IOException('NAS')
        if (s.contains('PlistBuddy')) return '2.0.7'
        return '123'
    },
    fileExists:{ path -> path.toString().endsWith('/symbols') || ctx.files.containsKey(path.toString()) },
    readFile:{ arg ->
        if (arg instanceof Map) return ctx.files[arg.file.toString()]
        if (arg=='AutoBuild.sh') return ctx.assignment+'\n'
        if (arg=='Assets/Editor/Env.txt') return ctx.bits ?: '11'
        assert arg=='proj.android/launcher/build.gradle'
        return 'versionName "2.0.7"\nversionCode 2097'
    },
    writeFile:{ opts -> ctx.files[opts.file.toString()]=opts.text },
    readJSON:{ opts -> ctx.files[opts.file.toString()] ?: [item:[ProduceName:ctx.job]] },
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
String out='compatibility-output/101/'
for (String id in ['arrowout-android','arrowout-ios','hexasort-android','hexasort-ios']) {
    String platform = id.endsWith('-ios') ? 'ios' : 'android'
    for (branch in [null,'origin/CI_MASTER','origin/other','origin/JenkinsBuild_Test','JenkinsBuild_Test']) {
        for (store in [true,false]) {
            reset(id,branch,store)
            entryScripts[id].run()
            assert ctx.workspace=='/workspace@isolated' && ctx.live.empty
            assert ctx.checkout=='*/'+(branch ?: 'CI_MASTER').replaceFirst('^origin/','')
            assert ctx.files[out+'build-manifest.json'].project==(id.startsWith('arrowout')?'ArrowOut':'HexaSort')
            assert ctx.exports==1 && ctx.manifest==manifestEntries.contains(id)
            assert ctx.stages.contains('Get VersionName')==!ctx.manifest
            assert ctx.archives.any { it.contains('packages/*') }
            def result=ctx.files[out+'build-manifest.json']
            assert result.profile==platform+'-test'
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
    // Changing only the source branch must never select a metadata reader.
    for (branch in ['origin/CI_MASTER','origin/JenkinsBuild_Test','origin/feature/example']) {
        reset(id,branch,true)
        core.call(job:id,profile:platform+'-test')
        assert !ctx.manifest && ctx.stages.containsAll(['Get VersionName','Get EnvName'])
        reset(id,branch,true)
        core.call(job:id,profile:platform+'-test',metadata:'manifest')
        assert ctx.manifest && ctx.workspace && ctx.live.empty
        assert !ctx.stages.intersect(['Get VersionName','Get EnvName'])
    }
    reset(id,'origin/JenkinsBuild_Test',true)
    reject { core.call(job:id) }
    reject { core.call(job:id,isolated:true) }
    reject { core.call(job:id,nasFailure:true) }
    reject { core.call(job:id,profile:platform+'-test',metadata:'unknown') }
    reject { binding.compatibilityDelivery.file([:], [isolated:true, deliveryMode:'live'], 'mock.apk') }
    reject { binding.compatibilityDelivery.notify([:], [isolated:false, deliveryMode:'skip']) }
    reject { core.call(job:id,recordDelivery:true) }
    binding.env.JOB_NAME=ctx.job
    reject { entryScripts[id].run() }
    reject { core.call(job:id,metadata:'manifest') }
    reject { core.call(job:id,revision:'a'*40) }
    core.call(job:id)
    assert !ctx.workspace && !ctx.manifest && !ctx.symbols
    assert ctx.live.size()==(id=='hexasort-android'?4:3)
    reset(id,'origin/JenkinsBuild_Test',true)
    core.call(job:id,profile:platform+'-delivery-test',revision:'a'*40)
    assert ctx.checkout=='a'*40 && ctx.live.empty
    assert ctx.files[out+'delivery-calls.json']*.tool==(ctx.ios ? ['TestFlight','FileTool','Notification'] :
        id=='hexasort-android'?['FileTool','FileTool','NAS','Notification']:['FileTool','FileTool','Notification'])
    if (id=='hexasort-android') {
        assert ctx.files[out+'firebase-symbols.json'] && ctx.files[out+'nas-upload-result.json']
        reset(id,'origin/CI_MASTER',false)
        core.call(job:id,profile:platform+'-delivery-test',nasFailure:true)
        assert ctx.unstable && ctx.live.empty && !ctx.files[out+'build-manifest.json'].nasVerified
    }
    reset(id,'origin/JenkinsBuild_Test',true)
    ctx.suffix='{}'
    reject { core.call(job:id,profile:platform+'-test',metadata:'manifest') }
    assert !ctx.stages.intersect(['Get VersionName','Build aab','Pos install','ArchiveArtifacts'])
    assert ctx.archives && ctx.live.empty
    println "${id}: branch-independent metadata, isolation, production guard, delivery and failure handling OK"
}

for (String id in ['traffic-android','traffic-ios']) {
    for (boolean store in [false, true]) {
        reset(id, 'origin/JenkinsBuild_Test', store)
        binding.env.JOB_NAME = ctx.job
        entryScripts[id].run()
        assert !ctx.workspace && ctx.manifest && ctx.exports == 1 && !ctx.symbols
        assert !ctx.stages.intersect(['Get VersionName', 'Get EnvName', 'Upload APK to NAS'])
        assert ctx.files['notification-route.txt'].contains('🚗Last Change:')
        assert ctx.checkout == '*/JenkinsBuild_Test'
        assert ctx.gitOptions.poll && ctx.gitOptions.changelog
        def remote = ctx.gitOptions.scm.userRemoteConfigs[0]
        assert remote.url == 'git@github.com:KKMobile/Traffic.git'
        assert remote.refspec == '+refs/heads/JenkinsBuild_Test:refs/remotes/origin/JenkinsBuild_Test'
        def clone = ctx.gitOptions.scm.extensions[0]
        assert clone.shallow && clone.noTags && clone.honorRefspec && clone.depth == 10
        assert ctx.live.count { it.contains('FileTool') } == (ctx.ios ? 1 : 2)
        assert ctx.live.count { it.contains('curl ') } == 1
        assert ctx.live.count { it.contains('COMPAT_UPLOAD_TOOL') } == (ctx.ios && store ? 1 : 0)
        if (ctx.ios) {
            assert ctx.modes == (store ? ['AppStore', 'AdHoc'] : ['AdHoc'])
            assert ctx.files['notification-route.txt'].contains('Traffic-2.0.7-101-101-release.ipa')
        } else {
            assert ctx.files['/mock/Desktop/AutoUploadSymbol/config.json'].item.SymbolPath ==
                '/workspace/Traffic/proj.android/unityLibrary/symbols'
            assert ctx.archives.any { it.endsWith('/packages/*') }
        }
    }
    for (branch in [null, 'origin/feature/example']) {
        reset(id, branch, false)
        binding.env.JOB_NAME = ctx.job
        ctx.suffix = '{}'
        reject { entryScripts[id].run() }
        assert ctx.checkout == (branch ? '*/feature/example' : '*/CI_MASTER')
        assert ctx.manifest && !ctx.live
    }
    reset(id, 'origin/JenkinsBuild_Test', false)
    reject { entryScripts[id].run() }
    binding.env.JOB_NAME = ctx.job
    ctx.suffix = '{}'
    reject { entryScripts[id].run() }
    assert !ctx.live && !ctx.stages.intersect(['Pos install', 'Build apk', 'ArchiveArtifacts'])
    println "${id}: production SCM, manifest validation and delivery routing OK"
}

for (String id in ['arrowout-ios','traffic-ios','hexasort-ios']) {
    def switches = [buildEngine:'shared', exportOptionsSource:'project']
    for (boolean custom in [true,false]) {
        for (boolean store in [true,false]) {
            reset(id,'origin/CI_MASTER',store)
            binding.params.IS_CUSTOM_VERSION=custom
            if (!custom) binding.params.VERSION_NAME='9.9.9'
            ctx.network='Sandbox'
            ctx.bits='10'
            core.call(job:id,profile:'ios-test',ios:switches)
            assert ctx.modes==[store?'Both':'AdHoc'] && ctx.live.empty && ctx.symbols
            assert ctx.archives.any { it.contains('logs/**') }
            assert ctx.files[out+'build-manifest.json'].network=='Sandbox'
            assert ctx.files[out+'build-manifest.json'].versionName=='2.0.7'
        }
    }
    reset(id,'origin/CI_MASTER',true)
    reject { core.call(job:id, profile:'ios-test', ios:switches) } // requested Sandbox, got Prod
    assert !ctx.modes && !ctx.live
    reset(id,'origin/CI_MASTER',true)
    binding.params.IS_CUSTOM_VERSION=false
    ctx.failBuild=true
    reject { core.call(job:id, profile:'ios-test', ios:switches) }
    assert ctx.archives.any { it.contains('logs/**') } && !ctx.live && ctx.modes==['Both']
    reset(id,'origin/CI_MASTER',true)
    reject { core.call(job:id,profile:'ios-test',ios:[buildEngine:'legacy',exportOptionsSource:'generated']) }
    reject { core.call(job:id,profile:'ios-test',ios:[buildEngine:'unknown']) }
    reject { core.call(job:id,profile:'ios-test',ios:[uploadTool:'other']) }
    binding.env.JOB_NAME=ctx.job
    reject { core.call(job:id,ios:switches) }
    for (String failAt in ['COMPAT_UPLOAD_TOOL','FileTool']) {
        reset(id,'origin/CI_MASTER',true)
        binding.env.JOB_NAME=ctx.job
        ctx.failAt=failAt
        reject { core.call(job:id) }
        assert ctx.live.size()==(failAt=='FileTool'?2:1)
        assert ctx.live.first().contains('COMPAT_UPLOAD_TOOL')
        assert !ctx.stages.contains('Notification')
    }
    println "${id}: shared archive modes, metadata, isolation, fallback and delivery failures OK"
}

def profile = binding.compatibilityProfile
def combined = profile.mergeIos([a:[one:1,two:true,children:[1,2],drop:5]], [a:[two:false,children:[7],drop:null]])
assert combined == [a:[one:1,two:false,children:[7]]]
for (id in ['arrowout-ios','traffic-ios','hexasort-ios']) {
    reset(id,'origin/CI_MASTER',true)
    ctx.bits='10'
    ctx.network='Sandbox'
    core.call(job:id,profile:'ios-test',ios:[buildEngine:'shared',exportOptionsSource:'generated'])
    def config=ctx.files[out+'tools/config.json']
    assert config.export.methods.AppStore=='app-store-connect' && config.export.uploadSymbols==false
    assert config.exportOptionsSource=='generated' && config.signing.targets.size()==2
    if (id=='arrowout-ios') {
        assert config.export.overrides.AdHoc.containsKey('uploadSymbols')
        assert config.export.overrides.AdHoc.uploadSymbols==null
    }
    def raw = yaml.load(new File("resources/unityci/compatibility/jobs/${id}.yml").text)
    // An isolated profile cannot grant App Store exports to an Ad Hoc-only job.
    for (String selected in ['ios-test','ios-delivery-test']) {
        def adhoc = profile.resolve(raw + [profile:'ios-adhoc'], selected)
        assert !adhoc.allowAppStore && !adhoc.delivery.testFlight.enabled
        assert adhoc.execution=='isolated' && adhoc.archive
        reject { profile.resolve(raw + [profile:selected]) }
    }
    raw.ios.buildEngine='shared'
    raw.ios.remove('stages')
    assert profile.resolve(raw).ios.buildEngine=='shared'
    raw.ios.signing.targets << raw.ios.signing.targets.first()
    reject { profile.resolve(raw) }
    println "${id}: generated options, nested overrides and mandatory signing targets OK"
}

for (String id in ['arrowout-ios', 'traffic-ios', 'hexasort-ios']) {
    for (String bits in ['00','01','10','11']) {
        reset(id,'origin/CI_MASTER',true)
        ctx.bits=bits
        binding.params.ENV_NAME=bits[0]=='1'?'Prod':'Sandbox'
        ctx.network=binding.params.NET_ENV_NAME=bits[1]=='1'?'Prod':'Sandbox'
        ctx.front=binding.params.ENV_NAME
        core.call(job:id,profile:'ios-delivery-test',ios:[buildEngine:'shared',exportOptionsSource:'generated'])
        def result=ctx.files[out+'build-manifest.json']
        assert result.environment==ctx.front && result.network==ctx.network
        def calls=ctx.files[out+'delivery-calls.json']
        assert calls*.tool==['TestFlight','FileTool','Notification'] && ctx.live.empty
        assert calls[0].arguments[0].endsWith('/AppStore/'+ctx.files[out+'tools/config.json'].ipaBaseName+'.ipa')
        assert calls[1].arguments[3]==ctx.front
        assert calls[2].arguments[0].contains('当前后台环境为： '+ctx.network)
    }
    reset(id,'origin/CI_MASTER',false)
    ctx.files[out[0..-2]]='existing attempt'
    reject { core.call(job:id, profile:'ios-test', ios:[buildEngine:'shared']) }
    assert ctx.exports==0 && !ctx.archives && !ctx.live
    println "${id}: 00/01/10/11, recorded delivery and stale output rejection OK"
}

// Explicit test profiles reuse the project delivery choices but never real delivery.
for (String id in ['arrowout-android','hexasort-android','traffic-android','arrowout-ios','hexasort-ios','traffic-ios']) {
    String platform = id.endsWith('-ios') ? 'ios' : 'android'
    for (boolean record in [false,true]) {
        String selected = platform + (record ? '-delivery-test' : '-test')
        for (boolean store in [false,true]) {
            reset(id,'origin/JenkinsBuild_Test',store)
            core.call(job:id,profile:selected,revision:'b'*40)
            def result = ctx.files[out+'build-manifest.json']
            assert result.profile==selected && result.execution=='isolated'
            assert result.deliveryMode==(record?'record':'skip')
            assert result.appStore==(ctx.ios && store)
            assert ctx.checkout=='b'*40 && ctx.workspace=='/workspace@isolated'
            assert ctx.manifest==id.startsWith('traffic-')
            assert ctx.live.empty && ctx.archives.any { it.contains('packages/*') }
            if (ctx.ios) assert ctx.symbols
            def calls = ctx.files[out+'delivery-calls.json']
            if (record) {
                def expected = ctx.ios ? (store?['TestFlight','FileTool']:['FileTool']) : ['FileTool','FileTool']
                if (id=='hexasort-android') expected << 'NAS'
                expected << 'Notification'
                assert calls*.tool==expected
            } else {
                assert !calls
            }
        }
    }
    reset(id,'origin/CI_MASTER',true)
    String daily = platform + '-test'
    for (bad in [null,'','unknown','ios-release','android-internal',ctx.ios?'android-test':'ios-test']) {
        reject { core.call(job:id,profile:bad) }
    }
    reject { core.call(job:id,profile:daily,isolated:false) }
    reject { core.call(job:id,profile:daily,nasFailure:true) }
    reject { core.call(job:id,profile:daily,nasFailure:'false') }
    reject { core.call(job:id,profile:daily,deliveryMode:'live') }
    reject { core.call(job:id,profile:daily,execution:'standard') }
    reject { core.call(job:id,profile:daily,recordDelivery:true) }
    binding.env.JOB_NAME=ctx.job
    reject { core.call(job:id,profile:daily) }
    reject { core.call(job:id,profile:platform+'-delivery-test') }
    reject { core.call(job:id,profile:ctx.ios?'ios-adhoc':'android-build-only') }
    String standard = ctx.ios ? 'ios-release' : 'android-internal'
    reject { core.call(job:id,profile:standard,nasFailure:false) }
    reject { core.call(job:id,profile:standard,revision:'a'*40) }
    assert ctx.exports==0 && !ctx.live
    core.call(job:id,profile:standard)
    assert ctx.exports==1 && !ctx.workspace && ctx.live && !ctx.files[out+'delivery-calls.json']
    println "${id}: standard and test profiles, delivery recording and production guards OK"
}
reset('hexasort-android','origin/CI_MASTER',false)
core.call(job:'hexasort-android',profile:'android-delivery-test',nasFailure:true)
assert ctx.unstable && ctx.live.empty && !ctx.files[out+'build-manifest.json'].nasVerified
reset('arrowout-android','origin/CI_MASTER',false)
reject { core.call(job:'arrowout-android',profile:'android-delivery-test',nasFailure:true) }
