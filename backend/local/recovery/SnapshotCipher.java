import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * 供 drill.py 在私有管道中调用。输入前 32 字节为本轮独立的 SQL 密钥，后接合成 SQL 或密文。
 * 密文格式为 12 字节随机 nonce、加密内容和 16 字节认证标签。认证失败退出码为 3，无明文输出。
 * 单次读入仅适用于演练小样本，不能用此工具直接处理日常库。
 */
final class SnapshotCipher {
    /** seal 写出随机数及加密后的快照，open 从输入取回随机数并先验证完整性。输入不全立即停止。 */
    public static void main(String[] args) throws Exception {
        boolean encrypt = switch (args[0]) {
            case "seal" -> true;
            case "open" -> false;
            default -> throw new IllegalArgumentException("未知的演练操作");
        };
        byte[] key = System.in.readNBytes(32);
        byte[] nonce = encrypt ? new byte[12] : System.in.readNBytes(12);
        if (key.length != 32 || nonce.length != 12) throw new IOException("演练输入不完整");
        if (encrypt) new SecureRandom().nextBytes(nonce);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(encrypt ? Cipher.ENCRYPT_MODE : Cipher.DECRYPT_MODE,
                new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
        cipher.updateAAD("miyu-recovery/sql/v1".getBytes(StandardCharsets.US_ASCII));
        try {
            // 先完整验证认证标签，再向恢复管道发送任何 SQL，避免损坏快照被部分导入。
            byte[] result = cipher.doFinal(System.in.readAllBytes());
            if (encrypt) System.out.write(nonce);
            System.out.write(result);
            System.out.flush();
        } catch (AEADBadTagException invalid) {
            System.exit(3);
        }
    }
}
