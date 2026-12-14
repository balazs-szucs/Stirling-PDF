package stirling.software.common.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.lenient;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import stirling.software.common.service.ResourceMonitor.ResourceStatus;
import stirling.software.common.test.ReflectionTestUtils;
import stirling.software.common.web.ResponseEntity;

@ExtendWith(MockitoExtension.class)
class JobQueueConcurrencyTest {

    private JobQueue jobQueue;
    @Mock private ResourceMonitor resourceMonitor;

    private final AtomicReference<ResourceStatus> statusRef =
            new AtomicReference<>(ResourceStatus.OK);

    @BeforeEach
    void setUp() {
        lenient()
                .when(resourceMonitor.calculateDynamicQueueCapacity(anyInt(), anyInt()))
                .thenReturn(10);
        lenient().when(resourceMonitor.getCurrentStatus()).thenReturn(statusRef);
        jobQueue = new JobQueue(resourceMonitor);
    }

    @Test
    @DisplayName("concurrency permits are granted in FIFO arrival order under contention")
    void fairPermitsGrantInArrivalOrder() throws Exception {
        ReflectionTestUtils.setField(jobQueue, "maxConcurrentJobs", 1);
        jobQueue.start();
        try {
            Semaphore permits = jobQueue.jobPermits();
            assertThat(permits.isFair()).isTrue();
            assertThat(permits.tryAcquire()).isTrue();

            List<Integer> grantOrder = Collections.synchronizedList(new ArrayList<>());
            List<Thread> waiters = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                int id = i;
                Thread waiter =
                        Thread.ofVirtual()
                                .name("permit-waiter-" + i)
                                .start(
                                        () -> {
                                            try {
                                                if (permits.tryAcquire(10, TimeUnit.SECONDS)) {
                                                    grantOrder.add(id);
                                                }
                                            } catch (InterruptedException e) {
                                                Thread.currentThread().interrupt();
                                            }
                                        });
                waiters.add(waiter);
                await(
                        () -> permits.getQueueLength() == id + 1,
                        "waiter " + id + " never queued on the semaphore");
            }

            for (int i = 0; i < 3; i++) {
                permits.release();
                int expected = i;
                await(
                        () -> grantOrder.size() == expected + 1,
                        "waiter " + expected + " was never granted a permit");
                assertThat(grantOrder.get(expected)).isEqualTo(expected);
            }
            for (Thread waiter : waiters) {
                waiter.join(5000);
                assertThat(waiter.isAlive()).isFalse();
            }
        } finally {
            jobQueue.stop();
        }
    }

    @Test
    @DisplayName("queued execution fails with TimeoutException when a slot is not free in time")
    void queuedJobTimesOutWaitingForAPermit() throws Exception {
        JobQueue queue = new JobQueue(resourceMonitor);
        RecordingSemaphore recordingPermits = new RecordingSemaphore(1, true);
        ReflectionTestUtils.setField(queue, "concurrencyLimit", recordingPermits);
        ReflectionTestUtils.setField(queue, "maxWaitTimeMs", 50L);
        Semaphore permits = queue.jobPermits();
        assertThat(permits.tryAcquire()).isTrue();
        AtomicBoolean workRan = new AtomicBoolean(false);

        CompletableFuture<ResponseEntity<?>> future =
                queue.queueJob(
                        "queued-timeout",
                        50,
                        () -> {
                            workRan.set(true);
                            return "should-not-run";
                        },
                        1000);
        ReflectionTestUtils.invokeMethod(queue, "processQueue");

        await(
                () -> future.isCompletedExceptionally(),
                "queued job did not fail after its bounded slot wait");
        Throwable failure = future.handle((value, error) -> error).join();
        assertThat(failure).isInstanceOf(TimeoutException.class);
        assertThat(recordingPermits.lastTryAcquireTimeoutMs).isEqualTo(50L);
        assertThat(workRan.get()).isFalse();
        permits.release();
        queue.stop();
    }

    private static final class RecordingSemaphore extends Semaphore {
        private volatile long lastTryAcquireTimeoutMs = -1;

        private RecordingSemaphore(int permits, boolean fair) {
            super(permits, fair);
        }

        @Override
        public boolean tryAcquire(long timeout, TimeUnit unit) throws InterruptedException {
            lastTryAcquireTimeoutMs = unit.toMillis(timeout);
            return super.tryAcquire(timeout, unit);
        }
    }

    @Test
    @DisplayName("before start() no permits exist, so callers remain ungated")
    void permitsAreNullBeforeStart() {
        assertThat(jobQueue.jobPermits()).isNull();
        assertThat(jobQueue.configuredPermits()).isPositive();
    }

    private static void await(BooleanSupplier condition, String message) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.onSpinWait();
        }
        fail(message);
    }
}
