package com.miyu.backend.storage;

import com.miyu.backend.exception.FileWorkflowException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.UUID;
import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * 首条链路的私有文件存储。正文与元数据分离，磁盘路径只用内部 UUID 构造。
 * 读取由文件服务在鉴权通过后调用，存储层不提供静态路径或 URL。
 */
@Component
@Profile("mysql")
public class PrivateFileStorage {

    private final Path directory;
    private final String configuredKey;
    private final SecureRandom random = new SecureRandom();

    PrivateFileStorage(@Value("${miyu.storage.directory}") Path directory,
                       @Value("${MIYU_FILE_STORAGE_KEY:}") String configuredKey) {
        this.directory = directory.toAbsolutePath().normalize();
        this.configuredKey = configuredKey;
    }

    /** 明文长度取自已登记的版本，和密文分开保存，恢复时必须同时匹配。 */
    public record Stored(UUID key, byte[] nonce, byte[] digest, long size) {}

    /** 已过访问校验但正文交付失败。错误码用于用户提示与审计，响应不包含磁盘路径。 */
    public static final class ReadFailure extends FileWorkflowException {
        private ReadFailure(String code) { super(503, code); }
    }

    /** 写入加密正文并返回版本表需要的定位键、随机 nonce 与明文摘要。 */
    public Stored write(byte[] body) {
        UUID key = UUID.randomUUID();
        byte[] nonce = new byte[12];
        random.nextBytes(nonce);
        byte[] encrypted;
        try {
            encrypted = crypt(Cipher.ENCRYPT_MODE, key, nonce, body);
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException("无法加密私有正文", error);
        }

        try {
            Files.createDirectories(directory, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            Path staging = Files.createTempFile(directory, ".staging-", ".tmp",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            try {
                Files.write(staging, encrypted);
                // 同一私有目录内原子移动，避免版本表引用一份只写了一部分的正文。
                Files.move(staging, resolve(key), StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(staging);
            }
            return new Stored(key, nonce, sha256(body), body.length);
        } catch (IOException exception) {
            throw new UncheckedIOException("无法写入私有存储", exception);
        }
    }

    /** 读取入口共用版本长度、GCM 认证和摘要检查，任一失败均不交付正文。 */
    public byte[] read(Stored metadata) {
        try {
            Path object = resolve(metadata.key());
            // 当前格式不填充，密文只多出 16 字节认证标签。先排除与登记长度不符的文件，
            // 再校验实际读回的数据，避免检查与读取之间对象被替换。目录等异常仍归入读取故障。
            if (Files.isRegularFile(object) && Files.size(object) - 16L != metadata.size()) {
                throw new ReadFailure("FILE_INTEGRITY_FAILED");
            }
            byte[] encrypted = Files.readAllBytes(object);
            if (encrypted.length < 16 || encrypted.length - 16L != metadata.size()
                    || metadata.nonce() == null || metadata.nonce().length != 12) {
                throw new ReadFailure("FILE_INTEGRITY_FAILED");
            }
            byte[] plaintext = crypt(Cipher.DECRYPT_MODE, metadata.key(), metadata.nonce(), encrypted);
            if (!MessageDigest.isEqual(sha256(plaintext), metadata.digest())) throw new ReadFailure("FILE_INTEGRITY_FAILED");
            return plaintext;
        } catch (NoSuchFileException absent) {
            throw new ReadFailure("FILE_CONTENT_MISSING");
        } catch (AEADBadTagException invalid) {
            throw new ReadFailure("FILE_INTEGRITY_FAILED");
        } catch (IOException | GeneralSecurityException | SecurityException unavailable) {
            throw new ReadFailure("FILE_CONTENT_UNREADABLE");
        }
    }

    public void delete(UUID key) {
        try {
            Files.deleteIfExists(resolve(key));
        } catch (IOException exception) {
            throw new UncheckedIOException("无法清理私有文件", exception);
        }
    }

    private Path resolve(UUID key) {
        return directory.resolve(key.toString());
    }

    private byte[] crypt(int mode, UUID storageKey, byte[] nonce, byte[] input) throws GeneralSecurityException {
        byte[] key;
        try {
            key = Base64.getDecoder().decode(configuredKey);
        } catch (IllegalArgumentException invalid) {
            throw new InvalidKeyException("文件存储密钥格式不正确", invalid);
        }
        if (key.length != 32) throw new InvalidKeyException("文件存储密钥长度不正确");
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
        cipher.updateAAD(storageKey.toString().getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        return cipher.doFinal(input);
    }

    private static byte[] sha256(byte[] body) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(body);
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("无法计算文件完整性摘要", exception);
        }
    }
}
