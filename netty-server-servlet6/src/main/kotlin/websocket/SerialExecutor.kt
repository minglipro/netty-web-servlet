package com.mingliqiye.web.netty.servlet.websocket

import java.util.ArrayDeque
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

/**
 * 串行执行器：把提交的任务**按提交顺序**逐个交给 [delegate] 执行，同一时刻最多只有一个在跑。
 *
 * 用途：WebSocket 的端点回调（onOpen/onMessage/onClose/onError）必须离开 Netty 事件循环
 * （否则阻塞业务会卡死 I/O 线程），但**同一会话内的消息顺序必须保持不变**。
 * 直接在共享线程池上 `execute` 会并发执行同一会话的回调，破坏顺序；本类通过
 * "一个在跑、其余排队"保证顺序，同时把执行线程让给线程池。
 */
internal class SerialExecutor(private val delegate: Executor) : Executor {

	private val queue = ArrayDeque<Runnable>()

	/** 当前已提交给 [delegate] 的任务；非 null 表示有任务在跑或已排队。 */
	private var active: Runnable? = null

	override fun execute(command: Runnable) {
		synchronized(this) {
			queue.addLast(
				Runnable {
					try {
						command.run()
					} finally {
						scheduleNext()
					}
				}
			)
			if (active == null) {
				scheduleNext()
			}
		}
	}

	/** 取出下一个任务交给 delegate；调用方必须持有锁。 */
	private fun scheduleNext() {
		val next = queue.pollFirst()
		active = next
		if (next == null) return
		try {
			delegate.execute(next)
		} catch (e: RejectedExecutionException) {
			// 线程池已关闭（容器停机）：丢弃剩余任务，避免队列永久卡住。
			active = null
			queue.clear()
		}
	}
}
