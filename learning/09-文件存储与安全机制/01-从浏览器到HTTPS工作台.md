# HTTPS 工作台中的三道检查

在浏览器打开一个文件页面，页面能加载，正文却可能被拒绝。先沿页面请求、接口请求、正文响应这三段走一遍，区分传输保护、会话认证和资源授权。

## 浏览器连到哪里

[HTTPS 配置](../../backend/src/main/resources/application-https.yml) 声明了工作台默认端口和允许使用的 TLS 协议版本。

```yaml
enabled-protocols: [TLSv1.3, TLSv1.2]
```

这里列出可用协议。最终连接使用哪一种，需要看实际握手证据。可信 HTTPS 连接帮助浏览器确认服务身份，并保护传输途中的信息。文件能不能被这位员工查看，仍由业务层判断。有关这两类责任的区别，可对照 [OWASP 的 TLS 指南](https://cheatsheetseries.owasp.org/cheatsheets/Transport_Layer_Security_Cheat_Sheet.html)。

[WorkspaceEntry.index](../../backend/src/main/java/com/miyu/backend/controller/WorkspaceEntry.java) 把已知工作台路径指向构建后的 `index.html`，前端静态资源另由 `/assets/**` 提供。直接刷新文件详情页时，第一份响应可能只是应用入口。后续请求 `/api/v1` 下的数据时才会执行对应的业务校验。私有正文目录没有通过该静态映射公开。

## 哪些请求需要来源，哪些需要身份

[LocalWebConfiguration.addInterceptors](../../backend/src/main/java/com/miyu/backend/config/LocalWebConfiguration.java#L62) 注册拦截器。进入业务接口后，下面的条件先检查传输和主机名。

```java
if (!request.isSecure() || !LOOPBACK_HOSTS.contains(request.getServerName())) {
    throw new FileWorkflowException(403, "FORBIDDEN");
}
```

两个条件只要一个失败就中止。主机允许列表是 `localhost` 与 `127.0.0.1`。随后，验证码、刷新与退出要求请求的 `Origin` 匹配当前协议、主机和端口。登录分支允许缺省来源头，提供时必须一致。其余业务接口读取访问令牌，放入本次请求的身份属性，分享接口也需要身份。

[SessionController.cookie](../../backend/src/main/java/com/miyu/backend/controller/SessionController.java) 给刷新凭据设置 `HttpOnly`、`Secure`、`SameSite=Lax` 和认证路径。浏览器脚本通常无法直接读取这样的 Cookie，浏览器仍可在匹配条件下随请求发送。具体语义可查 [MDN 的 Set-Cookie 说明](https://developer.mozilla.org/zh-CN/docs/Web/HTTP/Reference/Headers/Set-Cookie)。

试在纸上把同一网站的端口从 8443 改成另一个数字，其他字段保持不变。主机名仍可能通过允许列表，但要求来源完全匹配的请求会因为端口不同无法通过。这也是定位同源错误时要把端口一起核对的原因。

## 返回以后还要看什么

拦截器给工作台设置内容安全策略，限制脚本、表单、框架嵌入等行为。API 响应还要求 `private, no-store`。文件交付方法再次收紧内容安全策略，并决定按附件还是内联方式展示。已经成功交付给用户的文件不会因后续撤权自动从客户端消失。

用 [SecurityTransportDrill](../../backend/src/test/java/com/miyu/backend/security/SecurityTransportDrill.java) 与 [ContentSecurityTests](../../backend/src/test/java/com/miyu/backend/security/ContentSecurityTests.java) 做对照。分别找出哪一份会观察实际连接，哪一份关注业务响应和审计。两个测试的证据范围不同。

> 自测：浏览器地址栏显示 HTTPS 且文件详情页面返回 200，能否证明员工已获正文访问权？

> 答案：不能。页面入口、数据接口与正文请求分别处理，只有正文请求通过当前会话与文件授权检查，服务器才会交付相应内容。
