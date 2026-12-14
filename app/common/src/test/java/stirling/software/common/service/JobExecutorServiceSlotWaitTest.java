package stirling.software.common.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import jakarta.servlet.http.HttpServletRequest;

import stirling.software.common.web.HttpStatus;
import stirling.software.common.web.ResponseEntity;

class JobExecutorServiceSlotWaitTest {

    private TaskManager taskManager;
    private JobQueue jobQueue;
    private JobExecutorService service;

    @BeforeEach
    void setUp() {
        taskManager = mock(TaskManager.class);
        jobQueue = mock(JobQueue.class);
        HttpServletRequest request = mock(HttpServletRequest.class);
        ResourceMonitor resourceMonitor = mock(ResourceMonitor.class);
        service =
                new JobExecutorService(
                        taskManager,
                        mock(FileStorage.class),
                        request,
                        resourceMonitor,
                        jobQueue,
                        30000L,
                        "30m");
    }

    @Test
    @DisplayName("direct async execution fails its task when it cannot get a slot in time")
    void asyncJobTimesOutWaitingForPermit() {
        RecordingSemaphore permits = new RecordingSemaphore(0);
        when(jobQueue.jobPermits()).thenReturn(permits);
        when(jobQueue.maxWaitTimeMs()).thenReturn(50L);
        AtomicBoolean ran = new AtomicBoolean(false);

        ResponseEntity<?> response =
                service.runJobGeneric(
                        true,
                        () -> {
                            ran.set(true);
                            return "never";
                        },
                        5000,
                        false,
                        50);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(taskManager, timeout(5000))
                .setError(anyString(), eq("Timed out waiting for an execution slot"));
        assertThat(permits.lastTryAcquireTimeoutMs).isEqualTo(50L);
        assertThat(ran.get()).isFalse();
    }

    @Test
    @DisplayName("sync execution returns 503 without running work when permits are saturated")
    void syncJobTimesOutWaitingForPermit() {
        RecordingSemaphore permits = new RecordingSemaphore(0);
        when(jobQueue.jobPermits()).thenReturn(permits);
        when(jobQueue.maxWaitTimeMs()).thenReturn(50L);
        AtomicBoolean ran = new AtomicBoolean(false);

        ResponseEntity<?> response =
                service.runJobGeneric(
                        false,
                        () -> {
                            ran.set(true);
                            return "never";
                        });

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(permits.lastTryAcquireTimeoutMs).isEqualTo(50L);
        assertThat(ran.get()).isFalse();
        verify(taskManager, org.mockito.Mockito.never()).createTask(anyString());
    }

    private static final class RecordingSemaphore extends Semaphore {
        private volatile long lastTryAcquireTimeoutMs = -1;

        private RecordingSemaphore(int permits) {
            super(permits, true);
        }

        @Override
        public boolean tryAcquire(long timeout, TimeUnit unit) throws InterruptedException {
            lastTryAcquireTimeoutMs = unit.toMillis(timeout);
            return super.tryAcquire(timeout, unit);
        }
    }

    @Test
    @DisplayName("before JobQueue starts (null permits) sync work still runs ungated")
    void preStartNullPermitsRunUngated() {
        when(jobQueue.jobPermits()).thenReturn(null);

        ResponseEntity<?> response = service.runJobGeneric(false, () -> "ran");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isEqualTo("ran");
        verify(taskManager, org.mockito.Mockito.never()).createTask(any());
    }
}
