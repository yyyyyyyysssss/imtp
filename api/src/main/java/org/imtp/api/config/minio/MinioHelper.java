package org.imtp.api.config.minio;

import com.google.common.collect.HashMultimap;
import com.google.common.collect.Multimap;
import groovy.lang.Tuple2;
import io.minio.*;
import io.minio.http.Method;
import io.minio.messages.Part;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import okhttp3.OkHttpClient;
import org.imtp.api.config.exception.MinioException;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.SocketException;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;

/**
 * @Description
 * @Author ys
 * @Date 2024/8/19 13:37
 */
@Component
@Slf4j
public class MinioHelper extends MinioAsyncClient {

    @Resource
    private MinioClient minioClient;

    @Resource
    private MinioConfig minioConfig;

    @Resource
    private OkHttpClient minioOkHttpClient;

    private static final int READ_RETRY_MAX_ATTEMPTS = 3;

    //去除首尾的双引号
    private String etagRegex = "^\"|\"$";

    public MinioHelper(MinioAsyncClient minioAsyncClient) {
        super(minioAsyncClient);
    }

    public String uploadId(String objectName,String fileType) {
        try {
            Multimap<String,String> header = HashMultimap.create();
            header.put("Content-Type",fileType);
            CompletableFuture<CreateMultipartUploadResponse> multipartUploadAsync = this.createMultipartUploadAsync(
                    minioConfig.getBucketName(),
                    null,
                    objectName,
                    header,
                    null
            );
            return multipartUploadAsync.get().result().uploadId();
        } catch (Exception e) {
            log.error("获取minio uploadId异常: ", e);
            throw new MinioException("获取uploadId异常");
        }
    }

    public String uploadPart(String uploadId,InputStream inputStream,String objectName,Integer chunkIndex,Long partSize) throws MinioException{
        try {
            CompletableFuture<UploadPartResponse> completableFuture = this.uploadPartAsync(
                    minioConfig.getBucketName(),
                    null,
                    objectName,
                    inputStream,
                    partSize,
                    uploadId,
                    chunkIndex + 1,
                    null,
                    null
            );
            UploadPartResponse uploadPartResponse = completableFuture.get();
            return uploadPartResponse.etag().replaceAll(etagRegex, "");
        } catch (Exception e) {
            //取消上传
            abortUpload(uploadId,objectName);
            throw new MinioException("minio分片上传异常:" + e.getMessage());
        }
    }

    public Tuple2<String, String> mergePart(String uploadId,String objectName,Integer totalChunk) throws MinioException{
        List<Part> parts = listParts(uploadId, objectName ,totalChunk);
        try {
            CompletableFuture<ObjectWriteResponse> completableFuture = this.completeMultipartUploadAsync(
                    minioConfig.getBucketName(),
                    null,
                    objectName,
                    uploadId,
                    parts.toArray(new Part[]{}),
                    null,
                    null
            );
            ObjectWriteResponse objectWriteResponse = completableFuture.get();
            String accessUrl = getAccessUrl(objectName);
            String etag = objectWriteResponse.etag().replaceAll(etagRegex, "");
            return new Tuple2<>(etag, accessUrl);
        } catch (Exception e) {
            //取消上传
            abortUpload(uploadId,objectName);
            throw new MinioException("minio分片合并异常:" + e.getMessage());
        }
    }

    public List<Part> listParts(String uploadId,String objectName,Integer totalChunk) throws MinioException{
        try {
            CompletableFuture<ListPartsResponse> completableFuture = this.listPartsAsync(
                    minioConfig.getBucketName(),
                    null,
                    objectName,
                    totalChunk,
                    0,
                    uploadId,
                    null,
                    null
            );
            ListPartsResponse listPartsResponse = completableFuture.get();
            return listPartsResponse.result().partList();
        } catch (Exception e) {
            throw new MinioException("minio获取分片异常:" + e.getMessage());
        }
    }

    public StatObjectResponse statObject(String bucketName,String objectName){
        StatObjectArgs statObjectArgs = StatObjectArgs
                .builder()
                .bucket(bucketName)
                .object(objectName)
                .build();
        try {
            return executeReadWithRetry("statObject", () -> minioClient.statObject(statObjectArgs));
        } catch (Exception e) {
            log.error("statObject error: ", e);
            throw new MinioException("获取对象状态异常");
        }
    }


    public Tuple2<String, String> upload(String filepath, String objectName) throws MinioException{
        try {
            UploadObjectArgs uploadObjectArgs = UploadObjectArgs
                    .builder()
                    .bucket(minioConfig.getBucketName())
                    .object(objectName)
                    .filename(filepath)
                    .build();
            ObjectWriteResponse objectWriteResponse = minioClient.uploadObject(uploadObjectArgs);
            String accessUrl = getAccessUrl(objectName);
            String etag = objectWriteResponse.etag().replaceAll(etagRegex, "");
            return new Tuple2<>(etag, accessUrl);
        } catch (Exception e) {
            log.error("uploadMinio error: ", e);
            throw new MinioException("minio根据路径上传异常: " + filepath);
        }
    }

