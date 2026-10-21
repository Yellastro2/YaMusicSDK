package com.yellastrodev.yamusicsdk.network

import com.yellastrodev.yamusicsdk.YamLogger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/** Политика повторов: события не повторяются, реакции явно разрешают повтор после 429. */
internal enum class YamRetryPolicy(val retries: Int) {
    READ(2), REACTION(5), ONCE(0), EVENT(0), AUDIO(0),
}

/**
 * Общая пауза API одного аккаунта. После неё допускает один пробный запрос,
 * затем пять последовательных успешных запросов с интервалом 250мс.
 * Уже летящие ответы не снимают новую паузу и не умножают ступень backoff.
 */
internal class YamRateLimiter(
    private val logger: YamLogger,
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000 },
    private val sleep: suspend (Long) -> Unit = { delay(it) },
) {
    private val lock = Any()
    private var account: String? = null
    private var generation = 0L
    private var stage = -1
    private var until = 0L
    private var recovering = false
    private var successes = 0
    private var probe: CompletableDeferred<Unit>? = null

    /** Билет связывает ответ с аккаунтом, ступенью ограничения и пробным запросом. */
    private data class Ticket(
        val account: String,
        val generation: Long,
        val probe: CompletableDeferred<Unit>?,
    )

    /** Выполняет ограниченные повторы; callback получает Retry-After только при HTTP 429. */
    suspend fun execute(
        request: YamHttpRequest,
        token: String,
        attempt: suspend ((String?) -> Unit) -> YamResult<YamHttpResponse>,
    ): YamResult<YamHttpResponse> {
        val policy = request.retryPolicy
        if (policy == YamRetryPolicy.AUDIO) return attempt { }
        synchronized(lock) {
            if (account != token) {
                probe?.complete(Unit)
                account = token
                generation++
                stage = -1
                until = 0L
                recovering = false
                successes = 0
                probe = null
            }
        }
        repeat(policy.retries + 1) { index ->
            val ticket = acquire(token, policy) ?: return YamResult.Failure(
                synchronized(lock) {
                    if (account != token) YamError.Unauthorized else YamError.Http(429)
                },
            )
            var limited = false
            var successful = false
            val result = try {
                attempt { retryAfter ->
                    limited = true
                    recordLimit(ticket, retryAfter)
                }.also { successful = it is YamResult.Success }
            } finally {
                release(ticket, successful, limited)
            }
            if (!limited || index == policy.retries) return result
            logger.warning(TAG, "[execute] ${request.method} ${request.path}: повтор после 429 ${index + 1}/${policy.retries}")
        }
        error("Недостижимая ветка повторов")
    }

    /** Отменяемо ждёт общей паузы; события во время ограничения сразу отклоняются. */
    private suspend fun acquire(token: String, policy: YamRetryPolicy): Ticket? {
        while (true) {
            var waitMillis = 0L
            var waitProbe: CompletableDeferred<Unit>? = null
            val ticket = synchronized(lock) {
                if (account != token) return null
                waitMillis = if (recovering) (until - nowMillis()).coerceAtLeast(0L) else 0L
                if (policy == YamRetryPolicy.EVENT && recovering && (waitMillis > 0L || probe != null)) {
                    logger.debug(TAG, "[acquire] Событие пропущено во время ограничения API; очередь не создаётся")
                    return null
                }
                if (waitMillis > 0L) null
                else if (recovering && probe != null) {
                    waitProbe = probe
                    null
                } else {
                    val completion = if (recovering) CompletableDeferred<Unit>() else null
                    if (completion != null) probe = completion
                    Ticket(token, generation, completion)
                }
            }
            if (ticket != null) return ticket
            if (waitProbe != null) waitProbe!!.await() else sleep(waitMillis)
        }
    }

    /** Параллельные 429 одной ступени объединяются; серверная пауза может только увеличить срок. */
    private fun recordLimit(ticket: Ticket, retryAfter: String?) {
        val serverDelay = parseYamRetryAfter(retryAfter)
        synchronized(lock) {
            if (ticket.account != account) return
            if (ticket.generation == generation) {
                stage = (stage + 1).coerceAtMost(PAUSES.lastIndex)
                generation++
                recovering = true
                successes = 0
                until = maxOf(until, nowMillis() + PAUSES[stage])
            }
            if (serverDelay != null) until = maxOf(until, nowMillis() + serverDelay)
            logger.warning(TAG, "[recordLimit] HTTP 429: ступень=${stage + 1}, паузаМс=${(until - nowMillis()).coerceAtLeast(0)}, Retry-AfterМс=$serverDelay")
        }
    }

    /** Освобождает пробный слот даже при отмене; успех старого запроса не сбрасывает ограничение. */
    private fun release(ticket: Ticket, successful: Boolean, limited: Boolean) {
        synchronized(lock) {
            if (ticket.account == account && ticket.probe != null && probe === ticket.probe) {
                probe = null
                if (ticket.generation == generation && !limited) {
                    successes = if (successful) successes + 1 else 0
                    if (successes >= 5) {
                        recovering = false
                        stage = -1
                        logger.info(TAG, "[release] API восстановлено после 429")
                    } else until = maxOf(until, nowMillis() + 250L)
                }
            }
            ticket.probe?.complete(Unit)
        }
    }

    private companion object {
        const val TAG = "YamNetwork"
        val PAUSES = longArrayOf(3_000, 5_000, 10_000, 30_000, 60_000)
    }
}

/** Читает обе формы Retry-After: секунды или HTTP-дату; ошибочный заголовок игнорируется. */
internal fun parseYamRetryAfter(value: String?, wallTimeMillis: Long = System.currentTimeMillis()): Long? {
    val text = value?.trim() ?: return null
    text.toLongOrNull()?.let { seconds ->
        return seconds.takeIf { it >= 0L && it <= Long.MAX_VALUE / 1_000 }?.times(1_000)
    }
    return runCatching {
        (ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME)
            .toInstant().toEpochMilli() - wallTimeMillis).coerceAtLeast(0L)
    }.getOrNull()
}
