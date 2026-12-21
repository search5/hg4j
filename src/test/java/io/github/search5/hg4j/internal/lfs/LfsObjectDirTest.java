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
package io.github.search5.hg4j.internal.lfs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.internal.store.RepoLayout;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S09 3절: 객체 위치(L-3, F-65a), 흘려 쓰고 검증해 놓기(L-4, L-34a, L-34b), 가져오기(L-48). */
class LfsObjectDirTest {
    private Path tmp;

    @BeforeEach
    void setUp() throws IOException {
        tmp = SafeFiles.newTempDir("s09-objects-");
    }

    @AfterEach
    void tearDown() throws IOException {
        SafeFiles.deleteTree(tmp);
    }

    static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    static String sha256(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    private static List<Path> files(Path root) throws IOException {
        if (!Files.exists(root)) {
            return List.of();
        }
        try (Stream<Path> s = Files.walk(root)) {
            return s.filter(Files::isRegularFile).sorted().toList();
        }
    }

    private Path repo(String name, String requires) throws IOException {
        Path r = tmp.resolve(name);
        Files.createDirectories(r.resolve(".hg"));
        Files.writeString(r.resolve(".hg/requires"), requires, StandardCharsets.ISO_8859_1);
        if (requires.contains("store\n")) {
            Files.createDirectories(r.resolve(".hg/store"));
        }
        return r;
    }

    // ---- 위치 ----

    @Test
    void locationWithStore() throws Exception {
        Path r = repo("a", "revlogv1\nstore\nfncache\ndotencode\n");
        String oid = "ab" + "c".repeat(62);
        assertThat(LfsObjectDir.of(RepoLayout.open(r)).path(oid))
                .isEqualTo(r.resolve(".hg/store/lfs/objects/ab").resolve("c".repeat(62)));
    }

    @Test
    void locationWithoutStoreUsesHgFolder() throws Exception {
        Path r = repo("old", "revlogv1\n");
        String oid = "01" + "2".repeat(62);
        assertThat(LfsObjectDir.of(RepoLayout.open(r)).path(oid))
                .isEqualTo(r.resolve(".hg/lfs/objects/01").resolve("2".repeat(62)));
    }

    @Test
    void shareUsesSourceStore() throws Exception {
        Path src = repo("src", "revlogv1\nstore\n");
        Path share = repo("share", "revlogv1\nshared\nstore\n");
        Files.writeString(share.resolve(".hg/sharedpath"), src.resolve(".hg").toString(), StandardCharsets.ISO_8859_1);
        String oid = "ff" + "e".repeat(62);
        assertThat(LfsObjectDir.of(RepoLayout.open(share)).path(oid))
                .isEqualTo(src.resolve(".hg/store/lfs/objects/ff").resolve("e".repeat(62)));
    }

    /** C3(S09 G-1 대 S11 C-6): share 에서 largefiles 객체도 원본의 {@code .hg/largefiles} 에서 찾는다(실제 hg 관찰: share 에서 cat 이 원본의 객체를 읽는다). */
    @Test
    void largefilesOfAShareLiveInTheSourceHgFolder() throws Exception {
        Path src = repo("lsrc", "revlogv1\nstore\n");
        Path share = repo("lshare", "revlogv1\nshared\nstore\n");
        Files.writeString(share.resolve(".hg/sharedpath"), src.resolve(".hg").toString(), StandardCharsets.ISO_8859_1);
        String sha = "f572d396fae9206628714fb2ce00f72e94f2258f";
        assertThat(LargefileDir.of(RepoLayout.open(share)).path(sha)).isEqualTo(src.resolve(".hg/largefiles").resolve(sha));
        assertThat(LargefileDir.of(RepoLayout.open(src)).path(sha)).isEqualTo(src.resolve(".hg/largefiles").resolve(sha));
    }

    @Test
    void oidShapeIsCheckedBeforeAnyPathIsBuilt() {
        LfsObjectDir dir = LfsObjectDir.at(tmp.resolve("objs"));
        for (String bad : new String[] {"", "a".repeat(63), "a".repeat(65), "A".repeat(64), "g".repeat(64),
                "../" + "a".repeat(61), "a/" + "a".repeat(62), "a".repeat(62) + "/.", "a".repeat(63) + "\0"}) {
            assertThatThrownBy(() -> dir.path(bad)).as(bad).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> dir.check(bad)).as(bad).isInstanceOf(IllegalArgumentException.class);
        }
    }