    public Tuple2<String, String> upload(InputStream inputStream,String objectName,String contentType,Long size) throws MinioException{
        try {
            PutObjectArgs putObjectArgs = PutObjectArgs
                    .builder()
                    .bucket(minioConfig.getBucketName())
                    .contentType(contentType)
                    .object(objectName)
                    .stream(inputStream, size, -1)
                    .build();
            ObjectWriteResponse objectWriteResponse = minioClient.putObject(putObjectArgs);
            String accessUrl = getAccessUrl(objectName);
            String etag = objectWriteResponse.etag().replaceAll(etagRegex, "");
            return new Tuple2<>(etag, accessUrl);
        } catch (Exception e) {
            log.error("uploadMinio error: ", e);
            throw new MinioException("minio根据MultipartFile上传异常: " + objectName);
        }
    }

    public GetObjectResponse download(String bucketName,String objectName){

        return download(bucketName, objectName,null,null);
    }

    public GetObjectResponse download(String bucketName,String objectName,Long offset,Long length){
        GetObjectArgs.Builder builder = GetObjectArgs.builder();
        builder.bucket(bucketName)
                .object(objectName);
        if(offset != null && length != null) {
            builder.offset(offset)
                    .length(length);
        }
        GetObjectArgs getObjectArgs = builder.build();
        try {
            return executeReadWithRetry("download", () -> minioClient.getObject(getObjectArgs));
        } catch (Exception e) {
            log.error("download error: ", e);
            throw new MinioException(e.getMessage());
        }
    }

    private <T> T executeReadWithRetry(String action, Callable<T> actionCall) throws Exception {
        Exception lastException = null;
        for (int attempt = 1; attempt <= READ_RETRY_MAX_ATTEMPTS; attempt++) {
            try {
                return actionCall.call();
            } catch (Exception e) {
                lastException = e;
                if (attempt < READ_RETRY_MAX_ATTEMPTS && isTransientConnectionError(e)) {
                    log.warn("minio {} transient connection error (attempt {}/{}): {}, evicting idle connections and retrying",
                            action, attempt, READ_RETRY_MAX_ATTEMPTS, e.getMessage());
                    minioOkHttpClient.connectionPool().evictAll();
                    continue;
                }
                throw e;
            }
        }
        throw lastException;
    }

    private boolean isTransientConnectionError(Throwable throwable) {
        Throwable current = throwable;
        while (current != null) {
            if (current instanceof SocketException || current instanceof EOFException) {
                return true;
            }
            if (current instanceof IOException) {
                String msg = current.getMessage();
                if (msg != null && (msg.contains("Connection reset")
                        || msg.contains("unexpected end of stream")
                        || msg.contains("Broken pipe"))) {
                    return true;
                }
            }
            current = current.getCause();
        }
        return false;
    }

    public String generateTemporaryAccessUrl(String name, Duration duration) throws MinioException{
        try {
            GetPresignedObjectUrlArgs args = GetPresignedObjectUrlArgs
                    .builder()
                    .method(Method.GET)
                    .bucket(minioConfig.getBucketName())
                    .expiry((int) duration.toSeconds())
                    .object(name)
                    .build();
            return minioClient.getPresignedObjectUrl(args);
        } catch (Exception e) {
            log.error("getTemporaryAccessUrl error: ", e);
            throw new MinioException(e.getMessage());
        }
    }

    public String generateTemporaryDownloadUrl(String name) throws MinioException{
        try {
            Map<String, String> map = new HashMap<>();
            map.put("response-content-type", MediaType.APPLICATION_OCTET_STREAM_VALUE);
            GetPresignedObjectUrlArgs args = GetPresignedObjectUrlArgs
                    .builder()
                    .method(Method.GET)
                    .bucket(minioConfig.getBucketName())
                    .object(name)
                    .extraQueryParams(map)
                    .build();
            return minioClient.getPresignedObjectUrl(args);
        } catch (Exception e) {
            log.error("getTemporaryDownloadUrl error: ", e);
            throw new MinioException("获取限时文件访问url异常: " + name);
        }
    }

    public String getBucketName(){

        return minioConfig.getBucketName();
    }


    private String getAccessUrl(String filename) {
        return minioConfig.getEndpoint() + "/" + minioConfig.getBucketName() + "/" + filename;
    }

    private void abortUpload(String uploadId,String objectName){
        try {
            this.abortMultipartUploadAsync(
                    minioConfig.getBucketName(),
                    null,
                    objectName,
                    uploadId,
                    null,
                    null
            );
        } catch (Exception e) {
            throw new MinioException("minio分片取消上传异常:" + e.getMessage());
        }
    }

}
