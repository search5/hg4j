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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgRejectedException;
import io.github.search5.hg4j.transport.BundleSpec;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * S04 E-57: marker 가 있는 저장소에서 stream bundle 을 파일로 만들라는 요청의 거절 종류는 secret changeset 때문일 때와 같이
 * {@code SECRET} 이다(hg 는 {@code server has obsolescence markers, but client cannot receive them via stream clone} 로 거절한다).
 */
class StreamBundleMarkerRefusalTest {
    @Test
    void 마커가_있는_저장소의_stream_bundle_은_SECRET_으로_거절한다() throws Exception {
        Path repos = Vectors.bundle("S04", "repos.tar.xz").freshCopy("main");
        try {
            Path main = repos.resolve("main");
            assertThat(Files.size(main.resolve(".hg/store/obsstore"))).isPositive();
            // 이 저장소의 secret 뿌리를 지워 거절 이유를 marker 하나로 만든다(secret 때문이면 예전에도 SECRET 이었다)
            Path roots = main.resolve(".hg/store/phaseroots");
            Files.write(roots, Files.readAllLines(roots).stream().filter(l -> !l.startsWith("2 ")).map(l -> l + "\n").reduce("", String::concat)
                    .getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
            Path out = repos.resolve("stream.hg");
            try (Hg h = Hg.open(main)) {
                assertThatThrownBy(() -> h.bundle().setOutput(out).setSpec(BundleSpec.parse("none-v2;stream=v2")).setAll(true).call())
                        .isInstanceOf(HgRejectedException.class)
                        .hasMessageContaining("obsolescence markers")
                        .extracting(e -> ((HgRejectedException) e).kind()).isEqualTo(HgErrorKind.SECRET);
            }
            assertThat(Files.exists(out)).isFalse();
        } finally {
            SafeFiles.deleteTree(repos);
        }
    }
}
