import acceptance.UnityAcceptance

// 独立验收入口。正式作业和通用共享步骤均不引用它。
def call(Map entry) {
    new UnityAcceptance(this).run(entry)
}
