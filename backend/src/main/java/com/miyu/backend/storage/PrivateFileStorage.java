package com.miyu.backend.storage;

import com.miyu.backend.exception.FileWorkflowException;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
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

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 文件服务和分享服务共用的私有文件存储。调用方先鉴权，存储层不提供静态路径或 URL。
 * 从 writeInTransaction 和 writeWithReceipt 看加密与回滚补偿，再看 read 如何按该版的登记来源取得密文、验证并还原正文。
 * 私有目录和 MinIO 只处理以内部 UUID 命名的密文。切换下一笔写入的配置不改变旧版本。
 */
@Component
@Profile("mysql")
public class PrivateFileStorage {

    // 私有密文存放目录，路径在构造时转为绝对路径并规范化。
    private final Path directory;
    // 由运行环境提供的密钥配置，仅供加解密使用，不随版本元数据写入数据库。
    private final String configuredKey;
    private final SecureRandom random = new SecureRandom();
    // 未显式开启时不初始化客户端，也不探测任何端点。MINIO 旧版本此时必须报不可读。
    private final MinioCiphertextStore minio;

    @Autowired
    PrivateFileStorage(@Value("${miyu.storage.directory}") Path directory,
                       @Value("${MIYU_FILE_STORAGE_KEY:}") String configuredKey,
                       @Value("${miyu.storage.provider:local}") String provider,
                       @Value("${miyu.storage.minio.endpoint:}") String endpoint,
                       @Value("${miyu.storage.minio.bucket:}") String bucket,
                       @Value("${miyu.storage.minio.access-key:}") String accessKey,
                       @Value("${miyu.storage.minio.secret-key:}") String secretKey) {
        this.directory = directory.toAbsolutePath().normalize();
        this.configuredKey = configuredKey;
        minio = switch (provider) {
            case "local" -> null;
            case "minio" -> new MinioCiphertextStore(endpoint, bucket, accessKey, secretKey);
            default -> throw new IllegalArgumentException("私有存储配置只允许 local 或 minio");
        };
    }

    /** 用于原有私有目录的独立加密与格式测试。 */
    PrivateFileStorage(Path directory, String configuredKey) {
        this(directory, configuredKey, "local", "", "", "", "");
    }

    @PreDestroy
    void close() {
        if (minio != null) minio.close();
    }

    /** 数据库仅记录来源类别，不保存连接参数、物理路径或桶凭据。 */
    public enum Backend { LOCAL, MINIO }

    /**
     * 返回本进程是否配置了指定来源。只供后台队列决定本轮是否能开始读取，不探测服务，
     * 也不判断权限或原件是否存在。启用桶以后仍可读取旧版本地密文；配置过但服务中断时，
     * 必须由原读取链报告故障并按正常规则处置。用户直接取件也不能凭此跳过完整性检查。
     */
    public boolean configured(Backend backend) {
        return backend==Backend.LOCAL || (backend==Backend.MINIO && minio!=null);
    }

    /** 明文长度取自已登记的版本，和密文分开保存，恢复时必须同时匹配。 */
    public record Stored(
            UUID key, // 定位密文文件的随机编号，独立于业务文件编号和加密密钥
            byte[] nonce, // 本次 AES-GCM 加密生成的 12 字节随机值，解密须使用同一值
            byte[] digest, // 写入前明文的 SHA-256 摘要，读回后用于完整性比对
            long size, // 原始明文字节数，不含密文附带的认证标签
            Backend backend // 本次成功写入的实际来源，同一业务文件的不同版可能各不相同
    ) {
        public Stored(UUID key, byte[] nonce, byte[] digest, long size) {
            this(key, nonce, digest, size, Backend.LOCAL);
        }
    }

    /** 尚未登记版本。调用方在原操作下记失败审计，不附 SDK 或本机路径等故障细节。 */
    public static final class WriteFailure extends FileWorkflowException {
        WriteFailure() { super(503, "FILE_STORAGE_UNAVAILABLE"); }
    }

    /** 已过访问校验但正文交付失败。错误码用于用户提示与审计，响应不包含磁盘路径。 */
    public static final class ReadFailure extends FileWorkflowException {
        /** 业务层阻止已确认损坏的版本交付，复用磁盘校验失败的统一异常。 */
        public static ReadFailure quarantined() { return new ReadFailure("FILE_INTEGRITY_FAILED"); }
        ReadFailure(String code) { super(503, code); }
    }

    /** 桶对象版本号只供本次回滚精确定位，不进入业务表，也不作为文件的业务版本号。 */
    private record WriteReceipt(Stored stored, String objectVersion) {}

