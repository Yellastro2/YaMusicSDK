package com.yellastrodev.yamusicsdk.network

import com.yellastrodev.yamusicsdk.NoOpYamLogger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Проверяет backoff, конкурирующие ответы, отмену и отдельную политику событий/аудио. */
class YamRateLimiterTest {
    /** Виртуальное время позволяет проверять минуты ожидания без реальных задержек. */
    private class Fixture {
        var now = 0L
        val pauses = mutableListOf<Long>()
        val limiter = YamRateLimiter(NoOpYamLogger, { now }) { millis ->
            pauses += millis
            now += millis
        }
    }

    /** Создаёт запрос с явной политикой, не зависящей от HTTP-метода. */
    private fun request(policy: YamRetryPolicy) =
        YamHttpRequest(YamHttpMethod.POST, "/test", retryPolicy = policy)

    /** Реакция имеет пять повторов и завершается ошибкой, а не вечной очередью. */
    @Test
    fun reactionUsesAllFivePausesAndStops() = runBlocking {
        val f = Fixture()
        var calls = 0
        val result = f.limiter.execute(request(YamRetryPolicy.REACTION), "account") { limited ->
            calls++
            limited(null)
            YamResult.Failure(YamError.Http(429))
        }
        assertEquals(6, calls)
        assertEquals(listOf(3_000L, 5_000L, 10_000L, 30_000L, 60_000L), f.pauses)
        assertEquals(YamResult.Failure(YamError.Http(429)), result)
    }

    /** Серверный срок имеет приоритет над более короткой локальной паузой. */
    @Test
    fun readRespectsRetryAfterAndHasOnlyTwoRetries() = runBlocking {
        val f = Fixture()
        var calls = 0
        f.limiter.execute(request(YamRetryPolicy.READ), "account") { limited ->
            calls++
            limited("20")
            YamResult.Failure(YamError.Http(429))
        }
        assertEquals(3, calls)
        assertEquals(listOf(20_000L, 20_000L), f.pauses)
    }

    /** События не копятся, а запрос аудио не ждёт паузу и не снимает её своим успехом. */
    @Test
    fun eventsAreDroppedAndAudioBypassesCooldown() = runBlocking {
        val f = Fixture()
        f.limiter.execute(request(YamRetryPolicy.ONCE), "account") { limited ->
            limited(null)
            YamResult.Failure(YamError.Http(429))
        }
        var eventCalls = 0
        repeat(2) {
            val result = f.limiter.execute(request(YamRetryPolicy.EVENT), "account") {
                eventCalls++
                YamResult.Success(YamHttpResponse(200, ""))
            }
            assertEquals(YamResult.Failure(YamError.Http(429)), result)
            f.limiter.execute(request(YamRetryPolicy.AUDIO), "account") {
                YamResult.Success(YamHttpResponse(200, ""))
            }
        }
        assertEquals(0, eventCalls)
        assertTrue(f.pauses.isEmpty())
    }

    /** После срока паузы новое событие может проверить API без открытия другого экрана. */
    @Test
    fun freshEventCanProbeAfterCooldown() = runBlocking {
        val f = Fixture()
        f.limiter.execute(request(YamRetryPolicy.EVENT), "account") { limited ->
            limited(null)
            YamResult.Failure(YamError.Http(429))
        }
        f.now = 3_000L
        var calls = 0
        val result = f.limiter.execute(request(YamRetryPolicy.EVENT), "account") {
            calls++
            YamResult.Success(YamHttpResponse(200, ""))
        }
        assertEquals(1, calls)
        assertTrue(result is YamResult.Success)
        assertTrue(f.pauses.isEmpty())
    }

    /** Реакция не повторяется при сетевой неопределённости или ином HTTP-отказе. */
    @Test
    fun mutationDoesNotRetryTimeoutOrServerError() = runBlocking {
        for (error in listOf(YamError.Timeout, YamError.Http(500))) {
            val f = Fixture()
            var calls = 0
            f.limiter.execute(request(YamRetryPolicy.REACTION), "account") {
                calls++
                YamResult.Failure(error)
            }
            assertEquals(1, calls)
            assertTrue(f.pauses.isEmpty())
        }
    }

