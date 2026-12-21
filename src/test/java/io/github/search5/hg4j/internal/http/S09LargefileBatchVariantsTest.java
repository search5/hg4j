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

import java.util.List;
import org.junit.jupiter.api.Test;

/** S09 10.2 (U-S09-5): on a largefiles repository {@code batch} is rejected wherever {@code heads} appears among the arguments, and the remaining argument combinations are answered. */
class S09LargefileBatchVariantsTest {
    private static final String RC = "[web]\nallow-push = *\npush_ssl = false\n[extensions]\nlargefiles =\n"
            + "[format]\nuse-persistent-nodemap = false\n[storage]\nrevlog.persistent-nodemap.slow-path = allow\n";

    private static String batch(int port, String cmds) throws Exception {
        String enc = java.net.URLEncoder.encode(cmds, java.nio.charset.StandardCharsets.UTF_8);
        return RawHttp.send(port, "GET", "/?cmd=batch", List.<String[]>of(new String[] {"X-HgArg-1", "cmds=" + enc}), null).text();
    }

    @Test
    void headsAnywhereInABatchIsRefused() throws Exception {
        try (S09Fx fx = S09Fx.start("large", RC)) {
            String refused = batch(fx.port(), "heads ");
            assertThat(refused).containsIgnoringCase("largefiles");
            for (String cmds : new String[] {"heads ;known nodes=", "known nodes=;heads ", "lheads ;heads ",
                    "heads ;statlfile sha=xx", "listkeys namespace=bookmarks;heads "}) {
                assertThat(batch(fx.port(), cmds)).as(cmds).isEqualTo(refused);
            }
            assertThat(batch(fx.port(), "lheads ;statlfile sha=xx;statlfile sha=xx")).isNotEqualTo(refused).endsWith(";2\n;2\n");
        }
    }
}
