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
import static org.assertj.core.api.Assumptions.assumeThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.internal.query.HeapInjection;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * S14 M-8b: an out-of-memory condition in sign before the result is applied ends in a {@code RESOURCE} error that leaves the repository
 * unchanged, while one after the transaction has closed does not turn the applied result into a failure. The same conditions for commit, tag,
 * bookmark and phase before applying, and for commit, tag and bookmark after applying, are covered by {@code WriteHeapAndAppliedRuleTest}.
 * The injection point is a JVM-wide value, so this test runs serially.
 */
@Tag("serial")
class SignHeapRuleTest {
    @AfterEach
    void clear() {
        HeapInjection.at = null;
    }

    private static Map<?, ?> vector(String id) throws Exception {
        for (Object o : (List<?>) Vectors.json("S12", "sign.json.xz")) {
            if (id.equals(((Map<?, ?>) o).get("id"))) {
                return (Map<?, ?>) o;
            }
        }
        throw new IllegalStateException(id);
    }

    private static SignCommand sign(Hg hg, Map<?, ?> v) {
        List<NodeId> targets = new ArrayList<>();
        for (Object t : (List<?>) v.get("targets")) {
            targets.add(NodeId.fromHex((String) t));
        }
        List<byte[]> sigs = new ArrayList<>();
        for (Object s : (List<?>) v.get("sigs")) {
            sigs.add(Base64.getDecoder().decode((String) s));
        }
        return hg.sign().setParent(new ParentSpec.Node(NodeId.fromHex((String) v.get("parent")))).setUser(new HgUser((String) v.get("user")))
                .setDate(OffsetDateTime.ofInstant(java.time.Instant.ofEpochSecond(((Number) v.get("time")).longValue()),
                        ZoneOffset.ofTotalSeconds(-((Number) v.get("tz")).intValue())))
                .setTargets(targets).setSignatures(sigs);
    }

    @Test
    void beforeTheCommitPointSignEndsWithResourceAndAfterItTheResultStands() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        Map<?, ?> v = vector("multi");
        Path root = Vectors.bundle("S12", "repos.tar.xz").freshCopy((String) v.get("repo"));
        try {
            Path repo = root.resolve((String) v.get("repo"));
            byte[] before = Files.readAllBytes(repo.resolve(".hg/store/00changelog.i"));
            try (Hg hg = Hg.open(repo)) {
                HeapInjection.at = "txn.commit"::equals;
                Throwable t = catchThrowable(() -> sign(hg, v).call());
                assertThat(t).isInstanceOfSatisfying(HgException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.RESOURCE));
                HeapInjection.at = null;
                assertThat(Files.readAllBytes(repo.resolve(".hg/store/00changelog.i"))).as("반영 전 실패는 저장소 불변").isEqualTo(before);
                assertThat(Files.exists(repo.resolve(".hg/store/journal"))).isFalse();
                HeapInjection.at = "txn.postclose"::equals;
                var r = sign(hg, v).call();
                HeapInjection.at = null;
                assertThat(r.node()).as("닫은 뒤의 힙 부족은 성공을 실패로 바꾸지 않는다").isNotNull();
                assertThat(TestHg.run(repo, "verify", "-q").rc()).isZero();
            }
        } finally {
            SafeFiles.deleteTree(root);
        }
    }
}
