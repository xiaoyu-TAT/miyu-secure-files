package com.miyu.backend.ai;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

/**
 * 湖南工商大学知识库公开检索的密钥文件校验。调用方仅在准备发起获准请求时读取。
 * 不满足路径、权限、长度或格式规则时返回空串，读取异常交给调用方执行降级。
 */
public final class DeepSeekKeyFile {
    private DeepSeekKeyFile() {}

    /** 启动脚本从项目根运行。密钥只读，项目内、相对路径及最终指向项目内的路径均拒绝。 */
    public static String readPrivateKey(Path projectDirectory, Path configured) throws IOException {
        if (!configured.isAbsolute()) return "";
        Path project = projectDirectory.toAbsolutePath().normalize();
        Path path = configured.normalize();
        // 先用仓库入口确认基准目录，再核对磁盘上的实际位置，防止父目录的符号链接指回项目。
        if (path.startsWith(project) || !Files.isRegularFile(project.resolve("start.sh"), LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                || path.toRealPath().startsWith(project.toRealPath())) return "";
        var permissions = PosixFilePermissions.toString(Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS));
        if (!permissions.equals("rw-------") && !permissions.equals("r--------")) return "";
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            // 多读一个字节区分“恰好到上限”和“内容超长”，防止把截断后的前缀误作有效配置。
            var bytes = input.readNBytes(1025);
            if (bytes.length > 1024) return "";
            String key = new String(bytes, StandardCharsets.UTF_8).strip();
            return key.matches("[A-Za-z0-9_-]{16,200}") ? key : "";
        }
    }
}
