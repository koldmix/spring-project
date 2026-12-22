package springProject.msAccountReservation.config;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.time.Duration;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AsyncConfigurationTest {

    private final AsyncConfiguration asyncConfiguration = new AsyncConfiguration();
    private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();

    private ThreadPoolTaskExecutor executor;

    @AfterEach
    void tearDown() {
        if (executor != null) {
            executor.shutdown();
        }
        meterRegistry.close();
    }

    @Test
    void clientSummaryExecutor_appliesPoolSettingsFromProperties() {
        // Arrange
        AsyncProperties properties = properties(2, 4, 7);
        properties.setKeepAlive(Duration.ofSeconds(45));
        properties.setAwaitTermination(Duration.ofSeconds(15));

        // Act
        executor = asyncConfiguration.clientSummaryExecutor(properties, meterRegistry);
        executor.initialize();

        // Assert
        assertEquals(2, executor.getCorePoolSize());
        assertEquals(4, executor.getMaxPoolSize());
        assertEquals(7, executor.getThreadPoolExecutor().getQueue().remainingCapacity());
        assertEquals(45, executor.getKeepAliveSeconds());
        assertEquals(AsyncConfiguration.THREAD_NAME_PREFIX, executor.getThreadNamePrefix());
        assertFalse(executor.getThreadPoolExecutor().isShutdown());
        assertInstanceOf(ThreadPoolExecutor.AbortPolicy.class,
                executor.getThreadPoolExecutor().getRejectedExecutionHandler());
    }

    @Test
    void clientSummaryExecutor_runsTasksOnNamedThreadsAndExposesActiveTasksMetric()
            throws Exception {
        // Arrange
        executor = asyncConfiguration.clientSummaryExecutor(properties(1, 2, 2), meterRegistry);
        executor.initialize();

        CountDownLatch taskStarted = new CountDownLatch(1);
        CountDownLatch releaseTask = new CountDownLatch(1);
        String[] threadName = new String[1];

        try {
            // Act
            executor.execute(() -> {
                threadName[0] = Thread.currentThread().getName();
                taskStarted.countDown();
                await(releaseTask);
            });

            // Assert
            assertTrue(taskStarted.await(2, TimeUnit.SECONDS));
            assertNotNull(threadName[0]);
            assertTrue(threadName[0].startsWith(AsyncConfiguration.THREAD_NAME_PREFIX),
                    "Задача должна выполняться в именованном потоке пула: " + threadName[0]);
            assertEquals(1.0, activeTasksGauge());
        } finally {
            releaseTask.countDown();
        }

        awaitActiveTasksValue(0.0);
        assertEquals(0.0, activeTasksGauge());
    }

    @Test
    void clientSummaryExecutor_rejectsTaskWhenQueueAndPoolAreFull() throws Exception {
        // Arrange
        executor = asyncConfiguration.clientSummaryExecutor(properties(1, 1, 0), meterRegistry);
        executor.initialize();

        CountDownLatch blockerStarted = new CountDownLatch(1);
        CountDownLatch releaseBlocker = new CountDownLatch(1);

        try {
            executor.execute(() -> {
                blockerStarted.countDown();
                await(releaseBlocker);
            });
            assertTrue(blockerStarted.await(2, TimeUnit.SECONDS));

            // Act + Assert
            assertThrows(TaskRejectedException.class, () -> executor.execute(() -> {
            }));
        } finally {
            releaseBlocker.countDown();
        }
    }

    @Test
    void asyncProperties_whenCorePoolSizeGreaterThanMaxPoolSize_validationFails() {
        // Arrange
        Validator validator = Validation.buildDefaultValidatorFactory().getValidator();
        AsyncProperties properties = properties(5, 2, 10);

        // Act
        Set<ConstraintViolation<AsyncProperties>> violations = validator.validate(properties);

        // Assert
        assertFalse(violations.isEmpty());
        assertTrue(violations.stream()
                        .anyMatch(violation -> violation.getPropertyPath().toString()
                                .equals("poolSizeValid")),
                "Ожидалось нарушение валидации poolSizeValid: " + violations);
    }

    @Test
    void asyncProperties_whenSettingsAreValid_validationPasses() {
        // Arrange
        Validator validator = Validation.buildDefaultValidatorFactory().getValidator();
        AsyncProperties properties = properties(2, 4, 10);

        // Act
        Set<ConstraintViolation<AsyncProperties>> violations = validator.validate(properties);

        // Assert
        assertTrue(violations.isEmpty(), "Не ожидалось нарушений: " + violations);
    }

    private AsyncProperties properties(int corePoolSize, int maxPoolSize, int queueCapacity) {
        AsyncProperties properties = new AsyncProperties();
        properties.setCorePoolSize(corePoolSize);
        properties.setMaxPoolSize(maxPoolSize);
        properties.setQueueCapacity(queueCapacity);

        return properties;
    }

    private double activeTasksGauge() {
        return meterRegistry.get(AsyncConfiguration.ACTIVE_TASKS_METRIC).gauge().value();
    }

    private void awaitActiveTasksValue(double expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);

        while (activeTasksGauge() != expected && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
    }

    private void await(CountDownLatch latch) {
        try {
            latch.await(2, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
