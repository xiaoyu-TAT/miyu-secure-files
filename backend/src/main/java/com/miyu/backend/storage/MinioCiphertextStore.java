package com.miyu.backend.storage;

import com.miyu.backend.storage.PrivateFileStorage.ReadFailure;
import com.miyu.backend.storage.PrivateFileStorage.WriteFailure;
import io.minio.GetBucketPolicyArgs;
import io.minio.GetObjectArgs;
import io.minio.ListObjectsArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import io.minio.errors.ErrorResponseException;
import io.minio.errors.MinioException;
import java.io.IOException;
import java.net.Proxy;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import okhttp3.OkHttpClient;

/**
 * 仅供 PrivateFileStorage 调用的本机 S3 传输层。只接受加密后的字节和随机存储编号，
 * 不接收用户文件名、明文、摘要或正文密钥，不创建桶、修改桶策略或签发下载链接。
 * 使用独立客户端复用连接，随 Spring 上下文关闭。SDK 异常可能包含请求头，禁止直接转发或写日志。
 */
final class MinioCiphertextStore {
    private final MinioClient client;
    private final String bucket;

    MinioCiphertextStore(String endpoint, String bucket, String accessKey, String secretKey) {
        try {
            // 只允许明确的本机地址，拒绝用户信息、路径、查询和重定向。禁止系统代理接收本机 S3 请求。
            URI uri = URI.create(endpoint);
            if (!("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))
                    || !"127.0.0.1".equals(uri.getHost()) || uri.getPort() < 1 || uri.getPort() > 65535
                    || uri.getRawUserInfo() != null || !uri.getRawPath().isEmpty()
                    || uri.getRawQuery() != null || uri.getRawFragment() != null
                    || !bucket.matches("[a-z0-9][a-z0-9-]{1,61}[a-z0-9]") || accessKey.isBlank() || secretKey.isBlank()) {
                throw new IllegalArgumentException();
            }
            // 持有业务行锁期间必须限定等待。写请求中断后不让 HTTP 客户端自动重放。
            var http = new OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
                    .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
                    .connectTimeout(2, TimeUnit.SECONDS).callTimeout(12, TimeUnit.SECONDS).build();
            this.bucket = bucket;
            client = MinioClient.builder().endpoint(endpoint).credentials(accessKey, secretKey)
                    .httpClient(http, true).build();
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("请核对本机 MinIO 地址、私有桶及访问凭据");
        }
    }

    /** 专用桶不配置任何对外策略。不能确认私有性时拒绝本次操作，不擅自修改管理员的桶。 */
    private boolean privateBucket() throws MinioException {
        return client.getBucketPolicy(GetBucketPolicyArgs.builder().bucket(bucket).build()).isEmpty();
    }

    /**
     * 已知长度的内存密文一次上传。即使编号冲突，也不能覆盖既有对象。
     * 返回服务端确认的对象版本号。未启用版本管理时可能为空，调用方只在事务内保留此值。
     */
    String put(UUID key, byte[] encrypted) {
        try {
            if (!privateBucket()) throw new WriteFailure();
            return client.putObject(PutObjectArgs.builder().bucket(bucket).object(key.toString())
                    .data(encrypted, encrypted.length).contentType("application/octet-stream")
                    .headers(Map.of("If-None-Match", "*")).maxRetries(0).build()).versionId();
        } catch (MinioException | IllegalStateException failure) {
            // 写回执不明时没有版本登记。不按推测删除同名对象，避免误删冲突前已经存在的密文。
            throw new WriteFailure();
        }
    }

    /** 只把服务端明确返回的对象不存在归类为缺失。拒绝访问、桶不存在和断连都属于存储故障。 */
    byte[] get(UUID key, int length) {
        try {
            if (!privateBucket()) throw new ReadFailure("FILE_CONTENT_UNREADABLE");
            try (var input = client.getObject(GetObjectArgs.builder().bucket(bucket).object(key.toString()).build())) {
                // 即使上游没有声明长度，也只读登记长度加一个探测字节。认证和摘要比较由同一读回入口完成。
                String size = input.headers().get("Content-Length");
                if (size != null && !size.equals(Integer.toString(length))) throw new ReadFailure("FILE_INTEGRITY_FAILED");
                return input.readNBytes(length + 1);
            }
        } catch (ErrorResponseException failure) {
            throw new ReadFailure("NoSuchKey".equals(failure.errorResponse().code())
                    ? "FILE_CONTENT_MISSING" : "FILE_CONTENT_UNREADABLE");
        } catch (MinioException | IllegalStateException | IOException failure) {
            // 9.0.4 的同步适配器会把部分底层连接故障包装为 IllegalStateException。
            // 不向业务层传递 SDK 异常，以免停机时返回 500 并回滚本应保留的失败审计。
            throw new ReadFailure("FILE_CONTENT_UNREADABLE");
        }
    }

    /**
     * 只补偿已确认回滚的那次写入。版本桶若只传对象名会留下历史密文和删除标记，
     * 而按键清空历史又会误删别的写入。服务端给了版本号就必须原样传回，包括字符串 null。
     * 没有版本号的普通桶仍按随机编号删除。精确删除失败时不可退回整键删除。
     */
    void remove(UUID key, String objectVersion) {
        try {
            var target = RemoveObjectArgs.builder().bucket(bucket).object(key.toString());
            if (objectVersion != null) target.versionId(objectVersion);
            client.removeObject(target.build());
        } catch (MinioException | IllegalStateException failure) {
            throw new IllegalStateException("私有对象桶中本次回滚的密文未能清理");
        }
    }

    /** 归档销毁须核对全部对象版本，不能把最新删除标记或无读取权限理解成对象已经消失。 */
    boolean hasObject(UUID key) {
        return !versions(key).isEmpty();
    }

    /**
     * 先收齐清单，再按精确的对象名和版本逐一删除，避免边翻页边删除跳过记录。
     * 服务端可能把未启用版本管理时的版本号表示成字符串 null，该值必须原样传回。
     * 断连、权限不足或对象锁等均会阻止整张申请完成。重试时重新列出剩余版本。
     */
    void eraseVersions(UUID key) {
        List<String> versions = versions(key);
        try {
            for (String version : versions) {
                var target = RemoveObjectArgs.builder().bucket(bucket).object(key.toString());
                if (version != null) target.versionId(version);
                client.removeObject(target.build());
            }
        } catch (MinioException | IllegalStateException failure) {
            throw new IllegalStateException("未能清理私有桶中的对象版本");
        }
    }

    /** 前缀仅用于缩小服务端结果。必须再次比较完整名称，不能影响同前缀对象或其他版本的原件。 */
    private List<String> versions(UUID key) {
        try {
            if (!privateBucket()) throw new IllegalStateException();
            String name = key.toString();
            var args = ListObjectsArgs.builder().bucket(bucket).prefix(name).recursive(true)
                    .includeVersions(true).build();
            var versions = new ArrayList<String>();
            for (var result : client.listObjects(args)) {
                var item = result.get();
                if (name.equals(item.objectName())) versions.add(item.versionId());
            }
            return versions;
        } catch (MinioException | IllegalStateException failure) {
            throw new IllegalStateException("未能核对私有桶中的对象版本");
        }
    }

    void close() {
        try {
            client.close();
        } catch (Exception failure) {
            throw new IllegalStateException("本机私有存储客户端关闭失败");
        }
    }
}
