package springProject.msAccountReservation.service;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;
import springProject.currency.client.starter.service.CurrencyService;
import springProject.msAccountReservation.config.AsyncConfiguration;
import springProject.msAccountReservation.config.AsyncProperties;
import springProject.msAccountReservation.dto.ClientResponse;
import springProject.msAccountReservation.dto.ClientSummaryResponse;
import springProject.msAccountReservation.exception.ClientNotFoundException;
import springProject.msAccountReservation.exception.ClientSummaryTimeoutException;
import springProject.msAccountReservation.exception.CurrencyRateUnavailableException;
import springProject.msAccountReservation.mapper.ClientMapper;
import springProject.msAccountReservation.repository.ClientRepository;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

@Service
public class ClientSummaryService {

    static final String USD_RUB = "USD/RUB";
    static final String EUR_RUB = "EUR/RUB";
    static final List<String> CURRENCY_PAIRS = List.of(USD_RUB, EUR_RUB);

    static final String REQUEST_METRIC = "client.summary.requests";
    static final String DURATION_METRIC = "client.summary.duration";
    static final String CURRENCY_FAILURE_METRIC = "client.summary.currency.failures";

    private static final String SUCCESS_OUTCOME = "success";
    private static final String PARTIAL_OUTCOME = "partial";
    private static final String TIMEOUT_OUTCOME = "timeout";
    private static final String CLIENT_NOT_FOUND_OUTCOME = "client_not_found";
    private static final String CURRENCY_UNAVAILABLE_OUTCOME = "currency_unavailable";
    private static final String ERROR_OUTCOME = "error";

    private static final Logger logger = LoggerFactory.getLogger(ClientSummaryService.class);

    private final ClientRepository clientRepository;
    private final ClientMapper clientMapper;
    private final CurrencyService currencyService;
    private final Executor executor;
    private final AsyncProperties asyncProperties;
    private final MeterRegistry meterRegistry;

    public ClientSummaryService(
            ClientRepository clientRepository,
            ClientMapper clientMapper,
            CurrencyService currencyService,
            @Qualifier(AsyncConfiguration.CLIENT_SUMMARY_EXECUTOR) Executor executor,
            AsyncProperties asyncProperties,
            MeterRegistry meterRegistry) {
        this.clientRepository = clientRepository;
        this.clientMapper = clientMapper;
        this.currencyService = currencyService;
        this.executor = executor;
        this.asyncProperties = asyncProperties;
        this.meterRegistry = meterRegistry;
    }

    public CompletableFuture<ClientSummaryResponse> getSummary(UUID clientId) {
        Objects.requireNonNull(clientId, "clientId must not be null");

        long startNanos = System.nanoTime();

        CompletableFuture<ClientResponse> clientFuture =
                CompletableFuture.supplyAsync(() -> loadClient(clientId), executor);

        CompletableFuture<Map<String, BigDecimal>> ratesFuture = loadRates(clientId);

        logExecutorLoad();

        CompletableFuture<ClientSummaryResponse> summaryFuture = clientFuture
                .thenCompose(client -> ratesFuture.thenApply(rates -> toSummary(client, rates)))
                .orTimeout(asyncProperties.getTimeout().toMillis(), TimeUnit.MILLISECONDS);

        return summaryFuture.handle((summary, error) -> {
            long elapsedNanos = System.nanoTime() - startNanos;

            if (error == null) {
                String outcome = Boolean.TRUE.equals(summary.getPartial())
                        ? PARTIAL_OUTCOME
                        : SUCCESS_OUTCOME;

                recordMetrics(outcome, elapsedNanos);
                logger.info("Сводка по клиенту {} получена: outcome={}, курсы={}, за {} мс",
                        clientId, outcome, summary.getRates(),
                        TimeUnit.NANOSECONDS.toMillis(elapsedNanos));

                return summary;
            }

            RuntimeException failure = translate(error);
            String outcome = outcomeOf(failure);

            recordMetrics(outcome, elapsedNanos);
            logger.warn("Не удалось получить сводку по клиенту {}: outcome={}",
                    clientId, outcome, failure);

            throw failure;
        });
    }

    public ClientSummaryResponse getClientSummary(UUID clientId) {
        try {
            return getSummary(clientId).join();
        } catch (CompletionException | CancellationException ex) {
            throw translate(ex);
        }
    }

