# 在 IDE 单步读完第一个后端测试

第一次使用调试器，建议选一个不依赖账号、数据库和浏览器的例子。用四个字节即可复现“同一份文件有时可以上传，有时被拒绝”。目标是看懂程序停在哪一行、参数从哪来和谁判断了结果。

## 选择一个足够小的入口

打开 [UploadPolicyTests](../../backend/src/test/java/com/miyu/backend/storage/UploadPolicyTests.java) 的 `configuredByteBoundaryIsUsedWithoutLargeFiles`。如果使用 IntelliJ IDEA，先把 [backend/pom.xml](../../backend/pom.xml) 所在目录作为 Maven 项目导入，项目使用 JDK 21。在测试方法边上的运行入口选择调试。首次导入可能下载依赖，调试会编译测试并产生本机构建文件。

```java
byte[] content = "1234".getBytes(StandardCharsets.UTF_8);
rejected(new UploadPolicy(3, 8), "合成.txt", content, "FILE_TOO_LARGE");
UploadPolicy adjusted = new UploadPolicy(4, 9);
assertThat(adjusted.mediaType("合成.txt", content)).isEqualTo("text/plain");
```

第一行把四个数字字符转换为四个字节。第二行把单件上限设成三字节，预期抛出相应错误。第三行重新建立策略，单件上限提高到四字节。第四行要求同一批内容返回纯文本类型。两次构造传入的第二个数字是账号配额，这个方法并没有连接数据库核对累计用量。

## 在两个位置打断点

第一处放在测试的 `rejected` 调用行，第二处放在 [UploadPolicy.mediaType](../../backend/src/main/java/com/miyu/backend/storage/UploadPolicy.java#L58) 中比较 `body.length > maxFileBytes` 的一行。调试器暂停时，当前高亮的语句通常还没执行。

先查看变量窗口里的 `content.length`，再选择继续运行，让程序直接到达第二处断点。查看调用栈，从当前的 `mediaType` 向上找 `rejected` 与测试方法，便能知道哪个用例触发了这次检查。遇到框架调用可以先略过。

第一次观察到四大于三，下一步会抛出异常。测试辅助方法的 `isThrownBy` 专门验证这里抛出的异常，再通过 `satisfies` 核对业务码。继续运行，第二次停下时四等于四，程序就会继续检查文件格式。

若想比较单步进入与单步跳过，可以在第三行的构造方法各试一次。前者会带你看到策略怎样校验上限，后者执行完构造过程后留在测试方法里。

## 读断言，判断真正被证明的内容

最后两条断言还核对表单上限为 65,540 字节、账号配额配置为九字节。前者等于四加 65,536。后者只验证配置值，真实业务中的并发用量由 [FileWorkflowTests](../../backend/src/test/java/com/miyu/backend/service/FileWorkflowTests.java#L93) 另测。

练习时先写下两次断点的预计结果，再实际比较。若断点没有命中，先核对运行的是哪个测试方法、打开的是哪个项目目录以及断点是否已启用。此练习无需查看、复制任何真实请求数据。

> 自测：测试运行途中抛出 FILE_TOO_LARGE，是否说明测试失败？

> 答案：不一定。第一次调用明确预期该异常。只有异常缺失、类型或业务码不符合断言，或者后面的正常路径没有按预期执行，测试才会失败。
