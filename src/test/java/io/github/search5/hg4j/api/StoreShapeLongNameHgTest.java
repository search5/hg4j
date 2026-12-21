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
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assumptions.assumeThat;

import io.github.search5.hg4j.FileContent;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.errors.HgException;
import io.github.search5.hg4j.internal.TestHg;
import io.github.search5.hg4j.write.FileChange;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import vectors.SafeFiles;

/**
 * Compares what hg4j writes with real hg on the same input for: the legacy revlog shape (generaldelta, no sparse-revlog, split
 * storage), the long-name limit of each store layout, and share of a persistent-nodemap repository.
 */
class StoreShapeLongNameHgTest {
    private static final List<String> LONG_NAMES = List.of("U".repeat(200), "a".repeat(250), "d/" + "B".repeat(130),
            String.join("/", java.util.Collections.nCopies(12, "dir" + "z".repeat(20))) + "/f");

    private Path tmp;

    @BeforeEach
    void setUp() throws Exception {
        assumeThat(TestHg.available()).isTrue();
        tmp = SafeFiles.newTempDir("shape-");
    }

    @AfterEach
    void tearDown() throws Exception {
        if (tmp != null) {
            SafeFiles.deleteTree(tmp);
        }
    }

    private static String hg(Path cwd, String... args) throws Exception {
        List<String> all = new ArrayList<>(List.of("--config", "storage.revlog.persistent-nodemap.slow-path=allow"));
        all.addAll(Arrays.asList(args));
        var out = TestHg.run(cwd, all.toArray(String[]::new));
        assertThat(out.rc()).as(out.out()).isZero();
        return out.out();
    }

    /** Revisions for files with long names and for {@code big}, which exceeds 128 KiB and is stored split from its index. */
    private Path source() throws Exception {
        Path src = tmp.resolve("src");
        hg(tmp, "init", src.toString());
        for (String name : LONG_NAMES) {
            Files.createDirectories(src.resolve(name).getParent());
            Files.writeString(src.resolve(name), "x\n");
        }
        byte[] big = new byte[200_000];
        new Random(7).nextBytes(big);
        for (int i = 0; i < 3; i++) {
            big[i * 1000] ^= 1;
            Files.write(src.resolve("big"), big);
            hg(src, "commit", "-q", "-A", "-m", "" + i, "-u", "t", "-d", "0 0");
        }
        return src;
    }

