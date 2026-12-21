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
 * S04 E-57: when a stream bundle file is requested for a repository with markers, the refusal kind is {@code SECRET}, the same as when
 * a secret changeset is the cause (hg refuses with {@code server has obsolescence markers, but client cannot receive them via stream
 * clone}).
 */
class StreamBundleMarkerRefusalTest {
    @Test
    void 마커가_있는_저장소의_stream_bundle_은_SECRET_으로_거절한다() throws Exception {
        Path repos = Vectors.bundle("S04", "repos.tar.xz").freshCopy("main");
        try {
            Path main = repos.resolve("main");
            assertThat(Files.size(main.resolve(".hg/store/obsstore"))).isPositive();
            // Remove this repository's secret root so that the marker alone is the reason for the refusal (if secret were the cause, it would have been SECRET before too)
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
