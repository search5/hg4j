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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.search5.hg4j.HgEnvironment;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.model.CloneBundleRefreshResult;
import io.github.search5.hg4j.spi.CloneBundlePublisher;
import io.github.search5.hg4j.spi.PublishedBundle;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** R3b1-25: states in which the records read by a check (the listing and pending) disagree with the files in {@code bundle-cache} (S05 G-15a). */
class CloneBundleRecordMismatchTest {
    private Path work;
    private Path repo;
    private final List<String> published = new ArrayList<>();
    private final List<String> withdrawn = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/hg")), "hg 가 없다");
        work = SafeFiles.newTempDir("cbmm-");
        repo = work.resolve("r");
        S08VectorTest.hg(work, List.of("init", repo.toString()));
        Files.writeString(repo.resolve("f"), "1\n");
        S08VectorTest.hg(work, List.of("-R", repo.toString(), "commit", "-Aqm", "c", "-u", "t", "-d", "0 0"));
        Files.writeString(repo.resolve(".hg/hgrc"), "[extensions]\nclonebundles=\n[clone-bundles]\n"
                + "auto-generate.formats=gzip-v2\nurl-template=https://cdn.example/{basename}\n");
    }

    @AfterEach
    void tearDown() throws Exception {
        if (work != null) {
            SafeFiles.deleteTree(work);
        }
    }

    private CloneBundlePublisher publisher() {
        return CloneBundlePublisher.of(b -> published.add(b.fileName()), b -> withdrawn.add(b.fileName()));
    }

    private CloneBundleRefreshResult refresh(CloneBundlePublisher p) throws Exception {
        var env = p == null ? HgEnvironment.builder().build() : HgEnvironment.builder().cloneBundlePublisher(p).build();
        try (Hg h = Hg.open(repo, OpenOptions.defaults().environment(env))) {
            return h.cloneBundles().call();
        }
    }

    private String manifest() throws IOException {
        return Files.readString(repo.resolve(".hg/clonebundles.manifest"));
    }

    private List<String> cache() throws IOException {
        try (Stream<Path> s = Files.list(repo.resolve(".hg/bundle-cache"))) {
            return s.map(p -> p.getFileName().toString()).sorted().toList();
        }
    }

    @Test
    void aListedFileThatIsGoneIsMadeAgainAndWithdrawn() throws Exception {
        String first = refresh(publisher()).created().get(0).fileName();
        Files.delete(repo.resolve(".hg/bundle-cache").resolve(first));
        String second = refresh(publisher()).created().get(0).fileName();
        assertThat(manifest()).contains(second).doesNotContain(first);
        assertThat(withdrawn).containsExactly(first);
        assertThat(cache()).containsExactly(second);
    }

    @Test
    void anInlineListedFileThatIsGoneIsMadeAgain() throws Exception {
        String first = refresh(null).created().get(0).fileName();
        Files.delete(repo.resolve(".hg/bundle-cache").resolve(first));
        String second = refresh(null).created().get(0).fileName();
        assertThat(manifest()).isEqualTo("peer-bundle-cache://" + second + " BUNDLESPEC=gzip-v2\n");
    }

    /** A file left behind by a crash during publishing: the publish callback never succeeded, so the file is not advertised (G-14). */
    @Test
    void anUnlistedFileIsNeverAdvertisedWithoutPublishing() throws Exception {
        String orphan = "full-gzip-v2-1_revs-000000000000_tip-1-1.hg";
        Files.createDirectories(repo.resolve(".hg/bundle-cache"));
        Files.writeString(repo.resolve(".hg/bundle-cache").resolve(orphan), "half");
        String made = refresh(publisher()).created().get(0).fileName();
        assertThat(published).containsExactly(made);
        assertThat(manifest()).contains(made).doesNotContain(orphan);
        assertThat(cache()).containsExactly(made);
        assertThat(withdrawn).containsExactly(orphan);
    }

    /** A bundle that was advertised inline has never been published, so after switching to the callback path it must be published before it is listed. */
    @Test
    void switchingFromInlineToACallbackPublishesBeforeListing() throws Exception {
        refresh(null);
        String made = refresh(publisher()).created().get(0).fileName();
        assertThat(published).containsExactly(made);
        assertThat(manifest()).startsWith("https://cdn.example/" + made);
    }

    @Test
    void handWrittenManifestLinesAndUnknownPendingNamesAreDropped() throws Exception {
        String made = refresh(publisher()).created().get(0).fileName();
        Path pending = repo.resolve(".hg/clonebundles.pending");
        String gone = "full-gzip-v2-1_revs-000000000000_tip-2-1.hg";
        Files.writeString(pending, "../hgrc\nnonsense\n\n" + gone + "\n");
        Files.writeString(repo.resolve(".hg/clonebundles.manifest"), manifest() + "http://x/y.hg noequals\n");
        refresh(publisher());
        assertThat(manifest()).contains(made).doesNotContain("noequals");
        assertThat(withdrawn).containsExactly(gone);
        assertThat(pending).doesNotExist();
        assertThat(repo.resolve(".hg/hgrc")).exists();
    }

    @Test
    void aFailedWithdrawOfAMissingFileIsTriedAgain() throws Exception {
        String first = refresh(publisher()).created().get(0).fileName();
        Files.delete(repo.resolve(".hg/bundle-cache").resolve(first));
        refresh(CloneBundlePublisher.of(b -> { }, b -> {
            throw new IllegalStateException("down");
        }));
        assertThat(Files.readString(repo.resolve(".hg/clonebundles.pending"))).isEqualTo(first + "\n");
        refresh(publisher());
        assertThat(withdrawn).containsExactly(first);
        assertThat(repo.resolve(".hg/clonebundles.pending")).doesNotExist();
    }

    /** When url-template changes, the next check rebuilds and publishes the bundle under the new URL and withdraws the old one (G-15a). */
    @Test
    void aChangedUrlTemplateIsPublishedAgainAndTheOldBundleWithdrawn() throws Exception {
        String first = refresh(publisher()).created().get(0).fileName();
        Path hgrc = repo.resolve(".hg/hgrc");
        Files.writeString(hgrc, Files.readString(hgrc).replace("cdn.example", "cdn2.example"));
        refresh(publisher());
        String listed = manifest();
        assertThat(listed).startsWith("https://cdn2.example/").doesNotContain("cdn.example");
        assertThat(published).hasSize(2);
        assertThat(cache()).hasSize(1);
        assertThat(listed).contains(cache().get(0));
        assertThat(cache().get(0)).isNotEqualTo(first);
        assertThat(withdrawn).containsExactly(first);
    }
}
