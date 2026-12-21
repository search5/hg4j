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
package io.github.search5.hg4j.internal.exchange;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.api.Hg;
import io.github.search5.hg4j.internal.store.RepoLayout;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** When the response stream itself also fails, the exception raised while reporting the failure does not mask the original cause. */
class GetbundleFailureCauseTest {
    @Test
    void theFirstFailureIsTheOneThrown() throws Exception {
        Path dir = SafeFiles.newTempDir("gbcause-");
        try {
            Hg.init().setDirectory(dir.resolve("r")).call().close();
            boolean[] broken = {false};
            OutputStream out = new OutputStream() {
                @Override
                public void write(int b) throws IOException {
                    if (broken[0]) {
                        throw new IOException("the connection is gone");
                    }
                }

                @Override
                public void flush() throws IOException {
                    write(0);
                }

                @Override
                public void close() throws IOException {
                    write(0);
                }
            };
            assertThatThrownBy(() -> BundleMaker.writeGetbundle(RepoLayout.open(dir.resolve("r")), List.of(), n -> 0, 2, true, w -> {
                broken[0] = true;
                throw new IllegalStateException("the original cause");
            }, w -> { }, out, false)).isInstanceOf(IllegalStateException.class).hasMessage("the original cause");
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
