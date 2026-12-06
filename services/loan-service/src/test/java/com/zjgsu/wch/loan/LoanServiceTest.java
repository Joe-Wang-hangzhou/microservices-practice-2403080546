package com.zjgsu.wch.loan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zjgsu.wch.loan.exception.BusinessException;
import com.zjgsu.wch.loan.repository.LoanRepository;
import com.zjgsu.wch.loan.service.LoanService;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cloud.client.DefaultServiceInstance;
import org.springframework.cloud.client.discovery.DiscoveryClient;
import org.springframework.cloud.context.scope.refresh.RefreshScope;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@SpringBootTest
class LoanServiceTest {
    @MockitoBean
    private com.zjgsu.wch.loan.messaging.LoanEventPublisher loanEventPublisher;
    @Autowired
    private ConfigurableEnvironment environment;

    @Autowired
    private RefreshScope refreshScope;

    @Autowired
    private LoanService configuredLoanService;

    @Test
    void refreshedLoanPeriodAppliesOnlyToNewLoans() {
        String source = "loan-period-test";
        try {
            environment.getPropertySources().addFirst(new MapPropertySource(source,
                    java.util.Map.of("library.loan-days", 7)));
            refreshScope.refreshAll();
            var first = configuredLoanService.borrow(1L, 1L);
            assertThat(first.dueAt).isEqualTo(first.borrowedAt.plusDays(7));

            environment.getPropertySources().replace(source, new MapPropertySource(source,
                    java.util.Map.of("library.loan-days", 21)));
            refreshScope.refreshAll();
            var second = configuredLoanService.borrow(1L, 2L);
            assertThat(second.dueAt).isEqualTo(second.borrowedAt.plusDays(21));
            assertThat(configuredLoanService.find(first.id).dueAt).isEqualTo(first.dueAt);
        } finally {
            environment.getPropertySources().remove(source);
            refreshScope.refreshAll();
        }
    }
    private static final ExecutorService SERVER_POOL = Executors.newCachedThreadPool();
    private static final HttpServer readerServer;
    private static final HttpServer bookServer1;
    private static final HttpServer bookServer2;

    private static final AtomicInteger readerStatus = new AtomicInteger(200);
    private static final AtomicBoolean readerActive = new AtomicBoolean(true);
    private static final AtomicLong readerDelayMs = new AtomicLong(0);

    private static final AtomicInteger bookStatus = new AtomicInteger(200);
    private static final AtomicLong bookDelayMs = new AtomicLong(0);
    private static final AtomicInteger book1Calls = new AtomicInteger();
    private static final AtomicInteger book2Calls = new AtomicInteger();
    private static final AtomicReference<String> lastReaderInternalToken = new AtomicReference<>();
    private static final AtomicReference<String> lastReaderInternalCaller = new AtomicReference<>();
    private static final AtomicReference<String> lastBookInternalToken = new AtomicReference<>();
    private static final AtomicReference<String> lastBookInternalCaller = new AtomicReference<>();

    static {
        try {
            readerServer = createReaderServer();
            bookServer1 = createBookServer("book-service-1", book1Calls);
            bookServer2 = createBookServer("book-service-2", book2Calls);
        } catch (IOException ex) {
            throw new RuntimeException(ex);
        }
    }

