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
package io.github.search5.hg4j.internal.wire;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * Audit OBS-C2 (re-observed on hg 7.2 and Rust 7.2.4): even when {@code bundlecaps} contains {@code HG20}, if the value of
 * {@code bundle2=} is empty (no capabilities at all), hg builds no changegroup part, so it does not call the {@code preoutgoing}
 * hook and answers with an empty bundle2 (S06 T-24a, T-55).
 */
class ObsC2PreoutgoingTest {

    @Test
    void emptyBundle2CapsNeverRunThePreoutgoingHook() throws Exception {
        for (String caps : new String[] {"HG20", "HG20,bundle2="}) {
            try (WireFixture f = WireFixture.of("W1-linear", "[hooks]\npreoutgoing = echo ran >> ../hook.log; exit 1\n")) {
                var g = f.http("getbundle", "bundlecaps", caps);
                assertThat(g.kind()).as(caps).isEqualTo("stream");
                assertThat(new String(g.data(), java.nio.charset.StandardCharsets.ISO_8859_1)).as(caps).doesNotContain("ERROR:ABORT");
                Path log = f.work.resolve("hook.log");
                assertThat(Files.exists(log)).as("훅이 돌지 않아야 함: " + caps).isFalse();
            }
        }
    }
}
