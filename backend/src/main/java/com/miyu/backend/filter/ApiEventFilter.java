package com.miyu.backend.filter;

import com.miyu.backend.config.LocalWebConfiguration;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Set;
import java.util.UUID;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterProperties;
import org.springframework.context.annotation.Profile;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 在 HTTPS 服务中补记同步 API 的结果，包括身份检查提前结束的请求。
 * 启动器指定私有目录才启用。业务审计仍由各业务事务负责，二者共享请求编号。
 * 数据从固定字段构造，任何阶段均不拼接完整 URL、请求头、查询、账号或正文。
 */
// 事件记录要包住整个认证链。否则未登录、过期或同源检查拒绝会提前返回，无法在这里补记。
@Order(SecurityFilterProperties.DEFAULT_FILTER_ORDER - 1)
@Component
@Profile("mysql & https")
@ConditionalOnProperty(name = "miyu.https.events")
final class ApiEventFilter extends OncePerRequestFilter {
    private static final Logger ALERT = LoggerFactory.getLogger(ApiEventFilter.class);
    private static final Set<String> METHODS = Set.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS");
    private static final String PREFIX = "/api/v1/";
    private final Path directory;

    /** 启动时检查归档目录，遇到符号链接或权限不符时抛出 IOException，避免写入非私有位置。 */
    ApiEventFilter(@Value("${miyu.https.events}") Path directory) throws IOException {
        this.directory = directory.toAbsolutePath().normalize();
        var mode = PosixFilePermissions.fromString("rwx------");
        Files.createDirectories(this.directory, PosixFilePermissions.asFileAttribute(mode));
        if (!Files.isDirectory(this.directory, LinkOption.NOFOLLOW_LINKS)
                || !Files.getPosixFilePermissions(this.directory, LinkOption.NOFOLLOW_LINKS).equals(mode)) {
            throw new IOException("请求事件目录需要独立、仅限所属用户访问的私有目录");
        }
    }

    /** 只有业务 API 写入请求记录，静态页面和健康探针不计入。 */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith(PREFIX);
    }

    /** 先创建追踪号，再让后续过滤器和控制器处理请求。仅同步响应在此确定最终状态，异步执行尚未结束。 */
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        UUID trace = LocalWebConfiguration.trace(request);
        int status = 500;
        try {
            chain.doFilter(request, response);
            status = response.getStatus();
        } finally {
            // 已由 MVC 处理的拒绝使用实际状态。异常逸出时只记录服务失败，保留原异常交给容器。
            if (!request.isAsyncStarted()) {
                try {
                    append(Instant.now(), trace, request.getRequestURI(), request.getMethod(), status);
                } catch (IOException | SecurityException failure) {
                    // 不能让一次补记失败把已提交的授权变成前端可重试的业务失败。
                    ALERT.error("API_EVENT_WRITE_FAILED 请求事件未能写入，请检查私有目录权限和剩余空间");
                }
            }
        }
    }

    /** 把原始路径归入有限的业务类别，写入归档时只保留分类，避免保存路径中的敏感信息。 */
    private static String group(String uri) {
        if (uri.startsWith(PREFIX + "auth/")) return "AUTH";
        if (uri.startsWith(PREFIX + "public/shares/")) return "SHARE";
        if (uri.startsWith(PREFIX + "files/") || uri.equals(PREFIX + "files")) return "FILE";
        return "OTHER";
    }

    /**
     * 时间由服务端产生，按 UTC 整日归档。仅追加，无删除任务。
     * 单进程内按记录串行写入，文件已存在时也复核类型和权限，不覆盖原记录。
     */
    synchronized void append(Instant time, UUID trace, String uri, String method, int status) throws IOException {
        Path file = directory.resolve(time.atZone(ZoneOffset.UTC).toLocalDate() + ".tsv");
        var mode = PosixFilePermissions.fromString("rw-------");
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)
                && (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                || !Files.getPosixFilePermissions(file, LinkOption.NOFOLLOW_LINKS).equals(mode))) {
            throw new IOException("请求事件归档文件不可用");
        }
        String verb = METHODS.contains(method) ? method : "OTHER";
        ByteBuffer line = StandardCharsets.US_ASCII.encode(time + "\t" + trace + "\t" + group(uri)
                + "\t" + verb + "\t" + status + "\n");
        try (var channel = Files.newByteChannel(file, Set.of(StandardOpenOption.CREATE, StandardOpenOption.APPEND,
                LinkOption.NOFOLLOW_LINKS), PosixFilePermissions.asFileAttribute(mode))) {
            while (line.hasRemaining()) channel.write(line);
        }
    }
}
