package com.zjgsu.wch.loan.service;

import com.zjgsu.wch.loan.client.BookFeignClient;
import com.zjgsu.wch.loan.client.ReaderFeignClient;
import com.zjgsu.wch.loan.exception.BusinessException;
import feign.FeignException;
import feign.RetryableException;
import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.util.Locale;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * Wraps OpenFeign client calls with clear HTTP error translation and instance tracking.
 */
@Component
public class LibraryClient {
    private static final Logger log = LoggerFactory.getLogger(LibraryClient.class);
    private final ReaderFeignClient readerClient;
    private final BookFeignClient bookClient;

    public LibraryClient(ReaderFeignClient readerClient, BookFeignClient bookClient) {
        this.readerClient = readerClient;
        this.bookClient = bookClient;
    }

    public void validateReader(Long id) {
        ReaderFeignClient.ReaderView reader = execute(
                "reader-service",
                "读者不存在",
                "读者状态冲突",
                false,
                () -> readerClient.findReader(id));
        log.info("Feign GET reader-service /api/readers/{} -> active={}", id, reader != null && reader.active());
        if (reader == null || !reader.active()) {
            throw new BusinessException(HttpStatus.CONFLICT, "读者不可借阅");
        }
    }

    public void borrowCopy(Long id) {
        ResponseEntity<BookFeignClient.CopyView> response = execute(
                "book-service",
                "馆藏副本不存在",
                "副本状态冲突，无法完成操作",
                true,
                () -> bookClient.borrowCopy(id));
        handleBookResponse(id, "borrow", response);
    }

    public void returnCopy(Long id) {
        ResponseEntity<BookFeignClient.CopyView> response = execute(
                "book-service",
                "馆藏副本不存在",
                "副本状态冲突，无法完成操作",
                true,
                () -> bookClient.returnCopy(id));
        handleBookResponse(id, "return", response);
    }

    private void handleBookResponse(Long copyId, String action, ResponseEntity<BookFeignClient.CopyView> response) {
        String instanceId = response.getHeaders().getFirst("X-Service-Instance");
        log.info("Feign POST book-service /api/copies/{}/{} -> instance={}", copyId, action, instanceId);
        if (instanceId != null && !instanceId.isBlank()
                && RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs
                && attrs.getResponse() != null) {
            attrs.getResponse().setHeader("X-Book-Service-Instance", instanceId);
        }
    }

    private <T> T execute(
            String serviceName,
            String notFoundMessage,
            String conflictMessage,
            boolean writeOp,
            Supplier<T> call) {
        try {
            return call.get();
        } catch (RetryableException ex) {
            if (isTimeout(ex)) {
                String message = writeOp
                        ? "调用 " + serviceName + " 超时，远端写操作结果可能未知"
                        : "调用 " + serviceName + " 超时";
                throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, message);
            }
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "依赖服务不可用：" + serviceName);
        } catch (FeignException ex) {
            int status = ex.status();
            if (status == 404) {
                throw new BusinessException(HttpStatus.NOT_FOUND, notFoundMessage);
            }
            if (status == 409) {
                throw new BusinessException(HttpStatus.CONFLICT, conflictMessage);
            }
            if (status == 503 && ex.contentUTF8().contains("Load balancer does not contain an instance")) {
                throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "依赖服务无可用实例：" + serviceName);
            }
            if (status == 503 || status >= 500 || status <= 0) {
                throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE, "依赖服务不可用或响应异常：" + serviceName);
            }
            throw new BusinessException(HttpStatus.BAD_GATEWAY, "依赖服务拒绝请求：" + serviceName);
        }
    }

    private static boolean isTimeout(Throwable throwable) {
        Throwable current = throwable;
        while (current != null) {
            if (current instanceof SocketTimeoutException || current instanceof HttpTimeoutException) {
                return true;
            }
            String message = current.getMessage();
            if (message != null && message.toLowerCase(Locale.ROOT).contains("timed out")) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }
}
