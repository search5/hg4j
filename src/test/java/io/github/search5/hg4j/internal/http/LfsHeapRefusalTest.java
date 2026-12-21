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

import io.github.search5.hg4j.internal.query.HeapInjection;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * S06 T-24d, S09 L-34e: when a request on the LFS paths (batch, object GET, object PUT) is refused for lack of heap, the response is not 500 but
 * 503 with {@code Retry-After: 1} (empty body, no internal information); afterwards the server keeps working and no object is created or changed.
 * The injection point is JVM-wide, so the test runs serially.
 */
@Tag("serial")
class LfsHeapRefusalTest {
    private static final String LFSJSON = "application/vnd.git-lfs+json";
    private static final byte[] NEW = "a new object body for the heap refusal\n".getBytes(StandardCharsets.UTF_8);

    @AfterEach
    void clear() {
        HeapInjection.at = null;
    }

    @Test
    void aHeapRefusalOnTheLfsPathIs503WithRetryAfterAndTheServerKeepsAnswering() throws Exception {
        try (S09Fx fx = S09Fx.start("lfs", S09Support.LFS_RC)) {
            String oid = S09Support.oid(NEW);
            String url = "/.hg/lfs/objects/" + oid;
            String before = S06Scenes.stateHash(fx.repo);
            HeapInjection.at = "lfs.serve"::equals;
            RawHttp.Response b = RawHttp.send(fx.port(), "POST", "/.git/info/lfs/objects/batch",
                    List.<String[]>of(new String[] {"Accept", LFSJSON}, new String[] {"Content-Type", LFSJSON}),
                    "{\"operation\":\"download\",\"objects\":[]}".getBytes(StandardCharsets.UTF_8));
            RawHttp.Response g = RawHttp.get(fx.port(), url);
            RawHttp.Response p = RawHttp.send(fx.port(), "PUT", url,
                    List.<String[]>of(new String[] {"Content-Type", "application/octet-stream"}), NEW);
            for (RawHttp.Response r : List.of(b, g, p)) {
                assertThat(r.status()).isEqualTo(503);
                assertThat(r.header("retry-after")).isEqualTo("1");
                assertThat(r.body()).as("내부 정보 없는 빈 본문").isEmpty();
            }
            HeapInjection.at = null;
            assertThat(S06Scenes.stateHash(fx.repo)).as("거절한 PUT 은 아무것도 남기지 않음").isEqualTo(before);
            assertThat(S09Support.strays(fx.repo.resolve(".hg/store/lfs/objects"))).isEmpty();
            assertThat(RawHttp.get(fx.port(), url).status()).as("없는 객체").isEqualTo(404);
            assertThat(RawHttp.send(fx.port(), "PUT", url,
                    List.<String[]>of(new String[] {"Content-Type", "application/octet-stream"}), NEW).status()).as("거절 뒤 정상").isIn(200, 201);
        }
    }
}
