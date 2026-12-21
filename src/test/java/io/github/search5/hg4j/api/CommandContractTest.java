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

import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.Phase;
import io.github.search5.hg4j.query.ArchiveFormat;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * The common contract of command objects (design HgCommand): a missing required argument makes call() throw IllegalArgumentException, and both a second call() on a command that already ran
 * and any setter after execution throw IllegalStateException.
 */
class CommandContractTest {
    private static Hg hg;
    private static Path work;

    @BeforeAll
    static void open() throws Exception {
        work = SafeFiles.newTempDir("contract");
        Path dir = Vectors.bundle("S11", "repos.tar.xz").freshCopy("basic").resolve("basic");
        hg = Hg.open(dir);
    }

    @AfterAll
    static void close() throws Exception {
        hg.close();
        SafeFiles.deleteTree(work);
    }

    @Test
    void missingRequiredInputIsAnIllegalArgument() {
        assertThatThrownBy(() -> hg.log().call()).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> hg.pull().call()).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> hg.fork().call()).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> hg.unbundle().call()).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> hg.bundle().call()).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> hg.status().call()).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> hg.archive().call()).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> hg.archive().setOutput(new ByteArrayOutputStream()).call())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> hg.phase().call()).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> hg.phase().setPhase(Phase.PUBLIC).call()).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> hg.bookmark().call()).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> hg.commit().call()).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> hg.sign().call()).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> hg.merge().call()).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> hg.treeMerge().call()).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Hg.init().call()).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> hg.fetchObjects().call()).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aCommandRunsOnceAndRefusesSettersAfterwards() throws Exception {
        LogCommand log = hg.log();
        NodeId tip = hg.tip().call();
        LogCommand set = log.setStart(tip).setMaxCount(1);
        assertThat(set).isSameAs(log); // the chain returns the same command object
        try (var cursor = log.call()) {
            assertThat(cursor.iterator().hasNext()).isTrue();
        }
        assertThatThrownBy(log::call).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> log.setMaxCount(2)).isInstanceOf(IllegalStateException.class);

        TipCommand t = hg.tip();
        assertThat(t.call()).isEqualTo(tip);
        assertThatThrownBy(t::call).isInstanceOf(IllegalStateException.class);

        ArchiveCommand ar = hg.archive().setRevision(tip).setFormat(ArchiveFormat.TAR).setOutput(new ByteArrayOutputStream());
        ar.call();
        assertThatThrownBy(ar::call).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> ar.setMeta(false)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void aFailedRunStillConsumesTheCommand() throws Exception {
        PhaseCommand p = hg.phase();
        assertThatThrownBy(p::call).isInstanceOf(IllegalArgumentException.class);
        // A missing required argument is a programming error detected before the repository is touched, so it does not consume the command: it can be completed and reused
        NodeId tip = hg.tip().call();
        p.setRevisions(List.of(tip)).setPhase(Phase.DRAFT).setForce(true).call();
        assertThatThrownBy(p::call).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void aTimeoutMustBePositive() {
        assertThatThrownBy(() -> hg.pull().setTimeout(java.time.Duration.ZERO)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> hg.archive().setTimeout(java.time.Duration.ofSeconds(-1))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> hg.verify().setTimeout(java.time.Duration.ofMillis(0))).isInstanceOf(IllegalArgumentException.class);
        hg.verify().setTimeout(java.time.Duration.ofNanos(1)); // any positive value is accepted
    }
}
