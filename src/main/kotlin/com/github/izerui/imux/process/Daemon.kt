package com.github.izerui.imux.process

/** 起一个守护线程跑 [body]：读写 CLI 的管道用，不拖住 IDE 退出。 */
internal fun daemon(name: String, body: () -> Unit) {
    Thread(body, name).apply { isDaemon = true }.start()
}

/** stderr 最多保留的字符数。 */
internal const val MAX_STDERR_CHARS = 4_000
