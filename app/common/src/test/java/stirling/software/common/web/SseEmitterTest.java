package stirling.software.common.web;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

class SseEmitterTest {

    @Test
    void timeoutCompletesEmitter() throws Exception {
        SseEmitter emitter = new SseEmitter(10L);
        CountDownLatch timeoutFired = new CountDownLatch(1);
        emitter.onTimeout(timeoutFired::countDown);
        emitter.toMulti();

        assertTrue(timeoutFired.await(5, TimeUnit.SECONDS), "timeout callback never fired");
        awaitCompletion(emitter);
    }

    @Test
    void throwingTimeoutCallbackStillCompletesEmitter() throws Exception {
        SseEmitter emitter = new SseEmitter(10L);
        CountDownLatch timeoutFired = new CountDownLatch(1);
        emitter.onTimeout(
                () -> {
                    timeoutFired.countDown();
                    throw new IllegalStateException("boom");
                });
        emitter.toMulti();

        assertTrue(timeoutFired.await(5, TimeUnit.SECONDS), "timeout callback never fired");
        awaitCompletion(emitter);
    }

    // send() throws once the emitter is done, which is the observable completion signal
    // without needing a subscriber.
    private static void awaitCompletion(SseEmitter emitter) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            try {
                emitter.send("probe");
            } catch (IOException completed) {
                return;
            }
            Thread.sleep(10);
        }
        fail("emitter never completed");
    }
}