    /**
     * 首次上传、换版与恢复共用相同的补偿时机。必须先进入事务，只有数据库明确回滚才删除新对象。
     * 遇到结果未知的提交不能直接删除可能已经被引用的正文。
     */
    public Stored writeInTransaction(byte[] body) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) throw new IllegalStateException("保存正文需要业务事务");
        var receipt = writeWithReceipt(body);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status == STATUS_ROLLED_BACK) deleteRolledBack(receipt);
            }
        });
        return receipt.stored();
    }

    /** 供独立存储检验使用。业务写入走 writeInTransaction，在事务结束前保留补偿依据。 */
    public Stored write(byte[] body) {
        return writeWithReceipt(body).stored();
    }

    /** 只保留当前写回执，不能在回滚时临时查询“最新”版本，期间同键可能已有其他写入。 */
    private WriteReceipt writeWithReceipt(byte[] body) {
        UUID key = UUID.randomUUID();
        byte[] nonce = new byte[12];
        random.nextBytes(nonce);
        byte[] encrypted;
        try {
            encrypted = crypt(Cipher.ENCRYPT_MODE, key, nonce, body);
        } catch (GeneralSecurityException error) {
            throw new WriteFailure();
        }

        // 先完成全部本地计算，再交付密文。数据库后续只登记已经收到成功回执的对象。
        var stored = new Stored(key, nonce, sha256(body), body.length, minio == null ? Backend.LOCAL : Backend.MINIO);
        if (minio != null) return new WriteReceipt(stored, minio.put(key, encrypted));
        writeLocal(key, encrypted);
        return new WriteReceipt(stored, null);
    }

    private void writeLocal(UUID key, byte[] encrypted) {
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
        } catch (IOException | SecurityException failure) {
            throw new WriteFailure();
        }
    }

    /**
     * 每次任务独立持有的读回证据。只有存储层能写入，比较失败亦不会把正文返回给调用者。
     * 摘要不附在异常上，避免普通下载失败时经异常处理或日志带出。
     */
    public static final class Measurement {
        private byte[] actual;
        public byte[] actualSha256() { return actual == null ? null : actual.clone(); }
    }

    /** 普通交付和复检共用长度、GCM 认证和摘要检查，任一失败均不交付正文。 */
    public byte[] read(Stored metadata) {
        return read(metadata, null);
    }

    /** 复检只留存实际参与比较的摘要。长度异常、认证失败或原件不可读时没有可信明文。 */
    public byte[] read(Stored metadata, Measurement measurement) {
        if (measurement != null) measurement.actual = null;
        try {
            // 登记明文长度、16 字节认证标签和一个超长探测字节都须能用 int 表达。
            // 当前上传限额可以调低，读取旧版本时仅用该版已核定的大小约束实际读取量。
            if (metadata.size() < 0 || metadata.size() > Integer.MAX_VALUE - 17L
                    || metadata.nonce() == null || metadata.nonce().length != 12) {
                throw new ReadFailure("FILE_INTEGRITY_FAILED");
            }
            int length = (int) metadata.size() + 16;
            byte[] encrypted = switch (metadata.backend()) {
                case LOCAL -> readLocal(metadata.key(), length);
                case MINIO -> {
                    if (minio == null) throw new ReadFailure("FILE_CONTENT_UNREADABLE");
                    yield minio.get(metadata.key(), length);
                }
            };
            if (encrypted.length != length) throw new ReadFailure("FILE_INTEGRITY_FAILED");
            byte[] plaintext = crypt(Cipher.DECRYPT_MODE, metadata.key(), metadata.nonce(), encrypted);
            byte[] digest = sha256(plaintext);
            if (measurement != null) measurement.actual = digest;
            if (!MessageDigest.isEqual(digest, metadata.digest())) throw new ReadFailure("FILE_INTEGRITY_FAILED");
            return plaintext;
        } catch (NoSuchFileException absent) {
            throw new ReadFailure("FILE_CONTENT_MISSING");
        } catch (AEADBadTagException invalid) {
            throw new ReadFailure("FILE_INTEGRITY_FAILED");
        } catch (IOException | GeneralSecurityException | SecurityException unavailable) {
            throw new ReadFailure("FILE_CONTENT_UNREADABLE");
        }
    }

    /** 防止检查与读取间文件被替换成超长对象。目录等非普通文件仍按读取故障处理。 */
    private byte[] readLocal(UUID key, int length) throws IOException {
        Path object = resolve(key);
        if (Files.isRegularFile(object) && Files.size(object) != length) throw new ReadFailure("FILE_INTEGRITY_FAILED");
        try (var input = Files.newInputStream(object)) {
            return input.readNBytes(length + 1);
        }
    }

    /** 仅回滚回调可删除本次新对象。清理失败保留脱敏异常，不泄露底层路径和凭据。 */
    private void deleteRolledBack(WriteReceipt receipt) {
        Stored stored = receipt.stored();
        if (stored.backend() == Backend.MINIO) {
            minio.remove(stored.key(), receipt.objectVersion());
            return;
        }
        try {
            Files.deleteIfExists(resolve(stored.key()));
        } catch (IOException | SecurityException failure) {
            throw new IllegalStateException("私有目录中本次回滚的密文未能清理");
        }
    }

    /**
     * 只供获批清理任务调用。先确认精确对象存在再落库启动记录，结束时再次确认对象已不在。
     * 没有启用该版对应的存储、桶不可达或目录不存在均为故障，不能把另一位置的查无结果当作已删除。
     */
    public boolean hasCiphertext(Backend backend, UUID key) {
        return switch (backend) {
            case LOCAL -> localObject(key,false);
            case MINIO -> requiredMinio().hasObject(key);
        };
    }

    /** 调用方已提交该对象开始清理的记录。进程中断后重试允许对象已不在，仍须核实同一存储。 */
    public void eraseCiphertext(Backend backend, UUID key) {
        switch (backend) {
            case LOCAL -> localObject(key,true);
            case MINIO -> requiredMinio().eraseVersions(key);
        }
        if (hasCiphertext(backend,key)) throw new IllegalStateException("未确认原件已清理");
    }

    private MinioCiphertextStore requiredMinio() {
        if (minio == null) throw new IllegalStateException("原件所在的私有桶未启用");
        return minio;
    }

    /**
     * 只按私有目录下的精确 UUID 操作。以打开的目录句柄为锚，拒绝跟随被替换的目录或对象链接。
     * macOS 默认文件系统不提供相对句柄时，固定真实父目录并前后核对私有目录标识。
     */
    private boolean localObject(UUID key, boolean erase) {
        Path name = Path.of(key.toString());
        if (directory.getParent() == null) throw new IllegalStateException("未配置独立私有目录");
        try (var parent = Files.newDirectoryStream(directory.getParent())) {
            if (!(parent instanceof SecureDirectoryStream<Path> handle)) {
                return checkedLocalObject(name,erase);
            }
            try (var folder = handle.newDirectoryStream(directory.getFileName(),LinkOption.NOFOLLOW_LINKS)) {
                try {
                    var attrs = folder.getFileAttributeView(name,BasicFileAttributeView.class,
                            LinkOption.NOFOLLOW_LINKS).readAttributes();
                    if (!attrs.isRegularFile()) throw new IllegalStateException("该对象不是受管原件");
                    if (erase) folder.deleteFile(name);
                    return !erase;
                } catch (NoSuchFileException absent) {
                    // 只有成功打开目标目录之后才能把指定对象不存在作为核对结果。
                    return false;
                }
            }
        } catch (IOException | SecurityException unavailable) {
            throw new IllegalStateException("无法核对私有目录中的原件");
        }
    }

    /**
     * 仅限只有应用能写入的受控私有目录。macOS 的 /var 等父路径本身可能是系统链接，
     * 故先固定父目录真实路径，再对私有目录与目标逐项禁用链接跟随。不能确认目录身份时保持失败。
     */
    private boolean checkedLocalObject(Path name, boolean erase) throws IOException {
        Path root = directory.getParent().toRealPath().resolve(directory.getFileName());
        Object identity = directoryIdentity(root);
        Path object = root.resolve(name);
        try {
            var entry = Files.readAttributes(object,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
            if (!entry.isRegularFile() || !identity.equals(directoryIdentity(root))) {
                throw new IllegalStateException("未确认受管原件");
            }
            if (erase) Files.delete(object);
        } catch (NoSuchFileException absent) {
            if (!identity.equals(directoryIdentity(root))) throw new IllegalStateException("原件目录已变化");
            return false;
        }
        if (!identity.equals(directoryIdentity(root))) throw new IllegalStateException("原件目录已变化");
        return !erase;
    }

    private static Object directoryIdentity(Path root) throws IOException {
        var attrs = Files.readAttributes(root,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
        if (!attrs.isDirectory() || attrs.fileKey() == null) throw new IllegalStateException("原件目录不可确认");
        return attrs.fileKey();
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
