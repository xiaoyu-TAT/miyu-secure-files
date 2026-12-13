package com.miyu.backend.ai.knowledge;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 跨包的文件权限测试使用此合成问答器。在生成中途暂停以便并发撤权，无需公开生产代码的内部类型。 */
public final class KnowledgeAnswerFixture {
    private KnowledgeAnswerFixture() {}

    /** 进入生成阶段时通知测试线程。等待撤权完成后，再选择合成答复或本机摘取分支。 */
    public static KnowledgeWorkflow pausing(KnowledgeAccess knowledgeAccess, boolean generated,
                                             CountDownLatch enteredAnswer, CountDownLatch resumeAnswer) {
        var extractor = new LocalKnowledgeAnswer();
        var generator = mock(DeepSeekKnowledgeGenerator.class);
        when(generator.generate(any(), any())).thenAnswer(invocation -> {
            // 先确认已取得答题依据，再让另一线程撤权。恢复后两个分支都必须重新核对发布资格。
            enteredAnswer.countDown();
            if (!resumeAnswer.await(10, TimeUnit.SECONDS)) throw new AssertionError("未收到继续答复信号");
            return generated ? new DeepSeekKnowledgeGenerator.Result(DeepSeekKnowledgeGenerator.State.LOOPBACK_STUB,
                    List.of("合成生成结果")) : DeepSeekKnowledgeGenerator.withoutAnswer(DeepSeekKnowledgeGenerator.State.DISABLED);
        });
        return new KnowledgeWorkflow(knowledgeAccess, extractor,
                new KnowledgeRetrieval(extractor, mock(AppleKnowledgeEmbedding.class)), generator);
    }
}