    private static List<String> storeNames(Path repo) throws IOException {
        Path hgDir = repo.resolve(".hg");
        Path base = Files.isDirectory(hgDir.resolve("store")) ? hgDir.resolve("store") : hgDir;
        List<String> out = new ArrayList<>();
        try (Stream<Path> s = Files.walk(base)) {
            s.filter(Files::isRegularFile).forEach(p -> {
                String r = base.relativize(p).toString();
                if ((r.startsWith("data/") || r.startsWith("dh/")) && !r.contains("/undo.")) {
                    out.add(r);
                } else if (r.equals("fncache")) {
                    try {
                        Files.readAllLines(p, StandardCharsets.ISO_8859_1).stream().sorted().forEach(l -> out.add("fncache " + l));
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                }
            });
        }
        java.util.Collections.sort(out);
        return out;
    }

    private static List<String> revlogFiles(Path repo) throws IOException {
        try (Stream<Path> s = Files.walk(repo.resolve(".hg/store"))) {
            return s.filter(Files::isRegularFile).filter(p -> p.toString().endsWith(".i") || p.toString().endsWith(".d"))
                    .map(p -> repo.relativize(p) + ":" + p.toFile().length()).sorted().toList();
        }
    }

    private static void commitOnTip(Path repo, String path) throws Exception {
        try (Hg h = Hg.open(repo)) {
            h.commit().setParent(new ParentSpec.Node(h.tip().call())).setUser(new HgUser("t")).setMessage("ours")
                    .setDate(OffsetDateTime.of(2023, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC))
                    .addChange(new FileChange.Put(path, FileContent.of("ours\n".getBytes(StandardCharsets.UTF_8)), null))
                    .call();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "format.dotencode=false", "format.usefncache=false", "format.usestore=false",
        "format.generaldelta=false format.usegeneraldelta=false format.sparse-revlog=false", "format.use-persistent-nodemap=true"})
    void receivingIntoEachShapeMatchesHg(String config) throws Exception {
        Path src = source();
        Path bundle = tmp.resolve("all.hg");
        hg(src, "bundle", "-q", "-a", bundle.toString());
        List<String> init = new ArrayList<>(List.of("init"));
        for (String c : config.split(" ")) {
            if (!c.isEmpty()) {
                init.addAll(List.of("--config", c));
            }
        }
        List<String> theirsInit = new ArrayList<>(init);
        theirsInit.add("theirs");
        hg(tmp, theirsInit.toArray(String[]::new));
        init.add("ours");
        hg(tmp, init.toArray(String[]::new));
        Path theirs = tmp.resolve("theirs");
        Path ours = tmp.resolve("ours");
        boolean hgAccepts = TestHg.run(theirs, "--config", "storage.revlog.persistent-nodemap.slow-path=allow", "unbundle", "-q",
                bundle.toString()).rc() == 0;

        Throwable failure = catchThrowable(() -> {
            try (Hg h = Hg.open(ours)) {
                h.unbundle().setSource(bundle).call();
            }
        });

        if (!hgAccepts) {
            // Layout where the name exceeds the file system limit: everything is rolled back, and the repository is empty and clean
            assertThat(config).isEqualTo("format.usefncache=false");
            assertThat(failure).isInstanceOf(HgException.class);
            assertThat(failure.getMessage()).doesNotContain(tmp.toString());
            assertThat(hg(ours, "tip", "-T", "{rev}")).isEqualTo("-1");
            assertThat(ours.resolve(".hg/store/journal")).doesNotExist();
            assertThat(revlogFiles(ours)).isEmpty();
            hg(ours, "verify", "-q");
            return;
        }
        assertThat(failure).isNull();
        assertThat(storeNames(ours)).isEqualTo(storeNames(theirs));
        hg(ours, "verify", "-q");
        assertThat(hg(ours, "log", "-T", "{node}\n")).isEqualTo(hg(theirs, "log", "-T", "{node}\n"));
        commitOnTip(ours, "big");
        commitOnTip(ours, LONG_NAMES.get(0));
        hg(ours, "verify", "-q");
        if (config.startsWith("format.use-persistent-nodemap")) {
            hg(ours, "debugnodemap", "--check");
        }
    }

    /** 10403: {@code usestore=false} with one file whose index name exceeds 255 bytes. The pull is refused entirely and nothing is left behind. */
    @org.junit.jupiter.api.Test
    void aNameTooLongForAStorelessRepositoryLeavesNothingBehind() throws Exception {
        Path src = tmp.resolve("src");
        hg(tmp, "init", src.toString());
        Files.writeString(src.resolve("short"), "s\n");
        Files.writeString(src.resolve("n".repeat(254)), "x\n");
        hg(src, "commit", "-q", "-A", "-m", "0", "-u", "t", "-d", "0 0");
        Path bundle = tmp.resolve("one.hg");
        hg(src, "bundle", "-q", "-a", bundle.toString());
        Path ours = tmp.resolve("ours");
        hg(tmp, "init", "--config", "format.usestore=false", ours.toString());
        Path theirs = tmp.resolve("theirs");
        hg(tmp, "init", "--config", "format.usestore=false", theirs.toString());
        assertThat(TestHg.run(theirs, "unbundle", "-q", bundle.toString()).rc()).isNotZero();

        Throwable failure = catchThrowable(() -> {
            try (Hg h = Hg.open(ours)) {
                h.unbundle().setSource(bundle).call();
            }
        });

        assertThat(failure).isInstanceOf(HgException.class);
        assertThat(failure.getMessage()).doesNotContain(tmp.toString());
        assertThat(hg(ours, "tip", "-T", "{rev}")).isEqualTo("-1");
        assertThat(ours.resolve(".hg/journal")).doesNotExist();
        try (Stream<Path> s = Files.walk(ours.resolve(".hg"))) {
            assertThat(s.filter(p -> p.toString().endsWith(".i") && p.toFile().length() > 0)).isEmpty();
        }
        hg(ours, "verify", "-q");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void writingThroughAShareOfAPersistentNodemapRepositoryKeepsItReadableByHg(boolean receive) throws Exception {
        Path src = source();
        Path origin = tmp.resolve("origin");
        hg(tmp, "init", "--config", "format.use-persistent-nodemap=true", origin.toString());
        Path bundle = tmp.resolve("all.hg");
        if (receive) {
            hg(src, "bundle", "-q", "-a", bundle.toString());
        } else {
            Files.writeString(origin.resolve("big"), "start\n");
            hg(origin, "commit", "-q", "-A", "-m", "start", "-u", "t", "-d", "0 0");
        }
        hg(tmp, "--config", "extensions.share=", "share", "-q", "-U", "origin", "sh");
        Path share = tmp.resolve("sh");
        assertThat(Files.readString(origin.resolve(".hg/store/requires"))).contains("persistent-nodemap");
        if (receive) {
            try (Hg h = Hg.open(share)) {
                h.unbundle().setSource(bundle).call();
            }
        }
        for (int i = 0; i < 3; i++) {
            commitOnTip(share, "f" + i);
        }
        for (Path p : Arrays.asList(origin, share)) {
            hg(p, "--config", "extensions.share=", "verify", "-q");
            hg(p, "--config", "extensions.share=", "debugnodemap", "--check");
            String tip = hg(p, "--config", "extensions.share=", "log", "-r", "tip", "-T", "{node}");
            assertThat(hg(p, "--config", "extensions.share=", "log", "-r", tip, "-T", "{desc}")).isEqualTo("ours");
        }
        assertThat(share.resolve(".hg/store")).doesNotExist();
    }

    /** 10403: pull and commit on a version 0 revlog repository (no {@code revlogv1} requirement). */
    @org.junit.jupiter.api.Test
    void receivingIntoAVersion0RepositoryMatchesHg() throws Exception {
        Path src = source();
        Path bundle = tmp.resolve("all.hg");
        hg(src, "bundle", "-q", "-a", bundle.toString());
        for (String name : List.of("ours", "theirs")) {
            hg(tmp, "init", name);
            for (String file : List.of(".hg/requires", ".hg/store/requires")) {
                Path f = tmp.resolve(name).resolve(file);
                Files.write(f, Files.readAllLines(f).stream()
                        .filter(l -> !l.matches("revlogv1|generaldelta|sparserevlog|revlog-compression.*")).toList());
            }
        }
        Path theirs = tmp.resolve("theirs");
        Path ours = tmp.resolve("ours");
        hg(theirs, "unbundle", "-q", bundle.toString());

        try (Hg h = Hg.open(ours)) {
            h.unbundle().setSource(bundle).call();
        }

        assertThat(Arrays.copyOf(Files.readAllBytes(ours.resolve(".hg/store/00changelog.i")), 4)).containsExactly(0, 0, 0, 0);
        assertThat(storeNames(ours)).isEqualTo(storeNames(theirs));
        assertThat(hg(ours, "log", "-T", "{node}\n")).isEqualTo(hg(theirs, "log", "-T", "{node}\n"));
        hg(ours, "verify", "-q");
        commitOnTip(ours, "big");
        hg(ours, "verify", "-q");
    }

    /** 10403: compares the stored file names and fncache of long names with what the Rust hg received, and the Rust hg verifies this repository. */
    @org.junit.jupiter.api.Test
    void longNamesMatchTheRustBuild() throws Exception {
        assumeThat(TestHg.rustAvailable()).isTrue();
        Path src = source();
        Path bundle = tmp.resolve("all.hg");
        hg(src, "bundle", "-q", "-a", bundle.toString());
        Path theirs = tmp.resolve("theirs");
        Path ours = tmp.resolve("ours");
        for (Path repo : List.of(theirs, ours)) {
            assertThat(TestHg.runWith(TestHg.RUST, tmp, "init", repo.toString()).rc()).isZero();
        }
        var received = TestHg.runWith(TestHg.RUST, theirs, "unbundle", "-q", bundle.toString());
        assertThat(received.rc()).as(received.out()).isZero();

        try (Hg h = Hg.open(ours)) {
            h.unbundle().setSource(bundle).call();
        }

        assertThat(storeNames(ours)).isEqualTo(storeNames(theirs));
        var verified = TestHg.runWith(TestHg.RUST, ours, "verify", "-q");
        assertThat(verified.rc()).as(verified.out()).isZero();
    }
}