    // ---- 놓기 ----

    @Test
    void putStoresVerifiedContentUnderFanoutName() throws Exception {
        LfsObjectDir dir = LfsObjectDir.at(tmp.resolve("objs"));
        byte[] data = b("hello large file\n");
        String oid = sha256(data);
        LfsObjectDir.PutResult r = dir.put(oid, new ByteArrayInputStream(data), data.length, -1);
        assertThat(r.created()).isTrue();
        assertThat(r.length()).isEqualTo(data.length);
        assertThat(Files.readAllBytes(tmp.resolve("objs").resolve(oid.substring(0, 2)).resolve(oid.substring(2)))).isEqualTo(data);
        assertThat(dir.check(oid)).isEqualTo(ObjectState.OK);
        assertThat(dir.length(oid)).isEqualTo(data.length);
        assertThat(files(tmp.resolve("objs"))).hasSize(1);
    }

    @Test
    void emptyObjectIsAnObject() throws Exception {
        LfsObjectDir dir = LfsObjectDir.at(tmp.resolve("objs"));
        String oid = sha256(new byte[0]);
        assertThat(oid).isEqualTo("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855");
        assertThat(dir.put(oid, new ByteArrayInputStream(new byte[0]), 0, -1).created()).isTrue();
        assertThat(dir.check(oid)).isEqualTo(ObjectState.OK);
        assertThat(dir.length(oid)).isZero();
    }

    @Test
    void putFileModeIsLikeAnOrdinaryNewFile() throws Exception {
        LfsObjectDir dir = LfsObjectDir.at(tmp.resolve("objs"));
        byte[] data = b("mode");
        dir.put(sha256(data), new ByteArrayInputStream(data), -1, -1);
        Path ordinary = Files.write(tmp.resolve("ordinary"), data);
        Path stored = files(tmp.resolve("objs")).get(0);
        assertThat(Files.getPosixFilePermissions(stored)).isEqualTo(Files.getPosixFilePermissions(ordinary));
    }

    @Test
    void wrongContentStoresNothingAndLeavesNoTempFile() throws Exception {
        LfsObjectDir dir = LfsObjectDir.at(tmp.resolve("objs"));
        String oid = sha256(b("expected"));
        assertThatThrownBy(() -> dir.put(oid, new ByteArrayInputStream(b("different")), -1, -1))
                .isInstanceOfSatisfying(ObjectStoreException.class, e -> assertThat(e.reason()).isEqualTo(ObjectStoreException.Reason.MISMATCH));
        assertThat(files(tmp.resolve("objs"))).isEmpty();
        assertThat(dir.check(oid)).isEqualTo(ObjectState.ABSENT);
    }

    @Test
    void wrongContentKeepsExistingObjectUntouched() throws Exception {
        LfsObjectDir dir = LfsObjectDir.at(tmp.resolve("objs"));
        byte[] data = b("kept");
        String oid = sha256(data);
        dir.put(oid, new ByteArrayInputStream(data), -1, -1);
        Path f = dir.path(oid);
        Object key = Files.readAttributes(f, "unix:ino").get("ino");
        assertThatThrownBy(() -> dir.put(oid, new ByteArrayInputStream(b("other")), -1, -1)).isInstanceOf(ObjectStoreException.class);
        assertThat(Files.readAllBytes(f)).isEqualTo(data);
        assertThat(Files.readAttributes(f, "unix:ino").get("ino")).isEqualTo(key);
        assertThat(files(tmp.resolve("objs"))).hasSize(1);
    }

    @Test
    void correctBodyRepairsCorruptExistingObject() throws Exception {
        LfsObjectDir dir = LfsObjectDir.at(tmp.resolve("objs"));
        byte[] data = b("repair me");
        String oid = sha256(data);
        Files.createDirectories(dir.path(oid).getParent());
        Files.write(dir.path(oid), b("damaged"));
        assertThat(dir.check(oid)).isEqualTo(ObjectState.CORRUPT);
        LfsObjectDir.PutResult r = dir.put(oid, new ByteArrayInputStream(data), -1, -1);
        assertThat(r.created()).isFalse();
        assertThat(dir.check(oid)).isEqualTo(ObjectState.OK);
        assertThat(files(tmp.resolve("objs"))).hasSize(1);
    }

