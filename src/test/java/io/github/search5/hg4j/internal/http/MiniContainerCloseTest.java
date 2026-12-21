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
package io.github.search5.hg4j.internal.http;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/** Closing the container must leave no request in flight; otherwise the test directory deletion that follows could overlap with the server's deletion of its temporary files. */
class MiniContainerCloseTest {
    @Test
    void closeReturnsOnlyAfterTheRequestInFlightHasFinished() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        AtomicBoolean finished = new AtomicBoolean();
        MiniContainer c = new MiniContainer((req, res) -> {
            entered.countDown();
            try {
                Thread.sleep(500); // cleanup before the response, such as deleting temporary receive files
            } catch (InterruptedException e) {
                throw new java.io.InterruptedIOException("interrupted while cleaning up");
            }
            finished.set(true);
        });
        try (c; Socket s = new Socket(InetAddress.getLoopbackAddress(), c.port())) {
            s.getOutputStream().write("GET / HTTP/1.1\r\nHost: x\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
            assertThat(entered.await(30, TimeUnit.SECONDS)).isTrue();
            c.close();
            assertThat(finished).as("닫기가 돌아온 때에는 요청 처리가 끝나 있다").isTrue();
        }
    }
}
