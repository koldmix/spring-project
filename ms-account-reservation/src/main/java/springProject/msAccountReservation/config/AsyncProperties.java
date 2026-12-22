package springProject.msAccountReservation.config;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;


@Getter
@Setter
@ConfigurationProperties(prefix = "app.async")
@Validated
public class AsyncProperties {

    @Min(1)
    private int corePoolSize = 3;

    @Min(1)
    private int maxPoolSize = 5;

    @Min(0)
    private int queueCapacity = 50;

    @NotNull
    private Duration keepAlive = Duration.ofSeconds(60);

    @NotNull
    private Duration awaitTermination = Duration.ofSeconds(30);

    @NotNull
    private Duration timeout = Duration.ofSeconds(10);

    @AssertTrue(message = "app.async.core-pool-size не может быть больше app.async.max-pool-size")
    public boolean isPoolSizeValid() {
        return corePoolSize <= maxPoolSize;
    }

}