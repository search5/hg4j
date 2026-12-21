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
package io.github.search5.hg4j.api;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.transport.AddressPolicy;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** 상한(기본 64 MiB)에 가까운 원격 오류 글을 -Xmx256m 에서 받아도 {@code OutOfMemoryError} 가 아니라 라이브러리 예외로 끝난다. */
@Tag("heavy")
class RemoteErrorTextHeapHeavyTest {
    @Test
    void aNearLimitErrorTextEndsWithALibraryError() throws Exception {
        Path work = SafeFiles.newTempDir("errtext");
        byte[] line = ("e".repeat(1023) + "\n").getBytes(StandardCharsets.US_ASCII);
        int lines = 62 * 1024;
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s.createContext("/", h -> {
            h.getResponseHeaders().add("Content-Type", "application/hg-error");
            h.sendResponseHeaders(200, (long) line.length * lines + 3);
            try (OutputStream o = h.getResponseBody()) {
                o.write("한".getBytes(StandardCharsets.UTF_8));
                for (int i = 0; i < lines; i++) {
                    o.write(line);
                }
            } catch (IOException closed) {
                // 받는 쪽이 끊었다
            }
        });
        s.start();
        try {
            OpenOptions options = OpenOptions.defaults().environment(HgEnvironment.builder()
                    .environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin"))
                    .addressPolicy(AddressPolicy.builder().allow("127.0.0.1").build()).build());
            Hg.init().setDirectory(work.resolve("r")).setOptions(options).call().close();
            try (Hg hg = Hg.open(work.resolve("r"), options)) {
                var pull = hg.pull().setSource("http://127.0.0.1:" + s.getAddress().getPort() + "/");
                assertThatThrownBy(pull::call).isInstanceOf(HgException.class);
            }
        } finally {
            s.stop(0);
            SafeFiles.deleteTree(work);
        }
    }
}
