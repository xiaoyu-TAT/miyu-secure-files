package com.miyu.backend.search;

import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * 只允许调用者提供已脱敏文本，不接受文件路径、业务客户标识或自由填写的端点。
 * 每次真正外发前执行授权回调。单元和隔离服务联调可注入无网络实现。
 */
public interface ModelTransport {
    boolean enabled();
    List<float[]> embed(List<String> masked, BooleanSupplier authorized);
    List<Integer> select(String maskedQuestion, List<String> evidence, BooleanSupplier authorized);

    /** 服务异常仅携带固定提示，调用方按本地方案处理，不能回显模型的原始失败正文。 */
    final class Unavailable extends RuntimeException {
        public Unavailable() { super("本次未取得可用的辅助结果"); }
    }
}
