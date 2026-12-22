package springProject.msAccountReservation.controller;

import com.github.database.rider.core.api.configuration.DBUnit;
import com.github.database.rider.core.api.dataset.DataSet;
import com.github.database.rider.junit5.api.DBRider;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import springProject.currency.client.starter.service.CurrencyService;
import springProject.msAccountReservation.AbstractIntegrationTest;
import springProject.msAccountReservation.config.AsyncConfiguration;
import springProject.msAccountReservation.config.AsyncProperties;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;


@DBRider
@AutoConfigureMockMvc
@DBUnit(alwaysCleanBefore = true)
class ClientSummaryIntegrationTest extends AbstractIntegrationTest {

    private static final UUID CLIENT_ID =
            UUID.fromString("11111111-1111-1111-1111-111111111111");

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private AsyncProperties asyncProperties;

    @Autowired
    @Qualifier(AsyncConfiguration.CLIENT_SUMMARY_EXECUTOR)
    private ThreadPoolTaskExecutor clientSummaryExecutor;

    @MockitoBean
    private CurrencyService currencyService;

    @DataSet(cleanBefore = true)
    @Test
    void clientSummaryExecutor_isConfiguredFromApplicationProperties() {
        assertEquals(asyncProperties.getCorePoolSize(), clientSummaryExecutor.getCorePoolSize());
        assertEquals(asyncProperties.getMaxPoolSize(), clientSummaryExecutor.getMaxPoolSize());
        assertEquals(asyncProperties.getQueueCapacity(),
                clientSummaryExecutor.getThreadPoolExecutor().getQueue().remainingCapacity());
        assertEquals(AsyncConfiguration.THREAD_NAME_PREFIX,
                clientSummaryExecutor.getThreadNamePrefix());
    }

    @DataSet(value = "datasets/client.yaml", useSequenceFiltering = false)
    @Test
    void getClientSummary_clientExists_returnsClientAndBothRates() throws Exception {
        // Arrange
        when(currencyService.getExchangeRate("USD", "RUB")).thenReturn(new BigDecimal("92.50"));
        when(currencyService.getExchangeRate("EUR", "RUB")).thenReturn(new BigDecimal("100.25"));

        // Act + Assert
        mockMvc.perform(get("/clients/{clientId}/summary", CLIENT_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.client.id").value(CLIENT_ID.toString()))
                .andExpect(jsonPath("$.client.fullName").value("Иван Иванов"))
                .andExpect(jsonPath("$.rates['USD/RUB']").value(92.5))
                .andExpect(jsonPath("$.rates['EUR/RUB']").value(100.25))
                .andExpect(jsonPath("$.usdToRubRate").value(92.5))
                .andExpect(jsonPath("$.eurToRubRate").value(100.25))
                .andExpect(jsonPath("$.partial").value(false));
    }

    @DataSet(cleanBefore = true)
    @Test
    void getClientSummary_clientNotExists_returnsNotFound() throws Exception {
        // Act + Assert
        mockMvc.perform(get("/clients/{clientId}/summary", UUID.randomUUID()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.errorCode").value("CLIENT_NOT_FOUND"));
    }

    @DataSet(value = "datasets/client.yaml", useSequenceFiltering = false)
    @Test
    void getClientSummary_oneCurrencyFails_returnsPartialSummary() throws Exception {
        // Arrange
        when(currencyService.getExchangeRate("USD", "RUB"))
                .thenThrow(new IllegalStateException("Currency API is down"));
        when(currencyService.getExchangeRate("EUR", "RUB")).thenReturn(new BigDecimal("100.25"));

        // Act + Assert
        mockMvc.perform(get("/clients/{clientId}/summary", CLIENT_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.partial").value(true))
                .andExpect(jsonPath("$.rates['EUR/RUB']").value(100.25))
                .andExpect(jsonPath("$.rates['USD/RUB']").doesNotExist());
    }

    @DataSet(value = "datasets/client.yaml", useSequenceFiltering = false)
    @Test
    void getClientSummary_allCurrenciesFail_returnsBadGateway() throws Exception {
        // Arrange
        when(currencyService.getExchangeRate("USD", "RUB"))
                .thenThrow(new IllegalStateException("Currency API is down"));
        when(currencyService.getExchangeRate("EUR", "RUB"))
                .thenThrow(new IllegalStateException("Currency API is down"));

        // Act + Assert
        mockMvc.perform(get("/clients/{clientId}/summary", CLIENT_ID))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.errorCode").value("CURRENCY_RATE_UNAVAILABLE"));
    }

    @DataSet(value = "datasets/client.yaml", useSequenceFiltering = false)
    @Test
    void getClientSummary_currencyRequestsRunInParallelOnDedicatedPool() throws Exception {
        // Arrange
        CountDownLatch bothRequestsStarted = new CountDownLatch(2);
        List<String> threadNames = new CopyOnWriteArrayList<>();

        when(currencyService.getExchangeRate("USD", "RUB")).thenAnswer(invocation -> {
            threadNames.add(Thread.currentThread().getName());
            awaitBothRequests(bothRequestsStarted);
            return new BigDecimal("92.50");
        });
        when(currencyService.getExchangeRate("EUR", "RUB")).thenAnswer(invocation -> {
            threadNames.add(Thread.currentThread().getName());
            awaitBothRequests(bothRequestsStarted);
            return new BigDecimal("100.25");
        });

        // Act + Assert
        mockMvc.perform(get("/clients/{clientId}/summary", CLIENT_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rates['USD/RUB']").value(92.5))
                .andExpect(jsonPath("$.rates['EUR/RUB']").value(100.25));

        assertTrue(bothRequestsStarted.await(1, TimeUnit.SECONDS),
                "Оба запроса курсов должны выполняться параллельно");
        assertEquals(2, threadNames.size());
        assertTrue(threadNames.stream().allMatch(name -> name.startsWith("client-summary-")),
                "Задачи должны выполняться в пуле clientSummaryExecutor: " + threadNames);
    }

    private void awaitBothRequests(CountDownLatch latch) throws InterruptedException {
        latch.countDown();

        if (!latch.await(2, TimeUnit.SECONDS)) {
            throw new AssertionError("Запросы курсов валют выполнялись последовательно");
        }
    }
}
