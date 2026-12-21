/*
 * Copyright 2026 Andrew Lee
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.github.search5.hg4j.internal.remote;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.internal.config.ConfigSet;
import io.github.search5.hg4j.internal.config.EffectiveConfig;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** S08 R-16c: 요청 몸통의 쓰기가 막히거나 느릴 때. */
@Tag("serial")
class StalledWriteTest {
    /** 몸통을 읽지 않는 HTTP 원격: 요청 제한이나 마감이 끝낸다. */
    @Test
    void anHttpRemoteThatNeverReadsTheRequestBodyEndsByTheLimit() throws Exception {
        try (ServerSocket silent = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
                Watchdog watchdog = new Watchdog(10_000, 3_000, () -> false);
                HttpPeer peer = new HttpPeer(RemoteUrl.parse("http://127.0.0.1:" + silent.getLocalPort() + "/"),
                        new AddressGuard(AddressPolicy.builder().allow("127.0.0.1").build()), watchdog, n -> { }, u -> null,
                        Duration.ofSeconds(5), Duration.ofSeconds(5), 1 << 20,
                        RemoteSecurity.from(new EffectiveConfig(new ConfigSet(), Map.of())))) {
            Assertions.assertTimeoutPreemptively(Duration.ofSeconds(40), () -> assertThatThrownBy(() -> peer.open("POST",
                    "http://127.0.0.1:" + silent.getLocalPort() + "/batch", Map.of(), new byte[32 << 20], false))
                    .isInstanceOf(IOException.class));
        }
    }

    /** 느리지만 계속 받는 원격: 조각 하나가 읽기 제한 안이면 전체가 읽기 제한보다 오래 걸려도 끝까지 쓴다. */
    @Test
    void aSlowButSteadyRemoteReceivesALargeRequest() throws Exception {
        ByteArrayOutputStream slow = new ByteArrayOutputStream() {
            @Override
            public synchronized void write(byte[] b, int off, int len) {
                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                super.write(b, off, len);
            }
        };
        try (Watchdog watchdog = new Watchdog(60_000, 2_000, () -> false)) {
            watchdog.write(slow, new byte[10 * 32 * 1024]); // 10 조각, 약 5초
        }
        assertThat(slow.size()).isEqualTo(10 * 32 * 1024);
    }
}
