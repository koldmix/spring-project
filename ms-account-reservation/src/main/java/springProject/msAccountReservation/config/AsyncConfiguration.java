package springProject.msAccountReservation.config;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.TaskDecorator;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;


@Configuration
@EnableConfigurationProperties(AsyncProperties.class)
public class AsyncConfiguration {

    public static final String CLIENT_SUMMARY_EXECUTOR = "clientSummaryExecutor";

    public static final String ACTIVE_TASKS_METRIC = "client.summary.executor.active.tasks";

    public static final String THREAD_NAME_PREFIX = "client-summary-";

    @Bean(name = CLIENT_SUMMARY_EXECUTOR)
    public ThreadPoolTaskExecutor clientSummaryExecutor(
            AsyncProperties properties,
            MeterRegistry meterRegistry) {

        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();

        executor.setCorePoolSize(properties.getCorePoolSize());
        executor.setMaxPoolSize(properties.getMaxPoolSize());
        executor.setQueueCapacity(properties.getQueueCapacity());
        executor.setKeepAliveSeconds((int) properties.getKeepAlive().toSeconds());

        executor.setThreadNamePrefix(THREAD_NAME_PREFIX);

        executor.setRejectedExecutionHandler(
                new ThreadPoolExecutor.AbortPolicy()
        );

        executor.setTaskDecorator(activeTasksGauge(meterRegistry));

        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds((int) properties.getAwaitTermination().toSeconds());

        return executor;
    }

    private TaskDecorator activeTasksGauge(MeterRegistry meterRegistry) {
        AtomicInteger activeTasks = new AtomicInteger();

        Gauge.builder(ACTIVE_TASKS_METRIC, activeTasks, AtomicInteger::get)
                .description("Количество задач, выполняемых в пуле clientSummaryExecutor")
                .register(meterRegistry);

        return task -> {
            activeTasks.incrementAndGet();
            return () -> {
                try {
                    task.run();
                } finally {
                    activeTasks.decrementAndGet();
                }
            };
        };
    }
}