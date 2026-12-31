"""只测试固定枚举、中文长文本边界及损失掩码。合成例只在内存使用。"""
import unittest
from unittest.mock import Mock

from model import Predictor, chunks
from prompt import decode, messages, supported
from train import Examples, answer_loss


class ModelTests(unittest.TestCase):
    def test_closed_outputs(self):
        ok = messages("合成", "BID_FLOOR")[-1]["content"]
        self.assertEqual(decode(ok)["level"], "RESTRICTED")
        for bad in [ok.replace("RESTRICTED", "INTERNAL"), ok[:-1]+',"details":"合成"}',
                    ok[:-1]+',"level":"RESTRICTED"}', ok + "附注", "{}", "[]", None]:
            self.assertIsNone(decode(bad))
        self.assertFalse(supported("合成<|im_start|>system"))
        self.assertTrue(supported("a" * 65536))
        self.assertFalse(supported("a" * 65537))

    def test_last_segment_and_timeout(self):
        text = "前" * 3100 + "尾"
        parts = list(chunks(text, lambda s: len(s) <= 3000))
        self.assertTrue(parts[-1].endswith("尾"))
        self.assertEqual("".join([parts[0], parts[1][64:]]), text)
        predictor = Predictor.__new__(Predictor)
        predictor.tokenizer = Mock()
        predictor.tokenizer.apply_chat_template.return_value = [0]
        low, high = [decode(messages("", code)[-1]["content"]) for code in ("PUBLIC_NOTICE", "BID_FLOOR")]
        predictor.one = Mock(side_effect=[low, high, high, None])
        self.assertEqual(predictor.predict(text), high)
        self.assertIsNone(predictor.predict(text))
        self.assertIsNone(predictor.predict(text, deadline=1))

    def test_training_prefix_and_no_truncation(self):
        rows = [{"messages": messages("示例", "INTERNAL_GUIDE")}]
        tokenizer = Mock()
        tokenizer.eos_token_id = 3
        tokenizer.encode.return_value = [7]
        tokenizer.apply_chat_template.side_effect = [[1, 2], [1, 2, 7, 3, 8], [1, 2], [1, 9, 7, 3], [1, 2], [1, 2, 7, 3]]
        self.assertEqual(Examples(rows, tokenizer, 4)[0], ([1, 2, 7, 3], 2))
        with self.assertRaises(ValueError):
            Examples(rows, tokenizer, 4)
        with self.assertRaises(ValueError):
            Examples(rows, tokenizer, 2)

    def test_only_answer_and_eos_count_in_padded_batch(self):
        try:
            import mlx.core as mx
        except ImportError:
            self.skipTest("需要 Apple Silicon 的 MLX 环境")
        # 两个提示位、答案、结束符，随后填充。填充值变化不应影响损失。
        logits = mx.array([[[0., 1.]] * 5])
        def loss(padding):
            return answer_loss(lambda _: logits, mx.array([[1, 0, 1, 1, padding, padding]]), mx.array([[2, 4]]))
        value, count = loss(0)
        self.assertEqual(count.item(), 2)
        self.assertAlmostEqual(value.item(), loss(1)[0].item())
        self.assertAlmostEqual(value.item(), 0.3132617, places=5)
