package org.imtp.api.config.minio;

import io.minio.MinioAsyncClient;
import io.minio.MinioClient;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import okhttp3.ConnectionPool;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * @Description
 * @Author ys
 * @Date 2024/8/17 15:36
 */
@Configuration
@ConfigurationProperties(prefix = "minio")
@Getter
@Setter
@Slf4j
public class MinioConfig {

    private String endpoint;

    private String accessKey;

    private String secretKey;

    private String bucketName;

    @Bean
    public OkHttpClient minioOkHttpClient() {
        // 控制空闲连接数和存活时间，避免公网/NAT/代理提前关闭空闲连接导致 OkHttp 复用半关闭连接报 Connection reset
        ConnectionPool connectionPool = new ConnectionPool(
                32,
                15,
                TimeUnit.SECONDS
        );
        return new OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .protocols(List.of(Protocol.HTTP_1_1))
                .connectionPool(connectionPool)
                .retryOnConnectionFailure(true)
                .build();
    }

    @Bean
    public MinioClient minioClient(OkHttpClient minioOkHttpClient){

        return MinioClient
                .builder()
                .endpoint(endpoint)
                .credentials(accessKey,secretKey)
                .httpClient(minioOkHttpClient)
                .build();
    }

    @Bean
    public MinioAsyncClient minioAsyncClient(OkHttpClient minioOkHttpClient){
        return MinioAsyncClient
                .builder()
                .endpoint(endpoint)
                .credentials(accessKey,secretKey)
                .httpClient(minioOkHttpClient)
                .build();
    }

}