    @Test
    void replacingNeverEditsTheOldFileInPlace() throws Exception {
        // 하드 링크로 나눠 가진 다른 저장소의 파일이 바뀌지 않아야 한다(L-4, S01 F-98)
        LfsObjectDir dir = LfsObjectDir.at(tmp.resolve("objs"));
        byte[] data = b("shared by link");
        String oid = sha256(data);
        Files.createDirectories(dir.path(oid).getParent());
        Files.write(dir.path(oid), b("damaged"));
        Path other = tmp.resolve("other-link");
        Files.createLink(other, dir.path(oid));
        dir.put(oid, new ByteArrayInputStream(data), -1, -1);
        assertThat(Files.readAllBytes(other)).isEqualTo(b("damaged"));
        assertThat(Files.readAllBytes(dir.path(oid))).isEqualTo(data);
    }

    @Test
    void shortBodyAgainstDeclaredLengthIsRejected() throws Exception {
        LfsObjectDir dir = LfsObjectDir.at(tmp.resolve("objs"));
        byte[] data = b("0123456789");
        String oid = sha256(data);
        assertThatThrownBy(() -> dir.put(oid, new ByteArrayInputStream(b("01234")), 10, -1)).isInstanceOf(ObjectStoreException.class);
        assertThat(files(tmp.resolve("objs"))).isEmpty();
    }

    @Test
    void readsOnlyTheDeclaredLength() throws Exception {
        LfsObjectDir dir = LfsObjectDir.at(tmp.resolve("objs"));
        byte[] first = b("01234");
        ByteArrayInputStream in = new ByteArrayInputStream(b("01234ABCDE"));
        assertThat(dir.put(sha256(first), in, 5, -1).length()).isEqualTo(5);
        assertThat(in.available()).isEqualTo(5);
    }

    /** 길이 {@code n} 의 0 바이트를 흘려 주고 읽은 양을 센다. */
    private static final class Zeros extends InputStream {
        final long total;
        long served;

        Zeros(long total) {
            this.total = total;
        }

        @Override
        public int read() {
            return served++ < total ? 0 : -1;
        }

        @Override
        public int read(byte[] buf, int off, int len) {
            if (served >= total) {
                return -1;
            }
            int n = (int) Math.min(len, total - served);
            java.util.Arrays.fill(buf, off, off + n, (byte) 0);
            served += n;
            return n;
        }
    }

    @Test
    void sizeLimitStopsReadingAndLeavesNothing() throws Exception {
        LfsObjectDir dir = LfsObjectDir.at(tmp.resolve("objs"));
        Zeros body = new Zeros(1L << 30);
        assertThatThrownBy(() -> dir.put("a".repeat(64), body, -1, 1 << 20))
                .isInstanceOfSatisfying(ObjectStoreException.class, e -> assertThat(e.reason()).isEqualTo(ObjectStoreException.Reason.TOO_LARGE));
        assertThat(body.served).isLessThan(4L << 20);
        assertThat(files(tmp.resolve("objs"))).isEmpty();
    }

    @Test
    void declaredLengthOverTheLimitIsRejectedWithoutReading() throws Exception {
        LfsObjectDir dir = LfsObjectDir.at(tmp.resolve("objs"));
        Zeros body = new Zeros(100);
        assertThatThrownBy(() -> dir.put("a".repeat(64), body, 100, 10))
                .isInstanceOfSatisfying(ObjectStoreException.class, e -> assertThat(e.reason()).isEqualTo(ObjectStoreException.Reason.TOO_LARGE));
        assertThat(body.served).isZero();
    }

    @Test
    void underTheLimitPasses() throws Exception {
        LfsObjectDir dir = LfsObjectDir.at(tmp.resolve("objs"));
        byte[] data = b("small");
        assertThat(dir.put(sha256(data), new ByteArrayInputStream(data), -1, data.length).created()).isTrue();
    }

