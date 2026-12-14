package stirling.software.common.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.lang.reflect.Field;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

class SseEmitterTest {

    @Test
    void timeoutCompletesEmitter() throws Exception {
        SseEmitter emitter = new SseEmitter(10L);
        CountDownLatch timeoutFired = new CountDownLatch(1);
        CountDownLatch completed = new CountDownLatch(1);
        emitter.onTimeout(timeoutFired::countDown);
        emitter.onCompletion(completed::countDown);
        emitter.toMulti().subscribe().with(item -> {}, failure -> {}, completed::countDown);

        assertThat(timeoutFired.await(5, TimeUnit.SECONDS)).as("timeout callback fired").isTrue();
        assertThat(completed.await(5, TimeUnit.SECONDS)).as("emitter completed").isTrue();
        assertThatThrownBy(() -> emitter.send("probe")).isInstanceOf(IOException.class);
    }

    @Test
    void throwingTimeoutCallbackStillCompletesEmitter() throws Exception {
        SseEmitter emitter = new SseEmitter(10L);
        CountDownLatch timeoutFired = new CountDownLatch(1);
        CountDownLatch completed = new CountDownLatch(1);
        emitter.onTimeout(
                () -> {
                    timeoutFired.countDown();
                    throw new IllegalStateException("boom");
                });
        emitter.onCompletion(completed::countDown);
        emitter.toMulti().subscribe().with(item -> {}, failure -> {}, completed::countDown);

        assertThat(timeoutFired.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(completed.await(5, TimeUnit.SECONDS)).isTrue();
        assertThatThrownBy(() -> emitter.send("probe")).isInstanceOf(IOException.class);
    }

    @Test
    void completeBeforeSubscribeSchedulesNoTimeoutTimer() throws Exception {
        SseEmitter emitter = new SseEmitter(60_000L);
        emitter.complete();
        emitter.toMulti();

        Field timeoutTask = SseEmitter.class.getDeclaredField("timeoutTask");
        timeoutTask.setAccessible(true);
        assertThat(timeoutTask.get(emitter)).isNull();
        assertThatThrownBy(() -> emitter.send("probe")).isInstanceOf(IOException.class);
    }

    @Test
    void timeoutCallbackCompletingTheEmitterRunsCompletionOnce() throws Exception {
        SseEmitter emitter = new SseEmitter(1L);
        CountDownLatch completed = new CountDownLatch(1);
        AtomicInteger timeoutCalls = new AtomicInteger();
        AtomicInteger completionCalls = new AtomicInteger();
        emitter.onTimeout(
                () -> {
                    timeoutCalls.incrementAndGet();
                    emitter.complete();
                });
        emitter.onCompletion(
                () -> {
                    completionCalls.incrementAndGet();
                    completed.countDown();
                });
        emitter.toMulti().subscribe().with(item -> {}, failure -> {}, completed::countDown);

        assertThat(completed.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(timeoutCalls).hasValue(1);
        assertThat(completionCalls).hasValue(1);
    }

    @Test
    void timerRunsOnVirtualThreads() throws Exception {
        Field timerField = SseEmitter.class.getDeclaredField("TIMER");
        timerField.setAccessible(true);
        ScheduledExecutorService timer = (ScheduledExecutorService) timerField.get(null);
        CountDownLatch ran = new CountDownLatch(1);
        AtomicBoolean virtual = new AtomicBoolean(false);
        timer.execute(
                () -> {
                    virtual.set(Thread.currentThread().isVirtual());
                    ran.countDown();
                });

        assertThat(ran.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(virtual.get()).as("SseEmitter TIMER thread is virtual").isTrue();
    }
}
