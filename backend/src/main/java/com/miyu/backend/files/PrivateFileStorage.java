package com.miyu.backend.files;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.UUID;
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
class PrivateFileStorage {

    private final Path directory;
    private final String configuredKey;
    private final SecureRandom random = new SecureRandom();

    PrivateFileStorage(@Value("${miyu.storage.directory}") Path directory,
                       @Value("${MIYU_FILE_STORAGE_KEY:}") String configuredKey) {
        this.directory = directory.toAbsolutePath().normalize();
        this.configuredKey = configuredKey;
    }

    record Stored(UUID key, byte[] nonce, byte[] digest) {}

    /** 写入加密正文并返回版本表需要的定位键、随机 nonce 与明文摘要。 */
    Stored write(byte[] body) {
        UUID key = UUID.randomUUID();
        byte[] nonce = new byte[12];
        random.nextBytes(nonce);
        byte[] encrypted = crypt(Cipher.ENCRYPT_MODE, key, nonce, body);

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
            return new Stored(key, nonce, sha256(body));
        } catch (IOException exception) {
            throw new UncheckedIOException("无法写入私有存储", exception);
        }
    }

    /** 先验证 GCM 认证标签和完整性摘要，两者通过后才向服务层返回明文。 */
    byte[] read(Stored metadata) {
        try {
            byte[] encrypted = Files.readAllBytes(resolve(metadata.key()));
            byte[] plaintext = crypt(Cipher.DECRYPT_MODE, metadata.key(), metadata.nonce(), encrypted);
            if (!MessageDigest.isEqual(sha256(plaintext), metadata.digest())) {
                throw new IllegalStateException("私有文件摘要校验失败");
            }
            return plaintext;
        } catch (IOException exception) {
            throw new UncheckedIOException("无法读取私有存储", exception);
        }
    }

    void delete(UUID key) {
        try {
            Files.deleteIfExists(resolve(key));
        } catch (IOException exception) {
            throw new UncheckedIOException("无法清理私有文件", exception);
        }
    }

    private Path resolve(UUID key) {
        return directory.resolve(key.toString());
    }

    private byte[] crypt(int mode, UUID storageKey, byte[] nonce, byte[] input) {
        byte[] key = Base64.getDecoder().decode(configuredKey);
        if (key.length != 32) {
            throw new IllegalStateException("请通过本机环境提供 32 字节 Base64 文件存储密钥");
        }
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
            cipher.updateAAD(storageKey.toString().getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            return cipher.doFinal(input);
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("私有文件认证加密处理失败", exception);
        }
    }

    private static byte[] sha256(byte[] body) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(body);
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("无法计算文件完整性摘要", exception);
        }
    }
}
