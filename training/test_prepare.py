"""只用合成输入验证公告筛选边界；样例从不进入外部的实验目录或正式语料。"""
from hashlib import sha256
from io import BytesIO
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

if __package__:
    from . import prepare
else:
    import prepare


def announcement(code='000000'):
    return (f'证券代码：{code} 合成示例股份有限公司关于展览开放的公告。'
            '本公司将举办面向公众的科普展览，展厅免费开放，场内有讲解、交流及演示。'
            '当日若遇降雨，室外活动移动到室内。特此公告。合成示例股份有限公司董事会。')


class PrepareTests(unittest.TestCase):
    def test_entire_document_or_nothing(self):
        """短正文保留尾部，超长或尾部触发排除的样本都不能变为短公告。"""
        raw = announcement()
        clean, _ = prepare.candidate('docfee', raw)
        self.assertTrue(clean.endswith('董事会。'))
        self.assertNotIn('000000', clean)
        for invalid in [raw + '联系人', raw + '电子邮箱', raw + '…',
                        raw + '外链 https://example.invalid/', '附页' * 620 + raw,
                        raw.replace('特此公告', ''), None]:
            self.assertIsNone(prepare.candidate('docfee', invalid))

    def test_bid_body_required_and_link_removed(self):
        head = '中标公告 发布时间：2026 [原文链接地址](https://example.invalid/)'
        self.assertIsNone(prepare.candidate('bid', head))
        text, _ = prepare.candidate('bid', head + '采购项目名称：公共活动室设备更新。'
                                   '供货包含展架、桌椅和照明，成交结果现已公示，交付后由使用单位验收。'
                                   '场地布置由中标单位统一安排。')
        self.assertNotIn('example.invalid', text)
        self.assertTrue(text.endswith('统一安排。'))

    def test_remove_issuer_and_template_duplicates_no_label(self):
        rows = [('docfee', announcement()), ('docfee', announcement() + '附页。'),
                ('docfee', announcement('000001'))]
        with patch.object(prepare, 'iter_texts', return_value=rows):
            selected, inventory, counts = prepare.select(None)
        self.assertEqual(counts['docfee'], 3)
        self.assertEqual(len(selected), 1)
        self.assertEqual(set(selected[0]), {'id', 'text', 'group', 'source'})
        self.assertEqual(inventory[0]['review'], 'PENDING')
        self.assertNotIn('text', inventory[0])

    def test_untrusted_download_not_published_or_reused(self):
        original = b'example'
        record = ('https://example.invalid', len(original), sha256(original).hexdigest())
        with TemporaryDirectory() as directory, patch.dict(prepare.FILES, {'test': record}, clear=True):
            root = Path(directory)
            for payload, scheme in [(b'changed', 'https'), (b'oversized', 'https'), (original, 'http')]:
                response = BytesIO(payload)
                response.url = scheme + '://example.invalid/'
                with patch.object(prepare.urllib.request, 'urlopen', return_value=response):
                    with self.assertRaises(ValueError):
                        prepare.obtain(root, download=True)
                self.assertEqual(list(root.iterdir()), [])
            (root / 'test').write_bytes(b'changed')
            with patch.object(prepare.urllib.request, 'urlopen') as request:
                with self.assertRaises(ValueError):
                    prepare.obtain(root, download=True)
                request.assert_not_called()
            self.assertEqual((root / 'test').read_bytes(), b'changed')

    def test_output_inside_repo_rejected_before_writes(self):
        with patch.object(Path, 'mkdir') as mkdir:
            with self.assertRaises(ValueError):
                prepare.run(Path(__file__).parent / 'forbidden')
            mkdir.assert_not_called()


if __name__ == '__main__':
    unittest.main()
