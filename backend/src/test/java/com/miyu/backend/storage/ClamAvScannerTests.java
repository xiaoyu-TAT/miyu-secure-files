package com.miyu.backend.storage;

import java.io.DataInputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static com.miyu.backend.storage.ClamAvScanner.Verdict.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

/** 独立回环夹具只验证客户端的协议与故障处置。真实病毒库的执行结果另行登记。 */
class ClamAvScannerTests {
    private static final byte[] INPUT = "合".repeat(22000).getBytes(StandardCharsets.UTF_8);

    private ClamAvScanner.Verdict reply(String message, boolean delay) throws Exception {
        try (var server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
             var worker = Executors.newVirtualThreadPerTaskExecutor()) {
            server.setSoTimeout(3000);
            var reading = worker.submit(() -> {
                try (var client = server.accept()) {
                    client.setSoTimeout(3000);
                    var input = new DataInputStream(client.getInputStream());
                    assertThat(input.readNBytes(10)).isEqualTo("zINSTREAM\0".getBytes(StandardCharsets.US_ASCII));
                    var bytes = new java.io.ByteArrayOutputStream();
                    for (int n; (n = input.readInt()) != 0;) {
                        assertThat(n).isBetween(1, 65536);
                        bytes.write(input.readNBytes(n));
                    }
                    assertThat(bytes.toByteArray()).isEqualTo(INPUT);
                    if (delay) Thread.sleep(600);
                    else client.getOutputStream().write(message.getBytes(StandardCharsets.US_ASCII));
                }
                return true;
            });
            var scanner = new ClamAvScanner(server.getLocalPort(), delay ? 300 : 2000);
            try {
                var result = scanner.inspect(INPUT);
                assertThat(reading.get(4, TimeUnit.SECONDS)).isTrue();
                return result;
            } finally {
                scanner.close();
            }
        }
    }

    @Test void cleanRequiresExactReply() throws Exception {
        assertThat(reply("stream: OK\0", false)).isEqualTo(CLEAN);
    }

    @Test void policyHitIsBlocked() throws Exception {
        assertThat(reply("stream: Synthetic.Marker FOUND\0", false)).isEqualTo(BLOCKED);
    }

    @ParameterizedTest
    @ValueSource(strings={"", "stream: OK", "stream: OK\0extra", "stream: OK ERROR\0", "INSTREAM size limit exceeded. ERROR\0"})
    void badFramesAreNeverClean(String frame) throws Exception {
        assertThat(reply(frame, false)).isEqualTo(UNAVAILABLE);
    }

    @Test void limitAndTimeoutAreEnforced() throws Exception {
        assertThat(reply("x".repeat(513), false)).isEqualTo(UNAVAILABLE);
        assertThat(reply("", true)).isEqualTo(UNAVAILABLE);
    }

    @Test void invalidLimitsCannotDisableControl() {
        assertThatIllegalArgumentException().isThrownBy(() -> new ClamAvScanner(0, 100));
        assertThatIllegalArgumentException().isThrownBy(() -> new ClamAvScanner(3310, 0));
    }
}
