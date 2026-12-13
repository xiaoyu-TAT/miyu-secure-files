# 为什么 Office 和 ZIP 走同一个入口

把一份普通压缩包改成文档后缀，服务端怎样知道它缺什么？现代 Office 文档使用包结构保存内容。密屿先识别包，再依据声明、关系和主文档判断实际类型。

## 第一步，识别结果要和后缀一致

[ArchiveUploadFormat](../../backend/src/main/java/com/miyu/backend/storage/ArchiveUploadFormat.java#L63) 是一个枚举，为 ZIP、DOCX、XLSX、PPTX 分别保存媒体类型和需要核对的文档特征。先看对外的入口。

```java
ArchiveUploadFormat detected = identify(body);
if (!detected.name().equals(extension.toUpperCase(Locale.ROOT))) throw invalid();
return detected.mediaType;
```

第一行依据文件字节识别类型。第二行把扩展名统一成大写，与识别结果比较。第三行只在匹配后返回媒体类型。内部解析异常再由 [UploadPolicy.mediaType](../../backend/src/main/java/com/miyu/backend/storage/UploadPolicy.java#L58) 转成统一的文件类型错误，这样前端只需处理稳定的业务码。

## 第二步，在有限范围内读取目录

`inspectDirectory` 检查包目录，当前代码设置了 4,096 个条目和 4 MiB 目录上限。`identify` 遍历条目时，先检查是否加密、数据区间是否越界、是否存在同名条目。构建条目表以后，还会核对数量。

这里特别值得读的是 `entries.putIfAbsent(entry.getName(), entry) != null`。新的名称插入时没有旧值，遇到已存在名称就能检测到重复。目录中同一路径出现两次时，选择任一版本都可能使后续识别产生歧义，因此实现拒绝这种输入。

## 第三步，判断是不是支持的办公文档

找到 `[Content_Types].xml` 和 `_rels/.rels`。前者说明各部分的内容类型，后者帮助定位主文档。缺少其中一项的包会按普通 ZIP 路径处理，若用户选的后缀是 DOCX，外层比较仍然会失败。

识别为 Office 包时，代码核对主部件位置、内容类型和 XML 根元素，并检查宏相关部件。元数据读取上限为 256 KiB，主部件只读取最多 16 KiB 的开头来识别根标签。这里的目标是格式核对。普通压缩条目的完整内容没有逐件展开检查，因此不能据此声称附件已通过恶意软件检测。

可以拿三类主部件的根元素做一张记忆卡。文档对应 `document`，表格对应 `workbook`，演示文稿对应 `presentation`。这些只是判断条件之一，阅读时还要一并核对命名空间和部件声明。

## 跟测试走一遍

打开 [ArchiveUploadFormatTests](../../backend/src/test/java/com/miyu/backend/storage/ArchiveUploadFormatTests.java)，找出三个 Office 类型和普通 ZIP 的正常用例。再读后缀不匹配及超长的用例，分别记录谁先拒绝。最后回到 `UploadPolicy.canPreview`，确认四种类型都属于仅附件格式。即使成功保存，也不会通过在线预览路径返回。

> 自测：一个结构有效的 ZIP 仅仅改名为 XLSX，为什么仍可能上传失败？

> 答案：系统先按字节识别包，再与扩展名比对。普通 ZIP 缺少匹配的工作簿声明、主部件及根元素，识别结果不能满足 XLSX 的要求。