    @Test
    void inProgressTempFileIsNotObjectShapedAndNotAnObject() throws Exception {
        LfsObjectDir dir = LfsObjectDir.at(tmp.resolve("objs"));
        byte[] data = b("slow upload");
        String oid = sha256(data);
        List<String> seenNames = new ArrayList<>();
        List<ObjectState> seenStates = new ArrayList<>();
        InputStream slow = new InputStream() {
            int pos;
            boolean probed;

            @Override
            public int read() throws IOException {
                if (pos == 5 && !probed) {
                    probed = true;
                    try (Stream<Path> s = Files.walk(tmp.resolve("objs"))) {
                        s.filter(Files::isRegularFile).forEach(p -> seenNames.add(p.getFileName().toString()));
                    }
                    seenStates.add(dir.check(oid));
                }
                return pos < data.length ? data[pos++] & 0xff : -1;
            }
        };
        dir.put(oid, slow, data.length, -1);
        // 임시 파일과 주인의 표지(L-4a)
        assertThat(seenNames).hasSize(2).allSatisfy(n -> assertThat(n).doesNotMatch("[0-9a-f]{62}"));
        assertThat(seenStates).containsExactly(ObjectState.ABSENT);
    }

    @Test
    void leftoverTempFileIsNotAnObjectAndDoesNotBlockUpload() throws Exception {
        LfsObjectDir dir = LfsObjectDir.at(tmp.resolve("objs"));
        byte[] data = b("after a crash");
        String oid = sha256(data);
        Files.createDirectories(dir.path(oid).getParent());
        Files.write(dir.path(oid).getParent().resolve("tmp-left-by-a-crash"), b("partial"));
        assertThat(dir.check(oid)).isEqualTo(ObjectState.ABSENT);
        assertThat(dir.put(oid, new ByteArrayInputStream(data), -1, -1).created()).isTrue();
        assertThat(dir.check(oid)).isEqualTo(ObjectState.OK);
    }

