package com.capsopasme.minereality.vpn

import android.net.DnsResolver
import android.os.CancellationSignal
import android.system.ErrnoException
import io.nekohasekai.libbox.ExchangeContext
import io.nekohasekai.libbox.LocalDNSTransport
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * sing-box 的 "local" DNS 服务器：通过系统 DnsResolver 在底层网络上查询。
 * 只用于节点自身的域名和家里路由器的管理域名（应用的其他查询都经代理发往远端）。
 *
 * 切换网络时旧网络先消失、新网络几十到几百毫秒后才出现：这段空窗里等一小会儿再查，
 * 不立刻报错让正在重连的应用白白失败一次。
 *
 * 每次查询最多等 [TIMEOUT_S] 秒：系统解析器正常总会回调，但若某次没有回调，
 * 内核的这个线程不能被永久卡住。超时或取消后迟到的回调一律丢弃，不再碰 [ExchangeContext]。
 */
class LocalResolver(private val monitor: NetworkMonitor) : LocalDNSTransport {
    private val executor = Executor { it.run() }

    override fun raw(): Boolean = true

    /** 一次查询：保证 ctx 最多被回答一次，结束后迟到的回调直接丢弃。 */
    private class Query(private val ctx: ExchangeContext) {
        val signal = CancellationSignal()
        private val done = CountDownLatch(1)
        private val finished = AtomicBoolean(false)
        private val failure = AtomicReference<Throwable?>(null)

        init {
            ctx.onCancel { if (finished.compareAndSet(false, true)) { signal.cancel(); done.countDown() } }
        }

        fun answer(block: (ExchangeContext) -> Unit) {
            if (finished.compareAndSet(false, true)) {
                block(ctx)
                done.countDown()
            }
        }

        fun error(error: DnsResolver.DnsException) {
            val cause = error.cause
            if (cause is ErrnoException) answer { it.errnoCode(cause.errno) } else fail(error)
        }

        private fun fail(t: Throwable) {
            if (finished.compareAndSet(false, true)) {
                failure.set(t)
                done.countDown()
            }
        }

        fun await() {
            if (!done.await(TIMEOUT_S, TimeUnit.SECONDS)) {
                fail(IOException("local DNS timeout"))
                signal.cancel()
            }
            failure.get()?.let { throw it }
        }
    }

    override fun exchange(ctx: ExchangeContext, message: ByteArray) {
        val network = monitor.awaitDefaultNetwork(NETWORK_WAIT_MS) ?: throw IOException("no default network")
        val q = Query(ctx)
        DnsResolver.getInstance().rawQuery(
            network, message, DnsResolver.FLAG_NO_RETRY, executor, q.signal,
            object : DnsResolver.Callback<ByteArray> {
                override fun onAnswer(answer: ByteArray, rcode: Int) {
                    q.answer { if (rcode == 0) it.rawSuccess(answer) else it.errorCode(rcode) }
                }

                override fun onError(error: DnsResolver.DnsException) = q.error(error)
            },
        )
        q.await()
    }

    override fun lookup(ctx: ExchangeContext, network: String, domain: String) {
        val net = monitor.awaitDefaultNetwork(NETWORK_WAIT_MS) ?: throw IOException("no default network")
        val q = Query(ctx)
        val callback = object : DnsResolver.Callback<List<InetAddress>> {
            override fun onAnswer(answer: List<InetAddress>, rcode: Int) {
                q.answer {
                    if (rcode == 0) it.success(answer.mapNotNull { a -> a.hostAddress }.joinToString("\n")) else it.errorCode(rcode)
                }
            }

            override fun onError(error: DnsResolver.DnsException) = q.error(error)
        }
        val type = when {
            network.endsWith("4") -> DnsResolver.TYPE_A
            network.endsWith("6") -> DnsResolver.TYPE_AAAA
            else -> null
        }
        if (type != null) {
            DnsResolver.getInstance().query(net, domain, type, DnsResolver.FLAG_NO_RETRY, executor, q.signal, callback)
        } else {
            DnsResolver.getInstance().query(net, domain, DnsResolver.FLAG_NO_RETRY, executor, q.signal, callback)
        }
        q.await()
    }

    companion object {
        private const val TIMEOUT_S = 10L
        private const val NETWORK_WAIT_MS = 1000L
    }
}
