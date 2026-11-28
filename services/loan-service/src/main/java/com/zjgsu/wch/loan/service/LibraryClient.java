package com.zjgsu.wch.loan.service;
import com.zjgsu.wch.loan.exception.BusinessException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.client.discovery.DiscoveryClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.*;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.*;
@Component
public class LibraryClient {
    private static final Logger log = LoggerFactory.getLogger(LibraryClient.class);
    private final RestTemplate http;
    private final DiscoveryClient discovery;
    public record ReaderView(Long id,String name,boolean active) {}
    public record CopyView(Long id,Long bookId,boolean borrowed) {}
    public LibraryClient(DiscoveryClient discovery,
                         @Value("${dependencies.connect-timeout-ms:2000}") int connectTimeout,
                         @Value("${dependencies.read-timeout-ms:3000}") int readTimeout) {
        this.discovery=discovery;
        SimpleClientHttpRequestFactory factory=new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(connectTimeout); factory.setReadTimeout(readTimeout);
        this.http=new RestTemplate(factory);
    }
    public void validateReader(Long id) {
        ReaderView reader=request("reader-service","/api/readers/"+id,HttpMethod.GET,ReaderView.class);
        if(reader==null || !reader.active()) throw new BusinessException(HttpStatus.CONFLICT,"读者不可借阅");
    }
    public void borrowCopy(Long id) { request("book-service","/api/copies/"+id+"/borrow",HttpMethod.POST,CopyView.class); }
    public void returnCopy(Long id) { request("book-service","/api/copies/"+id+"/return",HttpMethod.POST,CopyView.class); }
    private <T> T request(String serviceName,String path,HttpMethod method,Class<T> type) {
        // Resolve on every request so subsequent operations see current discovery results.
        final java.util.List<org.springframework.cloud.client.ServiceInstance> instances;
        try {
            instances = discovery.getInstances(serviceName);
        } catch (RuntimeException ex) {
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE,"服务发现失败："+serviceName);
        }
        if (instances.isEmpty()) {
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE,"依赖服务无可用实例："+serviceName);
        }
        var uri = instances.getFirst().getUri().resolve(path);
        log.info("Discovery HTTP {} {} -> {}", method, serviceName, uri);
        try { return http.exchange(uri,method,HttpEntity.EMPTY,type).getBody(); }
        catch(HttpClientErrorException ex) {
            if(ex.getStatusCode().value()==404) throw new BusinessException(HttpStatus.NOT_FOUND,"依赖资源不存在");
            if(ex.getStatusCode().value()==409) throw new BusinessException(HttpStatus.CONFLICT,"依赖资源状态冲突");
            throw new BusinessException(HttpStatus.BAD_GATEWAY,"依赖服务拒绝请求");
        } catch(RestClientException ex) {
            throw new BusinessException(HttpStatus.SERVICE_UNAVAILABLE,"依赖服务不可用或调用超时");
        }
    }
}
