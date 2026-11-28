package com.zjgsu.wch.loan;
import com.zjgsu.wch.loan.service.*;
import com.zjgsu.wch.loan.repository.LoanRepository;
import com.zjgsu.wch.loan.exception.BusinessException;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.List;
import org.springframework.cloud.client.DefaultServiceInstance;
import org.springframework.cloud.client.discovery.DiscoveryClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
@SpringBootTest
class LoanServiceTest {
    static HttpServer remote;
    static AtomicInteger readerStatus=new AtomicInteger(200),bookStatus=new AtomicInteger(200),bookCalls=new AtomicInteger();
    static {
        try {
            remote=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
            remote.createContext("/api/readers/",exchange -> {
                byte[] body="{\"id\":1,\"name\":\"reader\",\"active\":true}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type","application/json");
                exchange.sendResponseHeaders(readerStatus.get(),body.length); exchange.getResponseBody().write(body); exchange.close();
            });
            remote.createContext("/api/copies/",exchange -> {
                bookCalls.incrementAndGet();
                byte[] body="{\"id\":1,\"bookId\":1,\"borrowed\":true}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type","application/json");
                exchange.sendResponseHeaders(bookStatus.get(),body.length); exchange.getResponseBody().write(body); exchange.close();
            });
            remote.start();
        } catch(Exception ex) { throw new RuntimeException(ex); }
    }
    @MockitoBean DiscoveryClient discovery;
    @Autowired LoanService service;
    @Autowired LoanRepository repository;
    @BeforeEach void reset() {
        repository.deleteAll(); readerStatus.set(200);bookStatus.set(200);bookCalls.set(0);
        for (String name : List.of("reader-service", "book-service")) {
            when(discovery.getInstances(name)).thenReturn(List.of(
                new DefaultServiceInstance(name+"-test",name,"127.0.0.1",remote.getAddress().getPort(),false)));
        }
    }
    @AfterAll static void stop() { remote.stop(0); }
    @Test void borrowsAndReturnsThroughRealHttp() {
        var loan=service.borrow(1L,1L);
        assertThat(repository.count()).isEqualTo(1);
        assertThat(service.returnBook(loan.id).returnedAt).isNotNull();
        assertThat(bookCalls.get()).isEqualTo(2);
    }
    @Test void missingReaderStopsBeforeBookMutation() {
        readerStatus.set(404);
        assertThatThrownBy(() -> service.borrow(999L,1L)).isInstanceOfSatisfying(BusinessException.class,
            ex -> assertThat(ex.getStatus().value()).isEqualTo(404));
        assertThat(repository.count()).isZero(); assertThat(bookCalls.get()).isZero();
    }
    @Test void unavailableBookDoesNotWriteLoan() {
        bookStatus.set(503);
        assertThatThrownBy(() -> service.borrow(1L,1L)).isInstanceOfSatisfying(BusinessException.class,
            ex -> assertThat(ex.getStatus().value()).isEqualTo(503));
        assertThat(repository.count()).isZero();
    }
    @Test void connectionRefusedReturns503() {
        when(discovery.getInstances("reader-service")).thenReturn(List.of(
            new DefaultServiceInstance("unavailable","reader-service","127.0.0.1",1,false)));
        var client=new LibraryClient(discovery,200,200);
        assertThatThrownBy(() -> client.validateReader(1L)).isInstanceOfSatisfying(BusinessException.class,
            ex -> assertThat(ex.getStatus().value()).isEqualTo(503));
    }
    @Test void missingCopyDoesNotWriteLoan() {
        bookStatus.set(404);
        assertThatThrownBy(() -> service.borrow(1L,999L)).isInstanceOf(BusinessException.class);
        assertThat(repository.count()).isZero();
    }
    @Test void noReaderInstancesStopsBeforeBookMutation() {
        when(discovery.getInstances("reader-service")).thenReturn(List.of());
        assertThatThrownBy(() -> service.borrow(1L,1L)).isInstanceOfSatisfying(BusinessException.class,
            ex -> assertThat(ex.getStatus().value()).isEqualTo(503));
        assertThat(repository.count()).isZero();
        assertThat(bookCalls.get()).isZero();
    }
    @Test void noBookInstancesDoesNotWriteLoan() {
        when(discovery.getInstances("book-service")).thenReturn(List.of());
        assertThatThrownBy(() -> service.borrow(1L,1L)).isInstanceOfSatisfying(BusinessException.class,
            ex -> assertThat(ex.getStatus().value()).isEqualTo(503));
        assertThat(repository.count()).isZero();
    }
    @Test void resolvesAgainAfterDependencyDisappearsAndRecovers() {
        var loan=service.borrow(1L,1L);
        when(discovery.getInstances("book-service")).thenReturn(List.of());
        assertThatThrownBy(() -> service.returnBook(loan.id)).isInstanceOfSatisfying(BusinessException.class,
            ex -> assertThat(ex.getStatus().value()).isEqualTo(503));
        assertThat(repository.findById(loan.id).orElseThrow().returnedAt).isNull();
        when(discovery.getInstances("book-service")).thenReturn(List.of(
            new DefaultServiceInstance("recovered","book-service","127.0.0.1",remote.getAddress().getPort(),false)));
        assertThat(service.returnBook(loan.id).returnedAt).isNotNull();
        verify(discovery,times(3)).getInstances("book-service");
    }
}
