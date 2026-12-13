# PDF 预览为什么返回 PNG

同一份 PDF 可以下载原件，也可以只看第二页。浏览器收到的两份响应，文件类型、内容、权限和页码信息都可能不同。跟着页面编号走一遍，就能看清服务端做了哪些转换。

## 页码从一开始，数组从零开始

在 [PdfPreview.render](../../backend/src/main/java/com/miyu/backend/storage/PdfPreview.java#L28) 中，`Loader.loadPDF(body)` 打开文档，`getNumberOfPages()` 得到总页数。接口接收的页码从 1 开始，超出范围先抛出 `400 INVALID_INPUT`。随后取页面边界时执行下面这行。

```java
var bounds = document.getPage(page - 1).getCropBox();
```

`page - 1` 把对外的页码转成内部页索引，`getCropBox` 取得页面的裁剪区域。若宽高不为正数或长边不是有限值，服务返回 `415 PREVIEW_UNSUPPORTED`，不会继续计算缩放。

## 为什么大页面会缩小

```java
float scale = Math.min(1.5f, MAX_RENDER_EDGE / longest);
var renderer = new PDFRenderer(document);
renderer.setSubsamplingAllowed(true);
```

这里的目标长边是 1,600。假设裁剪区域长边为 800，比例在 1.5 和 2 之间取小值，预计长边约 1,200。若长边为 3,200，则采用 0.5。渲染器允许对图像做降采样，再按所选页生成 RGB 图并编码为 PNG。

`try` 括号里创建的文档和输出流会在作用域结束时关闭。一次预览只生成当前页的图像，但上游仍然需要读回并解密完整文件。逐页渲染减少一次性输出的图像量，不能由此推断整条路径只读了磁盘上的一页数据。

## 对比三条交付路径

[FileServiceImpl.readContent](../../backend/src/main/java/com/miyu/backend/service/impl/FileServiceImpl.java#L170) 在直接预览 PDF 时返回 PNG，同时传递当前页和总页数。[控制器](../../backend/src/main/java/com/miyu/backend/controller/FileController.java#L122) 把它们放入 `X-Preview-Page` 与 `X-Preview-Pages`。直接预览可展示的图片或文本时，当前实现按原媒体类型返回字节，仅接受第一页。

[SharedPreview.render](../../backend/src/main/java/com/miyu/backend/storage/SharedPreview.java#L42) 对分享预览统一重新绘制。PDF 复用前面的渲染流程，文本按每行最多 55 个码点、每页 28 行排版，图片按尺寸采样。新画布留出边缘，启用水印时在底部绘制标记。下载原件则不会经过这段预览绘制。

阅读 `SharedPreview.text` 时，再问一句，为什么用 `codePointAt` 加 `charCount` 逐个移动？部分字符由两个 UTF-16 代码单元表示，按码点推进可以避免在换行时把它们切开。排版使用码点数量，不能把它直接当作屏幕上的像素宽度。

## 动手推算响应

准备纸上案例，一份三页 PDF、一份 TXT 和一份仅附件的 DOCX。假设身份与相应动作均已获准，分别填写直接预览第二页、分享预览第一页和下载原件时的预期结果。注意纯文本分享可以分页，普通文本预览的规则不同。

> 自测：只给 PDF 预览权后，为什么用户能看见第二页，却没有收到原始 PDF 文件？

> 答案：业务层通过查看授权后只渲染所选页并返回 PNG。下载原件使用另一条动作判断，预览结果也不会包含完整的原始 PDF 结构。