    private ClientResponse loadClient(UUID clientId) {
        return clientRepository.findById(clientId)
                .map(clientMapper::toClientResponseFromClient)
                .orElseThrow(() -> new ClientNotFoundException(
                        "Client with ID " + clientId + " not found"));
    }

    private CompletableFuture<Map<String, BigDecimal>> loadRates(UUID clientId) {
        List<CompletableFuture<RateResult>> rateFutures = CURRENCY_PAIRS.stream()
                .map(pair -> fetchRate(pair, clientId))
                .toList();

        return CompletableFuture
                .allOf(rateFutures.toArray(CompletableFuture[]::new))
                .thenApply(ignored -> rateFutures.stream()
                        .map(CompletableFuture::join)
                        .filter(rate -> rate.value() != null)
                        .collect(Collectors.toMap(
                                RateResult::pair,
                                RateResult::value,
                                (first, second) -> first,
                                LinkedHashMap::new)))
                .thenApply(rates -> {
                    if (rates.isEmpty()) {
                        throw new CurrencyRateUnavailableException(
                                "Не удалось получить ни один курс валют: "
                                        + String.join(", ", CURRENCY_PAIRS));
                    }
                    return rates;
                });
    }

    private CompletableFuture<RateResult> fetchRate(String pair, UUID clientId) {
        String[] currencies = pair.split("/");

        return CompletableFuture.supplyAsync(() -> {
            try {
                BigDecimal rate = currencyService.getExchangeRate(currencies[0], currencies[1]);
                return new RateResult(pair, rate);
            } catch (RuntimeException ex) {
                meterRegistry.counter(CURRENCY_FAILURE_METRIC, "pair", pair).increment();
                logger.warn("Не удалось получить курс {} для клиента {}: {}",
                        pair, clientId, ex.getMessage());
                return new RateResult(pair, null);
            }
        }, executor);
    }

    private ClientSummaryResponse toSummary(ClientResponse client, Map<String, BigDecimal> rates) {
        ClientSummaryResponse response = new ClientSummaryResponse();
        response.setClient(client);
        response.setRates(rates);
        response.setUsdToRubRate(rates.get(USD_RUB));
        response.setEurToRubRate(rates.get(EUR_RUB));
        response.setPartial(rates.size() < CURRENCY_PAIRS.size());

        return response;
    }

    private void recordMetrics(String outcome, long elapsedNanos) {
        meterRegistry.counter(REQUEST_METRIC, "outcome", outcome).increment();

        Timer.builder(DURATION_METRIC)
                .tag("outcome", outcome)
                .register(meterRegistry)
                .record(elapsedNanos, TimeUnit.NANOSECONDS);
    }

    private String outcomeOf(RuntimeException failure) {
        if (failure instanceof ClientSummaryTimeoutException) {
            return TIMEOUT_OUTCOME;
        }
        if (failure instanceof ClientNotFoundException) {
            return CLIENT_NOT_FOUND_OUTCOME;
        }
        if (failure instanceof CurrencyRateUnavailableException) {
            return CURRENCY_UNAVAILABLE_OUTCOME;
        }
        return ERROR_OUTCOME;
    }

    private RuntimeException translate(Throwable error) {
        Throwable cause = error;

        while ((cause instanceof CompletionException || cause instanceof ExecutionException)
                && cause.getCause() != null) {
            cause = cause.getCause();
        }

        if (cause instanceof ClientSummaryTimeoutException timeoutException) {
            return timeoutException;
        }
        if (cause instanceof TimeoutException) {
            return new ClientSummaryTimeoutException(
                    "Превышено время получения сводки клиента ("
                            + asyncProperties.getTimeout() + ")", cause);
        }
        if (cause instanceof RuntimeException runtimeException) {
            return runtimeException;
        }

        return new IllegalStateException("Не удалось получить сводку клиента", cause);
    }

    private void logExecutorLoad() {
        if (executor instanceof ThreadPoolTaskExecutor taskExecutor) {
            logger.debug("Пул clientSummaryExecutor: активных задач={}, потоков={}, очередь={}",
                    taskExecutor.getActiveCount(),
                    taskExecutor.getPoolSize(),
                    taskExecutor.getThreadPoolExecutor().getQueue().size());
        }
    }

    private record RateResult(String pair, BigDecimal value) {
    }
}