    private static HttpServer createReaderServer() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(SERVER_POOL);
        server.createContext("/api/readers/", exchange -> {
            lastReaderInternalToken.set(exchange.getRequestHeaders().getFirst("X-Internal-Token"));
            lastReaderInternalCaller.set(exchange.getRequestHeaders().getFirst("X-Internal-Caller"));
            drainRequest(exchange);
            sleepIfNeeded(readerDelayMs.get());
            byte[] body = ("{\"id\":1,\"name\":\"reader\",\"active\":" + readerActive.get() + "}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(readerStatus.get(), body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        return server;
    }

    private static HttpServer createBookServer(String instanceId, AtomicInteger counter) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(SERVER_POOL);
        server.createContext("/api/copies/", exchange -> {
            lastBookInternalToken.set(exchange.getRequestHeaders().getFirst("X-Internal-Token"));
            lastBookInternalCaller.set(exchange.getRequestHeaders().getFirst("X-Internal-Caller"));
            drainRequest(exchange);
            counter.incrementAndGet();
            sleepIfNeeded(bookDelayMs.get());
            byte[] body = "{\"id\":1,\"bookId\":1,\"borrowed\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.getResponseHeaders().set("X-Service-Instance", instanceId);
            exchange.sendResponseHeaders(bookStatus.get(), body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        return server;
    }

    private static void drainRequest(HttpExchange exchange) throws IOException {
        exchange.getRequestBody().readAllBytes();
    }

    private static void sleepIfNeeded(long delayMs) {
        if (delayMs > 0) {
            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @MockitoBean
    DiscoveryClient discovery;

    @Autowired
    LoanService service;

    @Autowired
    LoanRepository repository;

    @BeforeEach
    void reset() {
        repository.deleteAll();
        readerStatus.set(200);
        readerActive.set(true);
        readerDelayMs.set(0);
        bookStatus.set(200);
        bookDelayMs.set(0);
        book1Calls.set(0);
        book2Calls.set(0);
        lastReaderInternalToken.set(null);
        lastReaderInternalCaller.set(null);
        lastBookInternalToken.set(null);
        lastBookInternalCaller.set(null);

        when(discovery.getInstances("reader-service")).thenReturn(List.of(
                new DefaultServiceInstance(
                        "reader-1", "reader-service", "127.0.0.1", readerServer.getAddress().getPort(), false)));
        when(discovery.getInstances("book-service")).thenReturn(List.of(
                new DefaultServiceInstance(
                        "book-1", "book-service", "127.0.0.1", bookServer1.getAddress().getPort(), false),
                new DefaultServiceInstance(
                        "book-2", "book-service", "127.0.0.1", bookServer2.getAddress().getPort(), false)));
    }

    @AfterAll
    static void stop() {
        readerServer.stop(0);
        bookServer1.stop(0);
        bookServer2.stop(0);
        SERVER_POOL.shutdownNow();
    }

    @Test
    void borrowsAndReturnsThroughOpenFeignWithLoadBalancing() {
        var loan = service.borrow(1L, 1L);
        assertThat(repository.count()).isEqualTo(1);
        assertThat(service.returnBook(loan.id).returnedAt).isNotNull();
        assertThat(book1Calls.get()).isEqualTo(1);
        assertThat(book2Calls.get()).isEqualTo(1);
        assertThat(lastReaderInternalToken.get()).isEqualTo("test-internal-token-0123456789");
        assertThat(lastReaderInternalCaller.get()).isEqualTo("loan-service");
        assertThat(lastBookInternalToken.get()).isEqualTo("test-internal-token-0123456789");
        assertThat(lastBookInternalCaller.get()).isEqualTo("loan-service");
    }

    @Test
    void missingReaderStopsBeforeBookMutation() {
        readerStatus.set(404);
        assertThatThrownBy(() -> service.borrow(999L, 1L)).isInstanceOfSatisfying(
                BusinessException.class, ex -> assertThat(ex.getStatus().value()).isEqualTo(404));
        assertThat(repository.count()).isZero();
        assertThat(book1Calls.get() + book2Calls.get()).isZero();
    }

    @Test
    void inactiveReaderReturns409AndStopsBeforeBookMutation() {
        readerActive.set(false);
        assertThatThrownBy(() -> service.borrow(1L, 1L)).isInstanceOfSatisfying(
                BusinessException.class, ex -> assertThat(ex.getStatus().value()).isEqualTo(409));
        assertThat(repository.count()).isZero();
        assertThat(book1Calls.get() + book2Calls.get()).isZero();
    }

    @Test
    void missingCopyReturns404AndDoesNotWriteLoan() {
        bookStatus.set(404);
        assertThatThrownBy(() -> service.borrow(1L, 999L)).isInstanceOfSatisfying(
                BusinessException.class, ex -> assertThat(ex.getStatus().value()).isEqualTo(404));
        assertThat(repository.count()).isZero();
    }

    @Test
    void conflictingCopyReturns409AndDoesNotWriteLoan() {
        bookStatus.set(409);
        assertThatThrownBy(() -> service.borrow(1L, 1L)).isInstanceOfSatisfying(
                BusinessException.class, ex -> assertThat(ex.getStatus().value()).isEqualTo(409));
        assertThat(repository.count()).isZero();
    }

    @Test
    void unavailableBookReturns503AndDoesNotWriteLoan() {
        bookStatus.set(503);
        assertThatThrownBy(() -> service.borrow(1L, 1L)).isInstanceOfSatisfying(
                BusinessException.class, ex -> assertThat(ex.getStatus().value()).isEqualTo(503));
        assertThat(repository.count()).isZero();
    }

    @Test
    void noReaderInstancesReturns503AndStopsBeforeBookMutation() {
        when(discovery.getInstances("reader-service")).thenReturn(List.of());
        assertThatThrownBy(() -> service.borrow(1L, 1L)).isInstanceOfSatisfying(
                BusinessException.class,
                ex -> {
                    assertThat(ex.getStatus().value()).isEqualTo(503);
                    assertThat(ex.getMessage()).contains("无可用实例");
                });
        assertThat(repository.count()).isZero();
        assertThat(book1Calls.get() + book2Calls.get()).isZero();
    }

    @Test
    void noBookInstancesReturns503AndDoesNotWriteLoan() {
        when(discovery.getInstances("book-service")).thenReturn(List.of());
        assertThatThrownBy(() -> service.borrow(1L, 1L)).isInstanceOfSatisfying(
                BusinessException.class,
                ex -> {
                    assertThat(ex.getStatus().value()).isEqualTo(503);
                    assertThat(ex.getMessage()).contains("无可用实例");
                });
        assertThat(repository.count()).isZero();
    }

    @Test
    void connectionRefusedReturns503AndDoesNotWriteLoan() {
        when(discovery.getInstances("reader-service")).thenReturn(List.of(
                new DefaultServiceInstance("unavailable", "reader-service", "127.0.0.1", 1, false)));
        assertThatThrownBy(() -> service.borrow(1L, 1L)).isInstanceOfSatisfying(
                BusinessException.class, ex -> assertThat(ex.getStatus().value()).isEqualTo(503));
        assertThat(repository.count()).isZero();
    }

    @Test
    void writeTimeoutReturns503WithUnknownOutcomeMessageAndNoRetry() {
        when(discovery.getInstances("book-service")).thenReturn(List.of(
                new DefaultServiceInstance(
                        "book-1", "book-service", "127.0.0.1", bookServer1.getAddress().getPort(), false)));
        bookDelayMs.set(800);
        assertThatThrownBy(() -> service.borrow(1L, 1L)).isInstanceOfSatisfying(
                BusinessException.class,
                ex -> {
                    assertThat(ex.getStatus().value()).isEqualTo(503);
                    assertThat(ex.getMessage()).contains("超时").contains("未知");
                });
        assertThat(repository.count()).isZero();
        assertThat(book1Calls.get()).isEqualTo(1);
    }

    @Test
    void recoversAfterBookServiceInstancesReturn() {
        var loan = service.borrow(1L, 1L);
        when(discovery.getInstances("book-service")).thenReturn(List.of());
        assertThatThrownBy(() -> service.returnBook(loan.id)).isInstanceOfSatisfying(
                BusinessException.class, ex -> assertThat(ex.getStatus().value()).isEqualTo(503));
        assertThat(repository.findById(loan.id).orElseThrow().returnedAt).isNull();
        when(discovery.getInstances("book-service")).thenReturn(List.of(
                new DefaultServiceInstance(
                        "book-1", "book-service", "127.0.0.1", bookServer1.getAddress().getPort(), false),
                new DefaultServiceInstance(
                        "book-2", "book-service", "127.0.0.1", bookServer2.getAddress().getPort(), false)));
        assertThat(service.returnBook(loan.id).returnedAt).isNotNull();
    }
}
