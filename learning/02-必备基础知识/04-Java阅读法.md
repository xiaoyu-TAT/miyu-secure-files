# 先读方法签名，再读方法体

第一次打开长达数百行的类，可以先删掉脑海中所有实现细节，把方法当作一个带输入、输出和失败条件的动作。

## 小到能一口读完的例子
```java
public byte[] download(RequestContext call, UUID fileId) {
    return readContent(call, fileId, true).body();
}
```
来自 [FileServiceImpl](../../backend/src/main/java/com/miyu/backend/service/impl/FileServiceImpl.java#L155)。`public` 表示公开可见，`byte[]` 是字节数组，`RequestContext` 封装这次调用的上下文，`UUID` 是标识对象。`true` 在这里表示下载。`readContent` 返回一份包含正文和元数据的结果，`body()` 取出正文字节。控制器直接走 `readContent`，因为响应还需要名称和类型。按名称猜调用链很容易漏掉这个差别。

## 遇到这些写法怎么翻译
| 写法 | 可以怎样读 |
| --- | --- |
| class、对象 | 一组数据和行为的定义，以及一次具体实例 |
| interface、implements | 约定一组能力，由具体类型实现 |
| extends | 从父类型继承，例如业务异常基于运行时异常扩展 |
| record | 用紧凑方式声明一组相关数据，可通过同名访问器读取 |
| List<Grant> | 带泛型参数的集合，元素应是 Grant |
| Optional<Grant> | 结果可能为空，读取前需要分支处理 |
| g -> g.download() | 把每个元素交给一个小函数，取出其下载标记 |
| throw | 中断当前正常路径，交给能处理它的上层 |

## 练习一次
从 [FileAccessPolicy.checkRead](../../backend/src/main/java/com/miyu/backend/security/FileAccessPolicy.java#L65) 找到 `filter` 和 `findFirst`。把它读成「保留允许下载且仍有效的行，找其中一条」。再看 `activeView`。两个动作允许由不同来源满足，因此只翻第一行授权会得出错误结论。继续读 [FileWorkflowException](../../backend/src/main/java/com/miyu/backend/exception/FileWorkflowException.java)，划出状态码和业务码。

> 自测：为什么要将调用上下文和文件编号分别传入？

> 答案：前者回答谁在进行哪次操作，后者回答访问哪个对象。二者结合才能计算权限和关联审计。
