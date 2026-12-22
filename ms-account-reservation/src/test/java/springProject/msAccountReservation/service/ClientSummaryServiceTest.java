package springProject.msAccountReservation.service;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import springProject.currency.client.starter.service.CurrencyService;
import springProject.msAccountReservation.config.AsyncProperties;
import springProject.msAccountReservation.dto.ClientResponse;
import springProject.msAccountReservation.dto.ClientSummaryResponse;
import springProject.msAccountReservation.entity.Client;
import springProject.msAccountReservation.exception.ClientNotFoundException;
import springProject.msAccountReservation.exception.ClientSummaryTimeoutException;
import springProject.msAccountReservation.exception.CurrencyRateUnavailableException;
import springProject.msAccountReservation.mapper.ClientMapper;
import springProject.msAccountReservation.repository.ClientRepository;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ClientSummaryServiceTest {

    private static final String USD_RATE = "92.50";
    private static final String EUR_RATE = "100.25";
    private static final String TEST_THREAD_PREFIX = "client-summary-test-";

    @Mock
    private ClientRepository clientRepository;

    @Mock
    private ClientMapper clientMapper;

    @Mock
    private CurrencyService currencyService;

    private ExecutorService executor;
    private SimpleMeterRegistry meterRegistry;
    private ClientSummaryService clientSummaryService;

    private UUID clientId;
    private Client client;
    private ClientResponse clientResponse;

    @BeforeEach
    void setUp() {
        executor = Executors.newFixedThreadPool(4, namedThreadFactory());
        meterRegistry = new SimpleMeterRegistry();

        clientSummaryService = newService(Duration.ofSeconds(5));

        clientId = UUID.randomUUID();

        client = new Client();
        client.setId(clientId);
        client.setFullName("Test Client");

        clientResponse = new ClientResponse();
        clientResponse.setId(clientId);
        clientResponse.setFullName("Test Client");
    }

    @AfterEach
    void tearDown() {
        executor.shutdownNow();
        meterRegistry.close();
    }

    @Test
    void getSummary_whenAllOperationsSuccessful_returnsClientWithBothRates() {
        // Arrange
        BigDecimal usdRate = new BigDecimal(USD_RATE);
        BigDecimal eurRate = new BigDecimal(EUR_RATE);

        when(clientRepository.findById(clientId)).thenReturn(Optional.of(client));
        when(clientMapper.toClientResponseFromClient(client)).thenReturn(clientResponse);
        when(currencyService.getExchangeRate("USD", "RUB")).thenReturn(usdRate);
        when(currencyService.getExchangeRate("EUR", "RUB")).thenReturn(eurRate);

        // Act
        ClientSummaryResponse response = clientSummaryService.getSummary(clientId).join();

        // Assert
        assertNotNull(response);
        assertSame(clientResponse, response.getClient());
        assertEquals(2, response.getRates().size());
        assertEquals(usdRate, response.getRates().get(ClientSummaryService.USD_RUB));
        assertEquals(eurRate, response.getRates().get(ClientSummaryService.EUR_RUB));
        assertEquals(usdRate, response.getUsdToRubRate());
        assertEquals(eurRate, response.getEurToRubRate());
        assertEquals(Boolean.FALSE, response.getPartial());

        verify(clientRepository).findById(clientId);
        verify(clientMapper).toClientResponseFromClient(client);
        verify(currencyService).getExchangeRate("USD", "RUB");
        verify(currencyService).getExchangeRate("EUR", "RUB");

        assertEquals(1.0, counter(ClientSummaryService.REQUEST_METRIC, "success"));
        assertNotNull(meterRegistry.find(ClientSummaryService.DURATION_METRIC).timer());
    }

    @Test
    void getSummary_whenClientNotFound_completesExceptionallyWithClientNotFoundException() {
        // Arrange
        when(clientRepository.findById(clientId)).thenReturn(Optional.empty());

        // Act
        CompletableFuture<ClientSummaryResponse> future = clientSummaryService.getSummary(clientId);

        // Assert
        CompletionException exception = assertThrows(CompletionException.class, future::join);
        assertInstanceOf(ClientNotFoundException.class, exception.getCause());

        verify(clientRepository).findById(clientId);
        verifyNoInteractions(clientMapper);
        assertEquals(1.0, counter(ClientSummaryService.REQUEST_METRIC, "client_not_found"));
    }

    @Test
    void getSummary_whenOneCurrencyFails_returnsPartialSummaryWithAvailableRate() {
        // Arrange
        when(clientRepository.findById(clientId)).thenReturn(Optional.of(client));
        when(clientMapper.toClientResponseFromClient(client)).thenReturn(clientResponse);
        when(currencyService.getExchangeRate("USD", "RUB"))
                .thenThrow(new IllegalStateException("Currency API unavailable"));
        when(currencyService.getExchangeRate("EUR", "RUB"))
                .thenReturn(new BigDecimal(EUR_RATE));

        // Act
        ClientSummaryResponse response = clientSummaryService.getSummary(clientId).join();

        // Assert
        assertNotNull(response);
        assertSame(clientResponse, response.getClient());
        assertEquals(Boolean.TRUE, response.getPartial());
        assertEquals(1, response.getRates().size());
        assertEquals(new BigDecimal(EUR_RATE),
                response.getRates().get(ClientSummaryService.EUR_RUB));
        assertNull(response.getRates().get(ClientSummaryService.USD_RUB));
        assertNull(response.getUsdToRubRate());
        assertEquals(new BigDecimal(EUR_RATE), response.getEurToRubRate());

        // Сбойная пара запрошена, но не сломала сводку
        verify(currencyService).getExchangeRate("USD", "RUB");
        verify(currencyService).getExchangeRate("EUR", "RUB");

        assertEquals(1.0, counter(ClientSummaryService.REQUEST_METRIC, "partial"));

        Counter currencyFailures = meterRegistry
                .find(ClientSummaryService.CURRENCY_FAILURE_METRIC)
                .tag("pair", ClientSummaryService.USD_RUB)
                .counter();
        assertNotNull(currencyFailures);
        assertEquals(1.0, currencyFailures.count());
    }

    @Test
    void getSummary_whenAllCurrenciesFail_completesExceptionallyWithCurrencyRateUnavailable() {
        // Arrange
        when(clientRepository.findById(clientId)).thenReturn(Optional.of(client));
        when(clientMapper.toClientResponseFromClient(client)).thenReturn(clientResponse);
        when(currencyService.getExchangeRate("USD", "RUB"))
                .thenThrow(new IllegalStateException("Currency API is down"));
        when(currencyService.getExchangeRate("EUR", "RUB"))
                .thenThrow(new IllegalStateException("Currency API is down"));

        // Act
        CompletableFuture<ClientSummaryResponse> future = clientSummaryService.getSummary(clientId);

        // Assert
        CompletionException exception = assertThrows(CompletionException.class, future::join);
        assertInstanceOf(CurrencyRateUnavailableException.class, exception.getCause());
        assertTrue(exception.getCause().getMessage().contains(ClientSummaryService.USD_RUB));

        assertEquals(1.0, counter(ClientSummaryService.REQUEST_METRIC, "currency_unavailable"));
    }

    @Test
    void getSummary_startsClientAndCurrencyRequestsInParallel() throws Exception {
        // Arrange: каждая операция ждёт, пока не стартуют все три
        CountDownLatch allTasksStarted = new CountDownLatch(3);

        when(clientRepository.findById(clientId)).thenAnswer(invocation -> {
            waitForOtherTasks(allTasksStarted);
            return Optional.of(client);
        });
        when(clientMapper.toClientResponseFromClient(client)).thenReturn(clientResponse);
        when(currencyService.getExchangeRate("USD", "RUB")).thenAnswer(invocation -> {
            waitForOtherTasks(allTasksStarted);
            return new BigDecimal(USD_RATE);
        });
        when(currencyService.getExchangeRate("EUR", "RUB")).thenAnswer(invocation -> {
            waitForOtherTasks(allTasksStarted);
            return new BigDecimal(EUR_RATE);
        });

        // Act
        CompletableFuture<ClientSummaryResponse> future = clientSummaryService.getSummary(clientId);

        // Assert: если бы вызовы шли последовательно, latch никогда бы не открылся
        assertTrue(allTasksStarted.await(2, TimeUnit.SECONDS),
                "Все три независимые операции должны стартовать параллельно");

        ClientSummaryResponse response = future.get(3, TimeUnit.SECONDS);
        assertEquals(new BigDecimal(USD_RATE), response.getUsdToRubRate());
        assertEquals(new BigDecimal(EUR_RATE), response.getEurToRubRate());
    }

    @Test
    void getSummary_runsAllTasksOnDedicatedPoolInsteadOfCommonPool() {
        // Arrange
        List<String> threadNames = new CopyOnWriteArrayList<>();

        when(clientRepository.findById(clientId)).thenAnswer(invocation -> {
            threadNames.add(Thread.currentThread().getName());
            return Optional.of(client);
        });
        when(clientMapper.toClientResponseFromClient(client)).thenReturn(clientResponse);
        when(currencyService.getExchangeRate(anyString(), eq("RUB"))).thenAnswer(invocation -> {
            threadNames.add(Thread.currentThread().getName());
            return new BigDecimal(USD_RATE);
        });

        // Act
        clientSummaryService.getSummary(clientId).join();

        // Assert
        assertEquals(3, threadNames.size(),
                "Клиент и два курса должны выполняться в трёх отдельных задачах");
        assertTrue(threadNames.stream().allMatch(name -> name.startsWith(TEST_THREAD_PREFIX)),
                "Все задачи должны выполняться в переданном пуле, а не в commonPool: " + threadNames);
    }

    @Test
    void getSummary_whenOperationExceedsTimeout_completesExceptionallyWithTimeoutException()
            throws Exception {
        // Arrange
        ClientSummaryService serviceWithShortTimeout = newService(Duration.ofMillis(150));

        CountDownLatch usdStarted = new CountDownLatch(1);
        CountDownLatch releaseUsd = new CountDownLatch(1);

        when(clientRepository.findById(clientId)).thenReturn(Optional.of(client));
        when(clientMapper.toClientResponseFromClient(client)).thenReturn(clientResponse);
        when(currencyService.getExchangeRate("USD", "RUB")).thenAnswer(invocation -> {
            usdStarted.countDown();
            releaseUsd.await(5, TimeUnit.SECONDS);
            return new BigDecimal(USD_RATE);
        });
        when(currencyService.getExchangeRate("EUR", "RUB")).thenReturn(new BigDecimal(EUR_RATE));

        try {
            // Act
            CompletableFuture<ClientSummaryResponse> future =
                    serviceWithShortTimeout.getSummary(clientId);

            assertTrue(usdStarted.await(1, TimeUnit.SECONDS), "Запрос курса USD/RUB должен стартовать");

            // Assert
            CompletionException exception = assertThrows(CompletionException.class, future::join);
            assertInstanceOf(ClientSummaryTimeoutException.class, exception.getCause());
            assertEquals(1.0, counter(ClientSummaryService.REQUEST_METRIC, "timeout"));
        } finally {
            releaseUsd.countDown();
        }
    }

    @Test
    void getClientSummary_whenClientNotFound_throwsClientNotFoundExceptionWithoutWrapper() {
        // Arrange
        when(clientRepository.findById(clientId)).thenReturn(Optional.empty());

        // Act + Assert
        assertThrows(ClientNotFoundException.class,
                () -> clientSummaryService.getClientSummary(clientId));
    }

    @Test
    void getClientSummary_whenOperationExceedsTimeout_throwsTimeoutExceptionForHttp504()
            throws Exception {
        // Arrange
        ClientSummaryService serviceWithShortTimeout = newService(Duration.ofMillis(150));

        CountDownLatch usdStarted = new CountDownLatch(1);
        CountDownLatch releaseUsd = new CountDownLatch(1);

        when(clientRepository.findById(clientId)).thenReturn(Optional.of(client));
        when(clientMapper.toClientResponseFromClient(client)).thenReturn(clientResponse);
        when(currencyService.getExchangeRate("USD", "RUB")).thenAnswer(invocation -> {
            usdStarted.countDown();
            releaseUsd.await(5, TimeUnit.SECONDS);
            return new BigDecimal(USD_RATE);
        });
        when(currencyService.getExchangeRate("EUR", "RUB")).thenReturn(new BigDecimal(EUR_RATE));

        try {
            // Act
            assertThrows(ClientSummaryTimeoutException.class,
                    () -> serviceWithShortTimeout.getClientSummary(clientId));

            assertTrue(usdStarted.await(1, TimeUnit.SECONDS));
        } finally {
            releaseUsd.countDown();
        }
    }

    @Test
    void getSummary_whenClientIdIsNull_throwsNullPointerException() {
        assertThrows(NullPointerException.class, () -> clientSummaryService.getSummary(null));
    }

    private ClientSummaryService newService(Duration timeout) {
        AsyncProperties properties = new AsyncProperties();
        properties.setCorePoolSize(3);
        properties.setMaxPoolSize(5);
        properties.setQueueCapacity(10);
        properties.setTimeout(timeout);

        return new ClientSummaryService(
                clientRepository,
                clientMapper,
                currencyService,
                executor,
                properties,
                meterRegistry);
    }

    private ThreadFactory namedThreadFactory() {
        AtomicInteger threadNumber = new AtomicInteger();

        return runnable -> {
            Thread thread = new Thread(runnable,
                    TEST_THREAD_PREFIX + threadNumber.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }

    private void waitForOtherTasks(CountDownLatch latch) throws InterruptedException {
        latch.countDown();

        if (!latch.await(2, TimeUnit.SECONDS)) {
            throw new AssertionError("Операции не стартовали параллельно");
        }
    }

    private double counter(String metricName, String outcome) {
        Counter counter = meterRegistry.find(metricName).tag("outcome", outcome).counter();

        return counter == null ? 0.0 : counter.count();
    }
}
