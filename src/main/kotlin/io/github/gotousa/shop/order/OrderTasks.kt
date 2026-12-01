package io.github.gotousa.shop.order

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.task.TaskExecutor
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor
import org.springframework.stereotype.Component
import org.springframework.transaction.event.TransactionPhase
import org.springframework.transaction.event.TransactionalEventListener
import java.time.Clock
import java.time.Duration
import java.time.OffsetDateTime
import java.util.concurrent.atomic.AtomicLong

/**
 * Celery settings of the Django task, as properties.
 * `max_retries=3, default_retry_delay=10`; Beat runs the republisher every 2 minutes;
 * `ORDER_REPUBLISH_AFTER_MINUTES=5`, `ORDER_PAYMENT_TIMEOUT_MINUTES=30`.
 */
@ConfigurationProperties("shop.order")
data class OrderTaskProperties(
	val maxRetries: Int = 3,
	val retryDelay: Duration = Duration.ofSeconds(10),
	val republishInterval: Duration = Duration.ofMinutes(2),
	val republishAfter: Duration = Duration.ofMinutes(5),
	val giveUpAfter: Duration = Duration.ofMinutes(30),
)

/** Hands an order to background processing. The Celery `.delay()` counterpart. */
fun interface OrderTaskDispatcher {
	fun dispatch(orderId: Long, cartId: Long)
}

@Configuration
@EnableConfigurationProperties(OrderTaskProperties::class)
class OrderTaskConfiguration {

	/**
	 * Worker threads for order tasks. Unlike a Celery broker, the queue lives in memory: tasks
	 * waiting here are lost if the process stops. [StalledOrderRepublisher] picks those orders up.
	 */
	@Bean
	fun orderTaskExecutor(): ThreadPoolTaskExecutor = ThreadPoolTaskExecutor().apply {
		corePoolSize = 4
		maxPoolSize = 4
		queueCapacity = 1000
		setThreadNamePrefix("order-task-")
	}
}

/**
 * Runs [OrderProcessor.process] on the order executor, retrying on exceptions like the Celery task
 * (`raise self.retry(exc=e)`). Each attempt is a new transaction. After the last retry the order stays
 * pending with no items, which is exactly what [StalledOrderRepublisher] looks for.
 */
@Component
class ExecutorOrderTaskDispatcher(
	@Qualifier("orderTaskExecutor") private val executor: TaskExecutor,
	private val processor: OrderProcessor,
	private val properties: OrderTaskProperties,
) : OrderTaskDispatcher {
	private val log = LoggerFactory.getLogger(javaClass)

	/** Attempts that failed and were retried. A deadlock would show up here, not as a lost order. */
	val retries = AtomicLong()

	override fun dispatch(orderId: Long, cartId: Long) {
		executor.execute { runWithRetries(orderId, cartId) }
	}

	private fun runWithRetries(orderId: Long, cartId: Long) {
		var attempt = 0
		while (true) {
			try {
				processor.process(orderId, cartId)
				return
			} catch (e: Exception) {
				if (attempt >= properties.maxRetries) {
					log.error("order task gave up: order_id={}, attempts={}", orderId, attempt + 1, e)
					return
				}
				attempt++
				retries.incrementAndGet()
				log.warn("order task failed, retry {}/{}: order_id={}, error={}", attempt, properties.maxRetries, orderId, e.toString())
				Thread.sleep(properties.retryDelay.toMillis())
			}
		}
	}
}

/**
 * Dispatches the task only after the order transaction commits, so the worker can always see the
 * order (Django: `.delay()` called after the `atomic` block). A dispatch failure is logged and not
 * rethrown: the order is already committed, and the republisher will dispatch it again.
 */
@Component
class OrderPlacedListener(private val dispatcher: OrderTaskDispatcher) {
	private val log = LoggerFactory.getLogger(javaClass)

	@TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
	fun onOrderPlaced(event: OrderPlacedEvent) {
		try {
			dispatcher.dispatch(event.orderId, event.cartId)
		} catch (e: Exception) {
			log.error("order task dispatch failed (waiting for republish): order_id={}", event.orderId, e)
		}
	}
}

data class RepublishResult(val candidates: Int, val republished: Int, val abandoned: Int, val skipped: Int, val errors: List<String>)

/**
 * Port of Django `republish_stalled_orders`: orders still pending with no items after
 * [OrderTaskProperties.republishAfter] are dispatched again; after [OrderTaskProperties.giveUpAfter]
 * they are closed as failed and the cart is given back, so a task that keeps failing for the same
 * reason is not dispatched forever.
 */
@Component
class StalledOrderRepublisher(
	private val orders: OrderRepository,
	private val processor: OrderProcessor,
	private val dispatcher: OrderTaskDispatcher,
	private val properties: OrderTaskProperties,
	private val clock: Clock,
) {
	private val log = LoggerFactory.getLogger(javaClass)

	fun run(): RepublishResult {
		val now = OffsetDateTime.now(clock)
		val giveUpCutoff = now - properties.giveUpAfter
		val candidates = orders.findStalled(createdBefore = now - properties.republishAfter)

		var republished = 0
		var abandoned = 0
		var skipped = 0
		val errors = mutableListOf<String>()
		for (order in candidates) {
			val orderId = order.id!!
			try {
				when {
					order.createdAt < giveUpCutoff -> if (processor.abandonStalled(orderId)) abandoned++ else skipped++
					// Without the cart the task cannot run; the give-up branch closes it later.
					order.cartId == null -> skipped++
					else -> {
						dispatcher.dispatch(orderId, order.cartId!!)
						republished++
						log.warn("stalled order republished: order_id={}, cart_id={}", orderId, order.cartId)
					}
				}
			} catch (e: Exception) {
				errors += "order_id=$orderId: $e"
				log.error("stalled order republish failed: order_id={}", orderId, e)
			}
		}
		return RepublishResult(candidates.size, republished, abandoned, skipped, errors)
	}
}

/** The Celery Beat entry. Off with `shop.order.republish-enabled=false` (tests call [StalledOrderRepublisher.run] directly). */
@Configuration
@EnableScheduling
@ConditionalOnProperty("shop.order.republish-enabled", havingValue = "true", matchIfMissing = true)
class RepublishSchedule(private val republisher: StalledOrderRepublisher) {

	@Scheduled(fixedDelayString = "\${shop.order.republish-interval:PT2M}")
	fun republishStalledOrders() {
		republisher.run()
	}
}
