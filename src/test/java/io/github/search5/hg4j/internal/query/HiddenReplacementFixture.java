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
package io.github.search5.hg4j.internal.query;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.internal.TestHg;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

/** Scene repository for the S10 B-67 vectors: sibling revisions on top of rev 0, with the obsstore (version 1) and phaseroots written directly. */
final class HiddenReplacementFixture {
    static final HexFormat HEX = HexFormat.of();
    final Path repo;
    final String[] nodes;
    private final ByteArrayOutputStream markers = new ByteArrayOutputStream();

    HiddenReplacementFixture(Path repo, int siblings) throws Exception {
        this.repo = repo;
        Files.createDirectories(repo);
        run("init", ".");
        run("debugbuilddag", "+1:b" + " *b".repeat(siblings));
        nodes = run("log", "-r", "sort(all(), rev)", "-T", "{node}\\n").trim().split("\n");
        assertThat(nodes).hasSize(siblings + 1);
    }

    private String run(String... args) throws Exception {
        TestHg.Out o = TestHg.run(repo, args);
        assertThat(o.rc()).as(o.out()).isZero();
        return o.out();
    }

    void clearMarkers() {
        markers.reset();
    }

    void marker(String precursor, List<String> successors) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(body);
        out.writeDouble(0);
        out.writeShort(0);
        out.writeShort(0);
        out.writeByte(successors.size());
        out.writeByte(3); // flags 3: no parents recorded
        out.writeByte(0);
        out.write(HEX.parseHex(precursor));
        for (String s : successors) {
            out.write(HEX.parseHex(s));
        }
        new DataOutputStream(markers).writeInt(body.size() + 4);
        body.writeTo(markers);
    }

    /** Writes the scene to disk and reads it back. A sibling revision is draft unless it is in {@code publicRevs}, or has the phase number given by {@code phaseOf}. */
    RepoState state(Set<Integer> publicRevs, java.util.Map<Integer, Integer> phaseOf) throws IOException {
        StringBuilder roots = new StringBuilder();
        for (int r = 1; r < nodes.length; r++) {
            if (!publicRevs.contains(r)) {
                roots.append(phaseOf.getOrDefault(r, 1)).append(' ').append(nodes[r]).append('\n');
            }
        }
        Files.write(repo.resolve(".hg/store/phaseroots"), roots.toString().getBytes(StandardCharsets.US_ASCII));
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        all.write(1);
        markers.writeTo(all);
        Files.write(repo.resolve(".hg/store/obsstore"), all.toByteArray());
        return RepoState.of(OpenRepo.open(repo, HgEnvironment.builder().build()));
    }
}
