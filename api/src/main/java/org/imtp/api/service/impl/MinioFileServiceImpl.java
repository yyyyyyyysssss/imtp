package org.imtp.api.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import groovy.lang.Tuple2;
import io.minio.GetObjectResponse;
import io.minio.StatObjectResponse;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.imtp.api.config.exception.BusinessException;
import org.imtp.api.config.minio.MinioHelper;
import org.imtp.api.domain.dto.FileRangeDTO;
import org.imtp.api.domain.entity.FileUpload;
import org.imtp.api.domain.vo.FileStreamVO;
import org.imtp.api.enums.FileStorageType;
import org.imtp.api.mapper.FileUploadMapper;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * @Description
 * @Author ys
 * @Date 2024/8/19 10:19
 */
@Primary
@Service("minioFileService")
@Slf4j
public class MinioFileServiceImpl extends AbstractFileService {

    /**
     * 视频/大文件开放式 Range 请求（如 bytes=0-）单次分片上限：2MB，
     * 避免浏览器探测或拖动进度条时每次都向 MinIO 拉取整部视频引发连接中断与带宽浪费。
     */
    private static final long DEFAULT_RANGE_CHUNK_SIZE = 2L * 1024 * 1024;

    private static final int STAT_CACHE_MAX_SIZE = 512;

    private final Map<String, ObjectStatMeta> statCache = Collections.synchronizedMap(
            new LinkedHashMap<>(128, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, ObjectStatMeta> eldest) {
                    return size() > STAT_CACHE_MAX_SIZE;
                }
            }
    );

    @Resource
    MinioHelper minioHelper;

    @Resource
    FileUploadMapper fileUploadMapper;

    @Override
    public FileStorageType fileStorageType() {
        return FileStorageType.MINIO;
    }

    @Override
    public String getUploadId(String objectName, String fileType) {
        return minioHelper.uploadId(objectName, fileType);
    }

    @Override
    public String storePart(String uploadId, InputStream inputStream, String objectName, Long chunkSize, Integer chunkIndex, Long partSize) {
        return minioHelper.uploadPart(uploadId, inputStream, objectName, chunkIndex, partSize);
    }

    @Override
    public Tuple2<String, String> mergePart(String uploadId, String objectName, Integer totalChunk) {
        return minioHelper.mergePart(uploadId, objectName, totalChunk);
    }

    @Override
    public String generateTemporaryUrl(String uploadId, Duration duration) {
        QueryWrapper<FileUpload> fileUploadQueryWrapper = new QueryWrapper<>();
        fileUploadQueryWrapper.select("id,file_name,access_url,original_url");
        fileUploadQueryWrapper.eq("upload_id", uploadId);
        FileUpload fileUpload = fileUploadMapper.selectOne(fileUploadQueryWrapper);
        if (fileUpload == null) {
            throw new BusinessException("该上传任务不存在: " + uploadId);
        }
        String originalUrl = fileUpload.getOriginalUrl();
        String objectName = originalUrl.substring(originalUrl.lastIndexOf("/") + 1);
        return minioHelper.generateTemporaryAccessUrl(objectName, duration);
    }

    @Override
    public Tuple2<String, String> simpleUpload(InputStream inputStream, String objectName, String contentType, Long size) {
        return minioHelper.upload(inputStream, objectName, contentType, size);
    }

    @Override
    public InputStream download(String bucketName, String objectName) {
        return minioHelper.download(bucketName, objectName);
    }

    @Override
    public FileStreamVO getFileStream(String bucketName, String objectName, FileRangeDTO range) {
        Map<String, String> headerMap = new HashMap<>();
        // 如果没有指定范围，则直接下载整个文件（仅透传安全的内容头，避免复制 Connection/Transfer-Encoding 等逐跳头）
        if (range == null) {
            GetObjectResponse objectResponse = minioHelper.download(bucketName, objectName);
            copySafeHeader(objectResponse, headerMap, HttpHeaders.CONTENT_TYPE);
            copySafeHeader(objectResponse, headerMap, HttpHeaders.CONTENT_LENGTH);
            copySafeHeader(objectResponse, headerMap, HttpHeaders.ETAG);
            copySafeHeader(objectResponse, headerMap, HttpHeaders.LAST_MODIFIED);
            headerMap.put(HttpHeaders.ACCEPT_RANGES, "bytes");
            return new FileStreamVO(outputStream -> streamFile(objectResponse, outputStream), headerMap);
        }
        // 指定范围时获取文件元信息（同对象名不可变，缓存元信息避免每个分片重复 HEAD）
        ObjectStatMeta statMeta = getObjectStatMeta(bucketName, objectName);
        long size = statMeta.size();
        // 验证范围
        validateRange(range, size);

        long start = range.getStart();
        long end = range.getEnd() == -1
                ? Math.min(start + DEFAULT_RANGE_CHUNK_SIZE - 1, size - 1)
                : Math.min(range.getEnd(), size - 1);
        long length = end - start + 1;
        // 设置响应头
        headerMap.put(HttpHeaders.ACCEPT_RANGES, "bytes");
        if (statMeta.contentType() != null && !statMeta.contentType().isBlank()) {
            headerMap.put(HttpHeaders.CONTENT_TYPE, statMeta.contentType());
        }
        if (statMeta.etag() != null && !statMeta.etag().isBlank()) {
            headerMap.put(HttpHeaders.ETAG, formatEtag(statMeta.etag()));
        }
        if (statMeta.lastModified() != null) {
            headerMap.put(HttpHeaders.LAST_MODIFIED, DateTimeFormatter.RFC_1123_DATE_TIME.format(statMeta.lastModified()));
        }
        headerMap.put(HttpHeaders.CONTENT_RANGE, "bytes " + start + "-" + end + "/" + size);
        headerMap.put(HttpHeaders.CONTENT_LENGTH, String.valueOf(length));
        // 读取分片
        GetObjectResponse rangeObjectResponse = minioHelper.download(bucketName, objectName, start, length);
        return new FileStreamVO(outputStream -> streamFile(rangeObjectResponse, outputStream), headerMap);
    }

    private ObjectStatMeta getObjectStatMeta(String bucketName, String objectName) {
        String key = bucketName + "/" + objectName;
        ObjectStatMeta cached = statCache.get(key);
        if (cached != null) {
            return cached;
        }
        StatObjectResponse stat = minioHelper.statObject(bucketName, objectName);
        ObjectStatMeta meta = new ObjectStatMeta(
                stat.size(),
                stat.contentType(),
                stat.etag(),
                stat.lastModified()
        );
        statCache.put(key, meta);
        return meta;
    }

    private void copySafeHeader(GetObjectResponse response, Map<String, String> target, String headerName) {
        String value = response.headers().get(headerName);
        if (value != null && !value.isBlank()) {
            target.put(headerName, value);
        }
    }

    private String formatEtag(String etag) {
        if (etag.startsWith("\"") && etag.endsWith("\"")) {
            return etag;
        }
        return "\"" + etag + "\"";
    }

    private void validateRange(FileRangeDTO range, long size) {
        if (size <= 0 || range.getStart() < 0 || range.getStart() >= size ||
                (range.getEnd() != -1 && range.getEnd() < range.getStart())) {
            throw new BusinessException("Invalid range: The range exceeds the file size.");
        }
    }

    @Override
    public String pathSeparator() {
        return "/";
    }

    @Override
    protected String bucketName() {
        return minioHelper.getBucketName();
    }

    private record ObjectStatMeta(long size, String contentType, String etag, ZonedDateTime lastModified) {
    }
}
