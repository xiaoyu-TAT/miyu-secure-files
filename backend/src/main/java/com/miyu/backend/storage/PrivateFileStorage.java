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
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 文件服务、分享服务和知识库共用的私有文件存储。正文与元数据分离，磁盘路径只用内部 UUID 构造。
 * 从 write 看密文落盘与版本元数据的生成，再看 read 如何验证并还原正文。调用方负责鉴权，存储层不提供静态路径或 URL。
 */
@Component
@Profile("mysql")
public class PrivateFileStorage {

    // 私有密文存放目录，路径在构造时转为绝对路径并规范化。
    private final Path directory;
    // 由运行环境提供的密钥配置，仅供加解密使用，不随版本元数据写入数据库。
    private final String configuredKey;
    private final SecureRandom random = new SecureRandom();

    PrivateFileStorage(@Value("${miyu.storage.directory}") Path directory,
                       @Value("${MIYU_FILE_STORAGE_KEY:}") String configuredKey) {
        this.directory = directory.toAbsolutePath().normalize();
        this.configuredKey = configuredKey;
    }

    /** 明文长度取自已登记的版本，和密文分开保存，恢复时必须同时匹配。 */
    public record Stored(
            UUID key, // 定位密文文件的随机编号，独立于业务文件编号和加密密钥
            byte[] nonce, // 本次 AES-GCM 加密生成的 12 字节随机值，解密须使用同一值
            byte[] digest, // 写入前明文的 SHA-256 摘要，读回后用于完整性比对
            long size // 原始明文字节数，不含密文附带的认证标签
    ) {}

    /** 已过访问校验但正文交付失败。错误码用于用户提示与审计，响应不包含磁盘路径。 */
    public static final class ReadFailure extends FileWorkflowException {
        /** 业务层阻止已确认损坏的版本交付，复用磁盘校验失败的统一异常。 */
        public static ReadFailure quarantined() { return new ReadFailure("FILE_INTEGRITY_FAILED"); }
        private ReadFailure(String code) { super(503, code); }
    }

    /**
     * 首次上传、换版与恢复共用相同的补偿时机。必须先进入事务，只有数据库明确回滚才删除新对象。
     * 遇到结果未知的提交不能直接删除可能已经被引用的正文。
     */
    public Stored writeInTransaction(byte[] body) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) throw new IllegalStateException("保存正文需要业务事务");
        Stored stored = write(body);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status == STATUS_ROLLED_BACK) delete(stored.key());
            }
        });
        return stored;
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

    /** 上传事务回滚时按存储编号清理已写入的密文。对象已不存在则无需处理，其他磁盘错误保留异常。 */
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

    /** 以相同的密钥、随机值和存储编号完成加解密。加密返回附带认证标签的字节，解密只有在认证通过后才交付明文。 */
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
        // 把存储编号作为附加认证数据。即使不同版本使用同一把密钥，调换密文和随机值也无法通过原编号的认证。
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
