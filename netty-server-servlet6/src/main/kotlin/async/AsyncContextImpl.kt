package com.mingliqiye.web.netty.servlet.async

import com.mingliqiye.web.netty.servlet.core.ServletContainer
import com.mingliqiye.web.netty.servlet.http.HttpServletRequestImpl
import com.mingliqiye.web.netty.servlet.http.HttpServletResponseImpl
import com.mingliqiye.web.netty.server.io.Responses
import jakarta.servlet.AsyncContext
import jakarta.servlet.AsyncEvent
import jakarta.servlet.AsyncListener
import jakarta.servlet.ServletRequest
import jakarta.servlet.ServletResponse
import kotlinx.coroutines.launch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * AsyncContext 实现：startAsync 后请求脱离容器同步流程，由此对象接管响应完成时机。
 *
 * [complete] 写出响应并收尾（排水 body、requestDestroyed、在途计数递减）；
 * [dispatch] 以 ASYNC 分发类型重走 Filter 链；超时/错误先通知 AsyncListener，
 * 监听器未自行 complete 时兜底 sendError(500) 后 complete。
 */
internal class AsyncContextImpl(
	val request: HttpServletRequestImpl,
	val response: HttpServletResponseImpl,
	private val container: ServletContainer,
	private val originalRequest: ServletRequest,
	private val originalResponse: ServletResponse,
) : AsyncContext {
	companion object {
		private val log = com.mingliqiye.logger.Loggers.getLogger<AsyncContextImpl>()
	}

	private val listeners = CopyOnWriteArrayList<AsyncListener>()

	/** complete 幂等守卫：CAS 保证写响应、收尾清理与在途计数递减只执行一次。 */
	private val completedFlag = AtomicBoolean(false)

	/** 是否已完成（complete 已执行）。 */
	val completed: Boolean get() = completedFlag.get()

	@Volatile
	private var timeout = container.config.asyncTimeoutMillis

	/** 定时任务代际：setTimeout 重排后自增，使已在执行的旧任务作废（cancel 无法中止已开始的任务）。 */
	internal val timeoutGeneration = AtomicInteger()

	internal var timeoutFuture: ScheduledFuture<*>? = null

	override fun getRequest(): ServletRequest = originalRequest

	override fun getResponse(): ServletResponse = originalResponse

	override fun hasOriginalRequestAndResponse(): Boolean =
		originalRequest === request && originalResponse === response

	override fun dispatch() {
		dispatch(request.requestURI)
	}

	override fun dispatch(path: String) {
		container.scope.launch {
			container.dispatchAsync(this@AsyncContextImpl, path)
		}
	}

	override fun dispatch(context: jakarta.servlet.ServletContext, path: String) {
		dispatch(path)
	}

	override fun complete() {
		// 原子守卫：即使多个线程同时 complete（监听器里再调用、超时与业务线程竞争）也只执行一次，
		// 避免响应被写两次、requestDestroyed 与在途计数递减重复触发
		if (!completedFlag.compareAndSet(false, true)) return
		log.debug { "Async complete for ${request.requestURI}" }
		cancelTimeout()
		try {
			if (response.isError) {
				container.performErrorDispatch(request, response)
			}
			if (response.isStreaming) {
				response.finishStream()
			} else {
				Responses.write(request.ctx, request.nettyRequest, response.toFullHttpResponse())
			}
		} finally {
			// 收尾只发生一次：CAS 已保证 complete 单次进入，handle() 对 "进入过异步" 的请求不再收尾
			container.finishAsyncRequest(request)
		}
		val event = AsyncEvent(this, request, response)
		listeners.forEach { it.onComplete(event) }
	}

	override fun start(run: Runnable) {
		container.scope.launch { run.run() }
	}

	override fun addListener(listener: AsyncListener) {
		listeners.add(listener)
	}

	override fun addListener(listener: AsyncListener, request: ServletRequest, response: ServletResponse) {
		listeners.add(listener)
	}

	override fun <T : AsyncListener> createListener(clazz: Class<T>): T =
		clazz.getDeclaredConstructor().newInstance()

	override fun setTimeout(timeout: Long) {
		this.timeout = timeout
		log.debug { "Async timeout set to ${timeout}ms for ${request.requestURI}" }
		// 定时任务在 startAsync 时按当时的值登记了一次，必须按新值重排：
		// timeout<=0（规范=不超时）时只撤销旧任务不重排，getTimeout 与实际计时保持一致
		container.scheduleAsyncTimeout(this)
	}

	override fun getTimeout(): Long = timeout

	/**
	 * 撤销已登记的定时任务并作废在途任务（`cancel` 无法中止已开始执行的任务，改由代际判据作废）。
	 * setTimeout 重排、dispatch 重入与 complete 收尾共用，返回作废后的新代际。
	 */
	internal fun cancelTimeout(): Int {
		val generation = timeoutGeneration.incrementAndGet()
		timeoutFuture?.cancel(false)
		timeoutFuture = null
		return generation
	}

	internal fun fireTimeout(generation: Int) {
		// 代际不符说明期间调用过 setTimeout 重排，本次旧任务作废，不能按旧值把请求判定超时
		if (completed || generation != timeoutGeneration.get()) return
		log.debug { "Async timeout (${timeout}ms) for ${request.requestURI}" }
		val event = AsyncEvent(this, request, response)
		listeners.forEach { it.onTimeout(event) }
		if (!completed) {
			if (!response.isCommitted) {
				response.sendError(500, "Async timeout")
			}
			complete()
		}
	}

	internal fun fireError(throwable: Throwable) {
		if (completed) return
		log.debug { "Async error for ${request.requestURI}: $throwable" }
		val event = AsyncEvent(this, request, response, throwable)
		listeners.forEach { it.onError(event) }
		if (!completed) {
			if (!response.isCommitted) {
				response.sendError(500)
			}
			complete()
		}
	}
}