    @Test
    void concurrentPutsOfTheSameObjectDoNotHurtEachOther() throws Exception {
        LfsObjectDir dir = LfsObjectDir.at(tmp.resolve("objs"));
        byte[] data = new byte[300_000];
        new java.util.Random(7).nextBytes(data);
        String oid = sha256(data);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Future<LfsObjectDir.PutResult>> fs = new ArrayList<>();
            for (int i = 0; i < 16; i++) {
                fs.add(pool.submit(() -> dir.put(oid, new ByteArrayInputStream(data), data.length, -1)));
            }
            int created = 0;
            for (Future<LfsObjectDir.PutResult> f : fs) {
                if (f.get().created()) {
                    created++;
                }
            }
            assertThat(created).isBetween(1, 16);
        } finally {
            pool.shutdownNow();
        }
        assertThat(dir.check(oid)).isEqualTo(ObjectState.OK);
        assertThat(files(tmp.resolve("objs"))).hasSize(1);
    }

    /** 본문을 읽는 순간 모두 모일 때까지 멈추게 해, 같은 oid 의 놓기가 확실히 겹치게 한다. */
    private static InputStream gated(byte[] data, java.util.concurrent.CyclicBarrier gate) {
        return new InputStream() {
            private final ByteArrayInputStream in = new ByteArrayInputStream(data);
            private boolean waited;

            @Override
            public int read() throws IOException {
                return in.read();
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                if (!waited) {
                    waited = true;
                    try {
                        gate.await(10, java.util.concurrent.TimeUnit.SECONDS);
                    } catch (Exception e) {
                        throw new IOException(e);
                    }
                }
                return in.read(b, off, len);
            }
        };
    }

    /** 71번 (e): 같은 oid 의 동시 PUT 에서 새로 만든 것은 정확히 하나만 created(201)이고 나머지는 이미 있음(200)이다. */
    @Test
    void ofConcurrentPutsOfANewObjectExactlyOneCreatesIt() throws Exception {
        for (int round = 0; round < 5; round++) {
            LfsObjectDir dir = LfsObjectDir.at(tmp.resolve("race" + round));
            byte[] data = b("race " + round);
            String oid = sha256(data);
            int n = 6;
            java.util.concurrent.CyclicBarrier gate = new java.util.concurrent.CyclicBarrier(n);
            ExecutorService pool = Executors.newFixedThreadPool(n);
            try {
                List<Future<LfsObjectDir.PutResult>> fs = new ArrayList<>();
                for (int i = 0; i < n; i++) {
                    fs.add(pool.submit(() -> dir.put(oid, gated(data, gate), data.length, -1)));
                }
                int created = 0;
                for (Future<LfsObjectDir.PutResult> f : fs) {
                    if (f.get().created()) {
                        created++;
                    }
                }
                assertThat(created).as("round %d", round).isEqualTo(1);
            } finally {
                pool.shutdownNow();
            }
            assertThat(files(tmp.resolve("race" + round))).hasSize(1);
        }
    }

    /** 71번 (f): 해시가 틀린 PUT 이 빈 앞 2자 폴더를 남기지 않는다(성공한 놓기 곁의 폴더는 그대로). */
    @Test
    void aFailedPutLeavesNoEmptyFanoutFolder() throws Exception {
        LfsObjectDir dir = LfsObjectDir.at(tmp.resolve("objs"));
        String oid = sha256(b("expected"));
        assertThatThrownBy(() -> dir.put(oid, new ByteArrayInputStream(b("different")), -1, -1)).isInstanceOf(ObjectStoreException.class);
        assertThat(dir.path(oid).getParent()).doesNotExist();
        assertThatThrownBy(() -> dir.put(oid, new ByteArrayInputStream(b("exp")), 100, -1)).isInstanceOf(ObjectStoreException.class);
        assertThat(dir.path(oid).getParent()).doesNotExist();
        // 같은 폴더에 다른 객체가 있으면 폴더는 남는다
        byte[] other = b("neighbour");
        String oo = sha256(other);
        dir.put(oo, new ByteArrayInputStream(other), -1, -1);
        assertThat(dir.path(oo).getParent()).isDirectory();
    }

    /** 폴더 정리와 다른 요청의 폴더 만들기가 겹쳐도 놓기가 실패하지 않는다(정리는 비어 있을 때만). */
    @Test
    void failedAndSuccessfulPutsInTheSameFanoutFolderDoNotDisturbEachOther() throws Exception {
        LfsObjectDir dir = LfsObjectDir.at(tmp.resolve("objs"));
        byte[] good = b("A good body");
        String prefix = sha256(good).substring(0, 2);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<?>> fs = new ArrayList<>();
            for (int i = 0; i < 200; i++) {
                final int k = i;
                fs.add(pool.submit(() -> {
                    byte[] d = b("A good body " + k);
                    String oid = sha256(d);
                    // 같은 앞 2자를 갖는 이름은 찾기 어려우므로 틀린 쪽은 임의의 이름에 틀린 내용을 올린다
                    try {
                        dir.put(oid, new ByteArrayInputStream(b("wrong " + k)), -1, -1);
                    } catch (ObjectStoreException expected) {
                        // 거절은 정상
                    }
                    dir.put(oid, new ByteArrayInputStream(d), -1, -1);
                    return null;
                }));
            }
            for (Future<?> f : fs) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(files(tmp.resolve("objs"))).hasSize(200);
        assertThat(prefix).hasSize(2);
    }

    @Test
    void checkStates() throws Exception {
        LfsObjectDir dir = LfsObjectDir.at(tmp.resolve("objs"));
        byte[] data = b("state");
        String oid = sha256(data);
        assertThat(dir.check(oid)).isEqualTo(ObjectState.ABSENT);
        assertThat(dir.length(oid)).isEqualTo(-1);
        dir.put(oid, new ByteArrayInputStream(data), -1, -1);
        assertThat(dir.check(oid)).isEqualTo(ObjectState.OK);
        Files.write(dir.path(oid), b("stat"));
        assertThat(dir.check(oid)).isEqualTo(ObjectState.CORRUPT);
    }

    // ---- 다른 폴더의 객체 가져오기(fork, 로컬 pull; L-48) ----

    @Test
    void adoptHardLinksAVerifiedObject() throws Exception {
        LfsObjectDir from = LfsObjectDir.at(tmp.resolve("from"));
        LfsObjectDir to = LfsObjectDir.at(tmp.resolve("to"));
        byte[] data = b("fork me");
        String oid = sha256(data);
        from.put(oid, new ByteArrayInputStream(data), -1, -1);
        assertThat(to.adopt(from.path(oid), oid, data.length)).isEqualTo(LfsObjectDir.Adopted.LINKED);
        assertThat((Integer) Files.getAttribute(to.path(oid), "unix:nlink")).isEqualTo(2);
        assertThat(to.check(oid)).isEqualTo(ObjectState.OK);
        assertThat(to.adopt(from.path(oid), oid, data.length)).isEqualTo(LfsObjectDir.Adopted.ALREADY_PRESENT);
        assertThat(files(tmp.resolve("to"))).hasSize(1);
    }

    @Test
    void adoptRefusesASourceThatDoesNotMatch() throws Exception {
        LfsObjectDir from = LfsObjectDir.at(tmp.resolve("from"));
        LfsObjectDir to = LfsObjectDir.at(tmp.resolve("to"));
        String oid = sha256(b("real"));
        Files.createDirectories(from.path(oid).getParent());
        Files.write(from.path(oid), b("fake"));
        assertThatThrownBy(() -> to.adopt(from.path(oid), oid, -1)).isInstanceOf(ObjectStoreException.class);
        assertThat(files(tmp.resolve("to"))).isEmpty();
    }

    @Test
    void adoptRefusesAWrongDeclaredLength() throws Exception {
        LfsObjectDir from = LfsObjectDir.at(tmp.resolve("from"));
        LfsObjectDir to = LfsObjectDir.at(tmp.resolve("to"));
        byte[] data = b("length");
        String oid = sha256(data);
        from.put(oid, new ByteArrayInputStream(data), -1, -1);
        assertThatThrownBy(() -> to.adopt(from.path(oid), oid, data.length + 1)).isInstanceOf(ObjectStoreException.class);
        assertThat(files(tmp.resolve("to"))).isEmpty();
    }

    @Test
    void adoptMissingSourceFails() {
        LfsObjectDir to = LfsObjectDir.at(tmp.resolve("to"));
        assertThatThrownBy(() -> to.adopt(tmp.resolve("nothing"), "a".repeat(64), -1)).isInstanceOf(NoSuchFileException.class);
    }

    @Test
    void adoptReplacesCorruptExistingObject() throws Exception {
        LfsObjectDir from = LfsObjectDir.at(tmp.resolve("from"));
        LfsObjectDir to = LfsObjectDir.at(tmp.resolve("to"));
        byte[] data = b("good");
        String oid = sha256(data);
        from.put(oid, new ByteArrayInputStream(data), -1, -1);
        Files.createDirectories(to.path(oid).getParent());
        Files.write(to.path(oid), b("bad"));
        assertThat(to.adopt(from.path(oid), oid, -1)).isNotEqualTo(LfsObjectDir.Adopted.ALREADY_PRESENT);
        assertThat(to.check(oid)).isEqualTo(ObjectState.OK);
    }

    @Test
    void repositoryInfoReportsTheSameObjectFolderForEveryLayout() throws Exception {
        io.github.search5.hg4j.HgEnvironment env = io.github.search5.hg4j.HgEnvironment.builder().build();
        Path withStore = repo("a", "revlogv1\nstore\nlfs\n");
        Path old = repo("old", "revlogv1\nlfs\n");
        Path src = repo("src", "revlogv1\nstore\nlfs\n");
        Path share = repo("share", "revlogv1\nshared\nstore\nlfs\n");
        Files.writeString(share.resolve(".hg/sharedpath"), src.resolve(".hg").toString(), StandardCharsets.ISO_8859_1);
        for (Path r : new Path[] {withStore, old, share}) {
            assertThat(io.github.search5.hg4j.api.Hg.inspect(r, env).lfsObjectsDir())
                    .isEqualTo(LfsObjectDir.of(RepoLayout.open(r)).root());
        }
        assertThat(LfsObjectDir.of(RepoLayout.open(old)).root()).isEqualTo(old.resolve(".hg/lfs/objects"));
        assertThat(LfsObjectDir.of(RepoLayout.open(share)).root()).isEqualTo(src.resolve(".hg/store/lfs/objects"));
    }

    // ---- 이름을 모르는 새 내용(커밋이 만드는 개정; L-9, L-55, L-56) ----

    @Test
    void storeNamesTheContentAfterReadingItOnce() throws Exception {
        LfsObjectDir dir = LfsObjectDir.at(tmp.resolve("objs"));
        byte[] data = b("new content made by a commit\n");
        LfsObjectDir.Stored s = dir.store(new ByteArrayInputStream(data), -1);
        assertThat(s.name()).isEqualTo(sha256(data));
        assertThat(s.size()).isEqualTo(data.length);
        assertThat(s.containsNul()).isFalse();
        assertThat(s.created()).isTrue();
        assertThat(Files.readAllBytes(dir.path(s.name()))).isEqualTo(data);
        assertThat(files(tmp.resolve("objs"))).hasSize(1);
    }

    @Test
    void storeReportsNulBytesAnywhereInTheContent() throws Exception {
        LfsObjectDir dir = LfsObjectDir.at(tmp.resolve("objs"));
        byte[] big = new byte[300_000];
        big[big.length - 1] = 0;
        java.util.Arrays.fill(big, 0, big.length - 1, (byte) 'x');
        assertThat(dir.store(new ByteArrayInputStream(big), -1).containsNul()).isTrue();
        assertThat(dir.store(new ByteArrayInputStream(b("plain")), -1).containsNul()).isFalse();
        assertThat(dir.store(new ByteArrayInputStream(new byte[0]), -1).containsNul()).isFalse();
    }

    @Test
    void storingTheSameContentAgainKeepsTheExistingFile() throws Exception {
        LfsObjectDir dir = LfsObjectDir.at(tmp.resolve("objs"));
        byte[] data = b("twice");
        LfsObjectDir.Stored first = dir.store(new ByteArrayInputStream(data), -1);
        Object key = Files.readAttributes(dir.path(first.name()), "unix:ino").get("ino");
        LfsObjectDir.Stored second = dir.store(new ByteArrayInputStream(data), -1);
        assertThat(second.created()).isFalse();
        assertThat(Files.readAttributes(dir.path(first.name()), "unix:ino").get("ino")).isEqualTo(key);
        assertThat(files(tmp.resolve("objs"))).hasSize(1);
    }

    @Test
    void storeReplacesACorruptObjectOfTheSameName() throws Exception {
        LfsObjectDir dir = LfsObjectDir.at(tmp.resolve("objs"));
        byte[] data = b("heal me");
        String oid = sha256(data);
        Files.createDirectories(dir.path(oid).getParent());
        Files.write(dir.path(oid), b("broken"));
        dir.store(new ByteArrayInputStream(data), -1);
        assertThat(dir.check(oid)).isEqualTo(ObjectState.OK);
    }

    @Test
    void storeSizeLimitLeavesNothing() throws Exception {
        LfsObjectDir dir = LfsObjectDir.at(tmp.resolve("objs"));
        assertThatThrownBy(() -> dir.store(new ByteArrayInputStream(new byte[1000]), 10)).isInstanceOf(ObjectStoreException.class);
        assertThat(files(tmp.resolve("objs"))).isEmpty();
    }

    @Test
    void storeFailureWhileReadingLeavesNothing() throws Exception {
        LfsObjectDir dir = LfsObjectDir.at(tmp.resolve("objs"));
        InputStream failing = new InputStream() {
            int n;

            @Override
            public int read() throws IOException {
                throw new IOException("boom");
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                if (n++ == 0) {
                    return 5;
                }
                throw new IOException("boom");
            }
        };
        assertThatThrownBy(() -> dir.store(failing, -1)).isInstanceOf(IOException.class).hasMessage("boom");
        assertThat(files(tmp.resolve("objs"))).isEmpty();
    }

    @Test
    void measureWritesNothingAtAllNotEvenTheFolder() throws Exception {
        LfsObjectDir dir = LfsObjectDir.at(tmp.resolve("objs"));
        byte[] data = b("dry run");
        LfsObjectDir.Stored s = dir.measure(new ByteArrayInputStream(data));
        assertThat(s.name()).isEqualTo(sha256(data));
        assertThat(s.size()).isEqualTo(data.length);
        assertThat(s.created()).isFalse();
        assertThat(Files.exists(tmp.resolve("objs"))).isFalse();
    }

    @Test
    void largefileDirStoresBySha1() throws Exception {
        LargefileDir dir = LargefileDir.at(tmp.resolve("largefiles"));
        byte[] data = b("large file content");
        LargefileDir.Stored s = dir.store(new ByteArrayInputStream(data), -1);
        assertThat(s.name()).isEqualTo(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(data)));
        assertThat(Files.readAllBytes(tmp.resolve("largefiles").resolve(s.name()))).isEqualTo(data);
        assertThat(files(tmp.resolve("largefiles"))).hasSize(1);
    }
}