    /** Два уже летящих 429 дают одну ступень, а не два последовательных увеличения. */
    @Test
    fun concurrentRejectionsShareOnePause() = runBlocking {
        val f = Fixture()
        val release = CompletableDeferred<Unit>()
        val old = launch(start = CoroutineStart.UNDISPATCHED) {
            f.limiter.execute(request(YamRetryPolicy.ONCE), "account") { limited ->
                release.await()
                limited(null)
                YamResult.Failure(YamError.Http(429))
            }
        }
        f.limiter.execute(request(YamRetryPolicy.ONCE), "account") { limited ->
            limited(null)
            YamResult.Failure(YamError.Http(429))
        }
        release.complete(Unit)
        old.join()
        f.limiter.execute(request(YamRetryPolicy.ONCE), "account") {
            YamResult.Success(YamHttpResponse(200, ""))
        }
        assertEquals(listOf(3_000L), f.pauses)
    }

    /** Отмена пробного запроса освобождает слот для следующего ожидающего запроса. */
    @Test
    fun cancelledProbeDoesNotLockQueue() = runBlocking {
        val f = Fixture()
        f.limiter.execute(request(YamRetryPolicy.ONCE), "account") { limited ->
            limited(null)
            YamResult.Failure(YamError.Http(429))
        }
        val probe = launch(start = CoroutineStart.UNDISPATCHED) {
            f.limiter.execute(request(YamRetryPolicy.ONCE), "account") {
                CompletableDeferred<Unit>().await()
                YamResult.Success(YamHttpResponse(200, ""))
            }
        }
        probe.cancelAndJoin()
        val result = f.limiter.execute(request(YamRetryPolicy.ONCE), "account") {
            YamResult.Success(YamHttpResponse(200, ""))
        }
        assertTrue(result is YamResult.Success)
    }

    /** Успешный ответ запроса, начатого до 429, не открывает отправку событий. */
    @Test
    fun oldSuccessDoesNotClearNewLimit() = runBlocking {
        val f = Fixture()
        val release = CompletableDeferred<Unit>()
        val old = launch(start = CoroutineStart.UNDISPATCHED) {
            f.limiter.execute(request(YamRetryPolicy.ONCE), "account") {
                release.await()
                YamResult.Success(YamHttpResponse(200, ""))
            }
        }
        f.limiter.execute(request(YamRetryPolicy.ONCE), "account") { limited ->
            limited(null)
            YamResult.Failure(YamError.Http(429))
        }
        release.complete(Unit)
        old.join()
        val result = f.limiter.execute(request(YamRetryPolicy.EVENT), "account") {
            error("Событие не должно уйти в сеть")
        }
        assertEquals(YamResult.Failure(YamError.Http(429)), result)
    }

    /** Ожидающие запросы не стартуют одновременно; пять успехов открывают события. */
    @Test
    fun recoverySerializesProbesAndThenOpensEvents() = runBlocking {
        val f = Fixture()
        f.limiter.execute(request(YamRetryPolicy.ONCE), "account") { limited ->
            limited(null)
            YamResult.Failure(YamError.Http(429))
        }
        val release = CompletableDeferred<Unit>()
        val first = launch(start = CoroutineStart.UNDISPATCHED) {
            f.limiter.execute(request(YamRetryPolicy.ONCE), "account") {
                release.await()
                YamResult.Success(YamHttpResponse(200, ""))
            }
        }
        var secondStarted = false
        val second = launch(start = CoroutineStart.UNDISPATCHED) {
            f.limiter.execute(request(YamRetryPolicy.ONCE), "account") {
                secondStarted = true
                YamResult.Success(YamHttpResponse(200, ""))
            }
        }
        assertEquals(false, secondStarted)
        release.complete(Unit)
        first.join()
        second.join()
        repeat(3) {
            f.limiter.execute(request(YamRetryPolicy.ONCE), "account") {
                YamResult.Success(YamHttpResponse(200, ""))
            }
        }
        val result = f.limiter.execute(request(YamRetryPolicy.EVENT), "account") {
            YamResult.Success(YamHttpResponse(200, ""))
        }
        assertTrue(result is YamResult.Success)
        assertEquals(listOf(3_000L, 250L, 250L, 250L, 250L), f.pauses)
    }

    /** Поддерживаются секунды и HTTP-даты, отрицательные и ошибочные значения отвергаются. */
    @Test
    fun retryAfterParsesBothFormats() {
        assertEquals(5_000L, parseYamRetryAfter("5", 0))
        assertEquals(5_000L, parseYamRetryAfter("Thu, 1 Jan 1970 00:00:05 GMT", 0))
        assertEquals(null, parseYamRetryAfter("-1", 0))
        assertEquals(null, parseYamRetryAfter("invalid", 0))
        assertEquals(null, parseYamRetryAfter(Long.MAX_VALUE.toString(), 0))
    }
}
