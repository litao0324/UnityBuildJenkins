import acceptance.UnityAcceptance

// 独立验收入口。正式作业不调用验收逻辑。
def call(Map entry) {
    new UnityAcceptance(this).run(entry)
}

def prepareProfile(Map options, boolean failNas) {
    def adapter = new UnityAcceptance(this)
    adapter.prepare(options, failNas)
    return adapter
}
