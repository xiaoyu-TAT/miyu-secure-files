package com.miyu.backend.search;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.*;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * 向量仍可能反映企业内容。磁盘只保存加密的数值矩阵，不保存可逆的明文片段或提问。
 * 通过固定用途标签从本机随机存储主密钥派生独立子密钥。按批次、模型和版本认证内容，
 * 避免恢复后把另一份文件的向量错配到当前原件。密钥错误或矩阵异常只回退全文查询。
 */
@Component
@Profile("mysql")
final class VectorArchive {
    private static final int ROW=CloudProviders.DIMENSIONS*Float.BYTES;
    private static final int MAX_PARTS=64;
    private static final SecureRandom RANDOM=new SecureRandom();
    private final String storageKey;

    VectorArchive(@Value("${MIYU_FILE_STORAGE_KEY:}") String storageKey) { this.storageKey=storageKey; }

    byte[] seal(UUID version,UUID generation,List<float[]> rows) {
        if (rows.isEmpty() || rows.size()>MAX_PARTS) throw new ModelTransport.Unavailable();
        byte[] nonce=new byte[12];
        RANDOM.nextBytes(nonce);
        var plain=ByteBuffer.allocate(rows.size()*ROW);
        try {
            for (var vector:rows) {
                if (vector.length!=CloudProviders.DIMENSIONS) throw new ModelTransport.Unavailable();
                for (float value:vector) {
                    if (!Float.isFinite(value)) throw new ModelTransport.Unavailable();
                    plain.putFloat(value);
                }
            }
            byte[] data=crypt(Cipher.ENCRYPT_MODE,version,generation,nonce,plain.array());
            return ByteBuffer.allocate(12+data.length).put(nonce).put(data).array();
        } finally {
            Arrays.fill(plain.array(),(byte)0);
        }
    }

    List<float[]> open(UUID version,UUID generation,int count,byte[] data) {
        if (count<=0 || count>MAX_PARTS || data==null || data.length!=count*ROW+28) throw new ModelTransport.Unavailable();
        byte[] plain=crypt(Cipher.DECRYPT_MODE,version,generation,Arrays.copyOf(data,12),
                Arrays.copyOfRange(data,12,data.length));
        var values=ByteBuffer.wrap(plain).asFloatBuffer();
        List<float[]> result=new ArrayList<>();
        for (int n=0;n<count;n++) {
            var row=new float[CloudProviders.DIMENSIONS];
            values.get(row);
            result.add(row);
        }
        Arrays.fill(plain,(byte)0);
        return result;
    }

    private byte[] crypt(int mode,UUID version,UUID generation,byte[] nonce,byte[] body) {
        byte[] key=null,local=null;
        try {
            key=Base64.getDecoder().decode(storageKey);
            if (key.length!=32) throw new ModelTransport.Unavailable();
            Mac mac=Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key,"HmacSHA256"));
            local=mac.doFinal("miyu/enterprise/vectors/1".getBytes(StandardCharsets.US_ASCII));
            Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(mode,new SecretKeySpec(local,"AES"),new GCMParameterSpec(128,nonce));
            cipher.updateAAD((version+"|"+generation+"|"+EnterpriseModels.POLICY).getBytes(StandardCharsets.US_ASCII));
            return cipher.doFinal(body);
        } catch (GeneralSecurityException | IllegalArgumentException invalid) {
            throw new ModelTransport.Unavailable();
        } finally {
            // 仅清理当前调用拥有的可变副本。JCA 和运行时是否另有副本由其各自管理。
            if (key!=null) Arrays.fill(key,(byte)0);
            if (local!=null) Arrays.fill(local,(byte)0);
        }
    }
}
