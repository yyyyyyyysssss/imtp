package org.imtp.desktop.component;

import com.fasterxml.jackson.core.type.TypeReference;
import lombok.extern.slf4j.Slf4j;
import okhttp3.*;
import org.imtp.common.utils.JsonUtil;
import org.imtp.desktop.Config;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.security.cert.X509Certificate;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

@Slf4j
public class OKHttpClientHelper {

    private static final MediaType JSON_MEDIA_TYPE = MediaType.parse("application/json; charset=utf-8");

    private final OkHttpClient okHttpClient;
    private final Config config;

    private static volatile OKHttpClientHelper instance;
    private static final Lock LOCK = new ReentrantLock();

    private OKHttpClientHelper() {
        this.okHttpClient = buildClient();
        this.config = Config.getInstance();
    }

    public static OKHttpClientHelper getInstance() {
        if (instance == null) {
            LOCK.lock();
            try {
                if (instance == null) {
                    instance = new OKHttpClientHelper();
                }
            } finally {
                LOCK.unlock();
            }
        }
        return instance;
    }

    public OkHttpClient rawClient() {
        return okHttpClient;
    }

    public <T> T doGet(String url, TypeReference<T> typeReference) {
        Request request = new Request.Builder()
                .url(resolveUrl(url))
                .get()
                .build();
        return execute(request, typeReference);
    }

    public <T> T doPost(String url, Object body, TypeReference<T> typeReference) {
        RequestBody requestBody = body == null
                ? RequestBody.create(new byte[0], JSON_MEDIA_TYPE)
                : RequestBody.create(JsonUtil.toJSONString(body), JSON_MEDIA_TYPE);
        Request request = new Request.Builder()
                .url(resolveUrl(url))
                .post(requestBody)
                .build();
        return execute(request, typeReference);
    }

    public <T> T doPost(String url, RequestBody requestBody, TypeReference<T> typeReference) {
        Request request = new Request.Builder()
                .url(resolveUrl(url))
                .post(requestBody)
                .build();
        return execute(request, typeReference);
    }

    public <T> T doDelete(String url, Object body, TypeReference<T> typeReference) {
        RequestBody requestBody = body == null
                ? RequestBody.create(new byte[0], JSON_MEDIA_TYPE)
                : RequestBody.create(JsonUtil.toJSONString(body), JSON_MEDIA_TYPE);
        Request request = new Request.Builder()
                .url(resolveUrl(url))
                .delete(requestBody)
                .build();
        return execute(request, typeReference);
    }

    public void doPost(String url, Object body, Callback callback) {
        RequestBody requestBody = RequestBody.create(JsonUtil.toJSONString(body), JSON_MEDIA_TYPE);
        Request request = new Request.Builder()
                .url(resolveUrl(url))
                .post(requestBody)
                .build();
        execute(request, callback);
    }

    public void asyncGet(String url, Callback callback) {
        Request request = new Request.Builder()
                .url(resolveUrl(url))
                .get()
                .build();
        execute(request, callback);
    }

    public void execute(Request request, Callback callback) {
        okHttpClient.newCall(request).enqueue(callback);
    }

    public <T> T execute(Request request, TypeReference<T> typeReference) {
        try (Response response = okHttpClient.newCall(request).execute()) {
            ResponseBody body = response.body();
            if (response.isSuccessful()) {
                if (body != null) {
                    String str = body.string();
                    if (!str.isEmpty()) {
                        return JsonUtil.parseObject(str, typeReference);
                    }
                }
                return null;
            } else {
                String error = body != null ? body.string() : "";
                throw new RuntimeException("HTTP " + response.code() + " " + request.url().encodedPath() + ": " + error);
            }
        } catch (IOException e) {
            log.error("HTTP request error: {}", request.url(), e);
            throw new RuntimeException(e);
        }
    }

    private String resolveUrl(String url) {
        if (url.startsWith("http://") || url.startsWith("https://")) {
            return url;
        }
        return config.getApiHost() + url;
    }

    private OkHttpClient buildClient() {
        OkHttpClient.Builder builder = new OkHttpClient.Builder()
                .connectionPool(new ConnectionPool(50, 30, TimeUnit.SECONDS))
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .addInterceptor(new AuthorizationInterceptor());
        SSLSocketFactory sf = createSSLSocketFactory();
        if (sf != null) {
            builder.sslSocketFactory(sf, new TrustAllCerts())
                    .hostnameVerifier((h, s) -> true);
        }
        return builder.build();
    }

    private SSLSocketFactory createSSLSocketFactory() {
        try {
            SSLContext tls = SSLContext.getInstance("TLS");
            tls.init(null, new TrustManager[]{new TrustAllCerts()}, null);
            return tls.getSocketFactory();
        } catch (Exception e) {
            log.error("Init okhttp SSLSocketFactory error", e);
            return null;
        }
    }

    public static class TrustAllCerts implements X509TrustManager {
        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) {
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) {
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }
}
