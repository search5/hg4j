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

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.OperationKind;
import io.github.search5.hg4j.Phase;
import io.github.search5.hg4j.spi.HgEvent;
import io.github.search5.hg4j.write.ParentSpec;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** 이벤트 알림(HgEvent): 표시 이름이 채워지고, 저장소를 바꾼 쓰기마다 WRITE_COMPLETED 가 한 번 나온다(00 1.5, 설계 HgEvent). */
class HgEventWiringTest {
    private static final HgUser USER = new HgUser("Tester <t@example.org>");
    private static final OffsetDateTime WHEN = OffsetDateTime.of(2023, 11, 14, 22, 13, 20, 0, ZoneOffset.UTC);

    private static OpenOptions options(List<HgEvent> sink, String displayName) {
        var env = HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin"))
                .eventListener(sink::add).build();
        OpenOptions o = OpenOptions.defaults().environment(env);
        return displayName == null ? o : o.displayName(displayName);
    }

    private static List<HgEvent> completed(List<HgEvent> all) {
        return all.stream().filter(e -> e.kind() == HgEvent.Kind.WRITE_COMPLETED).toList();
    }

    @Test
    void writeCompletedCarriesTheDisplayNameAndTheOperationOncePerWrite() throws Exception {
        Path work = SafeFiles.newTempDir("evt");
        List<HgEvent> events = new CopyOnWriteArrayList<>();
        try (Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(options(events, "team/repo")).call()) {
            NodeId c = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("base").setDate(WHEN)
                    .setAllowEmpty(true).call().node();
            assertThat(completed(events)).hasSize(1);
            HgEvent e = completed(events).get(0);
            assertThat(e.operation()).isEqualTo(OperationKind.COMMIT);
            assertThat(e.repositoryDisplayName()).isEqualTo("team/repo");
            assertThat(e.message()).isEmpty();
            hg.tag().setParent(new ParentSpec.Node(c)).setUser(USER).setMessage("tag").setDate(WHEN).setNames(List.of("v1"))
                    .setTarget(c).call();
            assertThat(completed(events)).extracting(HgEvent::operation).containsExactly(OperationKind.COMMIT, OperationKind.TAG);
            // 읽기는 이벤트가 없다
            hg.tip().call();
            hg.changesets().call();
            assertThat(completed(events)).hasSize(2);
            hg.bookmark().setName("b").setTarget(c).call();
            hg.phase().setRevisions(List.of(c)).setPhase(Phase.SECRET).setForce(true).call();
            assertThat(completed(events)).hasSize(4).extracting(HgEvent::repositoryDisplayName).containsOnly("team/repo");
            // 거절된 쓰기는 이벤트가 없다
            try {
                hg.bookmark().setName("b").setTarget(c).setExpectedAbsent(true).call();
            } catch (io.github.search5.hg4j.errors.HgException expected) {
                // 이미 있는 bookmark 는 거절된다
            }
            assertThat(completed(events)).hasSize(4);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void theDisplayNameIsNullWhenNoneWasGiven() throws Exception {
        Path work = SafeFiles.newTempDir("evt");
        List<HgEvent> events = new CopyOnWriteArrayList<>();
        try (Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(options(events, null)).call()) {
            hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("base").setDate(WHEN).setAllowEmpty(true).call();
            assertThat(completed(events)).singleElement().extracting(HgEvent::repositoryDisplayName).isNull();
        } finally {
            SafeFiles.deleteTree(work);
        }
    }

    @Test
    void aFailingListenerDoesNotChangeTheWriteResult() throws Exception {
        Path work = SafeFiles.newTempDir("evt");
        var env = HgEnvironment.builder().environmentVariables(Map.of("HGRCPATH", "", "PATH", "/usr/bin:/bin"))
                .eventListener(e -> {
                    throw new IllegalStateException("boom");
                }).build();
        try (Hg hg = Hg.init().setDirectory(work.resolve("r")).setOptions(OpenOptions.defaults().environment(env)).call()) {
            NodeId c = hg.commit().setParent(new ParentSpec.Root()).setUser(USER).setMessage("base").setDate(WHEN)
                    .setAllowEmpty(true).call().node();
            assertThat(hg.tip().call()).isEqualTo(c);
        } finally {
            SafeFiles.deleteTree(work);
        }
    }
}
