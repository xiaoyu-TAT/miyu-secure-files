package com.miyu.backend.storage;

import jakarta.annotation.PreDestroy;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * 上传准入的本机 ClamAV 客户端。每个原件用一次独立 INSTREAM 会话，只发送字节。
 * 地址固定为回环。文件名、存储路径、账号和审计编号均不进入引擎，原始响应也不进入业务日志。
 */
@Component
@Profile("mysql")
public class ClamAvScanner {
    public enum Verdict { CLEAN, BLOCKED, UNAVAILABLE }

    private final InetSocketAddress endpoint;
    private final int timeoutMillis;
    // 限制同时占用的连接和内存。定时关闭覆盖被阻塞的写入，单独的读超时无法保护发送阶段。
    private final Semaphore slots = new Semaphore(8);
    private final ScheduledThreadPoolExecutor watchdog = new ScheduledThreadPoolExecutor(1,
            Thread.ofPlatform().name("miyu-scan-timeout").daemon().factory());

    public ClamAvScanner(@Value("${miyu.upload.clamav-port:3310}") int port,
                         @Value("${miyu.upload.scan-timeout-ms:10000}") int timeoutMillis) {
        if (port < 1 || port > 65535 || timeoutMillis < 100 || timeoutMillis > 30000) {
            throw new IllegalArgumentException("本机检测服务端口或超时配置不合法");
        }
        this.endpoint = new InetSocketAddress("127.0.0.1", port);
        this.timeoutMillis = timeoutMillis;
        watchdog.setRemoveOnCancelPolicy(true);
    }

    /** 释放 Spring 上下文的计时线程。已提交的连接关闭任务仍会执行。 */
    @PreDestroy
    public void close() {
        watchdog.shutdown();
    }

    /** 只有收到单条完整的安全回执才放行。断连、超时、限流和协议异常均交给上层阻止写入。 */
    public Verdict inspect(byte[] body) {
        if (!slots.tryAcquire()) return Verdict.UNAVAILABLE;
        long start = System.nanoTime();
        try (Socket socket = new Socket()) {
            var timer = watchdog.schedule(() -> {
                try {
                    socket.close();
                } catch (IOException ignored) {
                    // 连接已经终止。外层还会按总耗时验证返回值。
                }
            }, timeoutMillis, TimeUnit.MILLISECONDS);
            try {
                socket.connect(endpoint, Math.min(1500, timeoutMillis));
                socket.setSoTimeout(timeoutMillis);
                var output = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
                output.writeBytes("zINSTREAM\0");
                for (int offset = 0; offset < body.length;) {
                    int length = Math.min(65536, body.length - offset);
                    output.writeInt(length);
                    output.write(body, offset, length);
                    offset += length;
                }
                output.writeInt(0);
                output.flush();
                Verdict result = readReply(new BufferedInputStream(socket.getInputStream()));
                return System.nanoTime() - start < TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
                        ? result : Verdict.UNAVAILABLE;
            } finally {
                timer.cancel(false);
            }
        } catch (IOException | java.util.concurrent.RejectedExecutionException failure) {
            return Verdict.UNAVAILABLE;
        } finally {
            slots.release();
        }
    }

    /** z 命令用 NUL 收尾。限制回执长度，拒绝尾随数据、未知状态及超限错误，禁止按包含 OK 放行。 */
    private static Verdict readReply(BufferedInputStream input) throws IOException {
        byte[] reply = new byte[512];
        for (int i = 0; i < reply.length; i++) {
            int b = input.read();
            if (b == 0) {
                if (input.read() != -1) return Verdict.UNAVAILABLE;
                String line = new String(reply, 0, i, StandardCharsets.US_ASCII);
                if (line.equals("stream: OK")) return Verdict.CLEAN;
                if (line.startsWith("stream: ") && line.endsWith(" FOUND")) return Verdict.BLOCKED;
                return Verdict.UNAVAILABLE;
            }
            if (b < 32 || b > 126) return Verdict.UNAVAILABLE;
            reply[i] = (byte) b;
        }
        return Verdict.UNAVAILABLE;
    }
}
