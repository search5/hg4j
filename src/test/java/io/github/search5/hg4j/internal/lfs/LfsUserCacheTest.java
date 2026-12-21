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

import io.github.search5.hg4j.errors.HgErrorKind;
import io.github.search5.hg4j.internal.config.ConfigSet;
import io.github.search5.hg4j.internal.config.EffectiveConfig;
import io.github.search5.hg4j.internal.error.RepoFormatException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/** S09 L-5, L-5a: 사용자 캐시는 서버 기본 끔이고, 켜도 읽기는 저장소에 아무것도 쓰지 않는다. */
class LfsUserCacheTest {
    private Path tmp;

    @BeforeEach
    void setUp() throws IOException {
        tmp = SafeFiles.newTempDir("s09-cache-");
    }

    @AfterEach
    void tearDown() throws IOException {
        SafeFiles.deleteTree(tmp);
    }

    private static EffectiveConfig config(String... kv) {
        ConfigSet c = new ConfigSet();
        for (int i = 0; i < kv.length; i += 3) {
            c.set(kv[i], kv[i + 1], kv[i + 2]);
        }
        return new EffectiveConfig(c, Map.of());
    }

    @Test
    void offByDefault() throws Exception {
        assertThat(LfsObjectDir.userCache(config(), Map.of("HOME", tmp.toString()))).isNull();
    }

    @Test
    void explicitTrueStaysOffEvenWithAPath() throws Exception {
        EffectiveConfig c = config("experimental", "lfs.disableusercache", "true", "lfs", "usercache", tmp.resolve("c").toString());
        assertThat(LfsObjectDir.userCache(c, Map.of())).isNull();
    }

    @Test
    void enabledByExplicitFalseWithConfiguredFolder() throws Exception {
        EffectiveConfig c = config("experimental", "lfs.disableusercache", "false", "lfs", "usercache", tmp.resolve("c").toString());
        assertThat(LfsObjectDir.userCache(c, Map.of()).root()).isEqualTo(tmp.resolve("c"));
    }

    @Test
    void defaultFolderFollowsXdgThenHome() throws Exception {
        EffectiveConfig c = config("experimental", "lfs.disableusercache", "false");
        assertThat(LfsObjectDir.userCache(c, Map.of("XDG_CACHE_HOME", "/x/cache", "HOME", "/h")).root()).isEqualTo(Path.of("/x/cache/lfs"));
        assertThat(LfsObjectDir.userCache(c, Map.of("HOME", "/h")).root()).isEqualTo(Path.of("/h/.cache/lfs"));
        assertThat(LfsObjectDir.userCache(c, Map.of())).isNull();
    }

    @Test
    void notABooleanIsAConfigError() {
        EffectiveConfig c = config("experimental", "lfs.disableusercache", "perhaps");
        assertThatThrownBy(() -> LfsObjectDir.userCache(c, Map.of()))
                .isInstanceOfSatisfying(RepoFormatException.class, e -> assertThat(e.kind()).isEqualTo(HgErrorKind.CONFIG));
    }

    /** 실제 hg 관찰(7.2): 앞의 ~ 만 HOME 으로 확장하고, 상대 경로와 빈 값은 사용자 캐시를 쓰지 않는다. */
    @Test
    void usercacheValueExpandsTildeAndRejectsRelativeAndEmpty() throws Exception {
        Map<String, String> env = Map.of("HOME", "/h", "XDG_CACHE_HOME", "/x");
        EffectiveConfig tilde = config("experimental", "lfs.disableusercache", "false", "lfs", "usercache", "~/uc");
        assertThat(LfsObjectDir.userCache(tilde, env).root()).isEqualTo(Path.of("/h/uc"));
        EffectiveConfig bare = config("experimental", "lfs.disableusercache", "false", "lfs", "usercache", "~");
        assertThat(LfsObjectDir.userCache(bare, env).root()).isEqualTo(Path.of("/h"));
        for (String v : new String[] {"rel/uc", "", "$FOO/uc", "~nobody/uc", "./uc"}) {
            EffectiveConfig c = config("experimental", "lfs.disableusercache", "false", "lfs", "usercache", v);
            assertThat(LfsObjectDir.userCache(c, env)).as("usercache=[%s]", v).isNull();
        }
        assertThat(LfsObjectDir.userCache(tilde, Map.of())).as("HOME 없음").isNull();
    }

    @Test
    void largefilesUsercacheFollowsTheSameValueRules() {
        Map<String, String> env = Map.of("HOME", "/h");
        assertThat(LargefileDir.userCache(config("largefiles", "usercache", "~/lc"), env).root()).isEqualTo(Path.of("/h/lc"));
        for (String v : new String[] {"rel/lc", "", "$FOO/lc"}) {
            assertThat(LargefileDir.userCache(config("largefiles", "usercache", v), env)).as("usercache=[%s]", v).isNull();
        }
        assertThat(LargefileDir.userCache(config("largefiles", "usercache", "/abs/lc"), Map.of()).root()).isEqualTo(Path.of("/abs/lc"));
    }

    private Map<Path, String> snapshot(Path root) throws IOException {
        Map<Path, String> m = new TreeMap<>();
        if (!Files.exists(root)) {
            return m;
        }
        try (Stream<Path> s = Files.walk(root)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                m.put(root.relativize(p), Files.isDirectory(p) ? "d " + Files.getLastModifiedTime(p).toMillis()
                        : "f " + Files.size(p) + " " + Files.getLastModifiedTime(p).toMillis());
            }
        }
        return m;
    }

    @Test
    void cacheOnlyObjectIsFoundWithoutTouchingTheRepository() throws Exception {
        LfsObjectDir repo = LfsObjectDir.at(tmp.resolve("repo-objs"));
        LfsObjectDir cache = LfsObjectDir.at(tmp.resolve("cache"));
        Files.createDirectories(repo.root());
        byte[] data = LfsObjectDirTest.b("only in the cache");
        String oid = LfsObjectDirTest.sha256(data);
        cache.put(oid, new ByteArrayInputStream(data), -1, -1);
        Map<Path, String> before = snapshot(repo.root());
        LfsObjectDir.Located at = LfsObjectDir.locate(repo, cache, oid);
        assertThat(at.state()).isEqualTo(ObjectState.OK);
        assertThat(at.fromCache()).isTrue();
        assertThat(at.file()).isEqualTo(cache.path(oid));
        assertThat(snapshot(repo.root())).isEqualTo(before);
    }

    @Test
    void repositoryObjectWinsAndCorruptCacheOnlyObjectIsCorrupt() throws Exception {
        LfsObjectDir repo = LfsObjectDir.at(tmp.resolve("repo-objs"));
        LfsObjectDir cache = LfsObjectDir.at(tmp.resolve("cache"));
        byte[] data = LfsObjectDirTest.b("content");
        String oid = LfsObjectDirTest.sha256(data);
        repo.put(oid, new ByteArrayInputStream(data), -1, -1);
        cache.put(oid, new ByteArrayInputStream(data), -1, -1);
        assertThat(LfsObjectDir.locate(repo, cache, oid).fromCache()).isFalse();

        // 저장소가 없고 캐시만 손상: 422 의 경우(L-5)
        String other = LfsObjectDirTest.sha256(LfsObjectDirTest.b("other"));
        Files.createDirectories(cache.path(other).getParent());
        Files.write(cache.path(other), LfsObjectDirTest.b("broken"));
        LfsObjectDir.Located bad = LfsObjectDir.locate(repo, cache, other);
        assertThat(bad.state()).isEqualTo(ObjectState.CORRUPT);
        assertThat(bad.fromCache()).isTrue();
        assertThat(repo.check(other)).isEqualTo(ObjectState.ABSENT);
    }

    @Test
    void corruptRepositoryObjectIsNotHiddenByAGoodCacheCopy() throws Exception {
        LfsObjectDir repo = LfsObjectDir.at(tmp.resolve("repo-objs"));
        LfsObjectDir cache = LfsObjectDir.at(tmp.resolve("cache"));
        byte[] data = LfsObjectDirTest.b("content");
        String oid = LfsObjectDirTest.sha256(data);
        cache.put(oid, new ByteArrayInputStream(data), -1, -1);
        Files.createDirectories(repo.path(oid).getParent());
        Files.write(repo.path(oid), LfsObjectDirTest.b("damaged"));
        LfsObjectDir.Located at = LfsObjectDir.locate(repo, cache, oid);
        assertThat(at.state()).isEqualTo(ObjectState.CORRUPT);
        assertThat(at.fromCache()).isFalse();
    }

    @Test
    void withoutACacheOnlyTheRepositoryIsSeen() throws Exception {
        LfsObjectDir repo = LfsObjectDir.at(tmp.resolve("repo-objs"));
        LfsObjectDir.Located at = LfsObjectDir.locate(repo, null, "a".repeat(64));
        assertThat(at.state()).isEqualTo(ObjectState.ABSENT);
        assertThat(at.fromCache()).isFalse();
    }

    @Test
    void anotherRepositoryObjectIsNotReachableThroughACacheThatIsOff() throws Exception {
        // 설정 없는 서버: 캐시 폴더에 객체가 있어도 저장소 쪽만 본다(D-14)
        Path cacheDir = tmp.resolve("home/.cache/lfs");
        LfsObjectDir cache = LfsObjectDir.at(cacheDir);
        byte[] data = LfsObjectDirTest.b("project A only");
        String oid = LfsObjectDirTest.sha256(data);
        cache.put(oid, new ByteArrayInputStream(data), -1, -1);
        LfsObjectDir repo = LfsObjectDir.at(tmp.resolve("repo-objs"));
        LfsObjectDir off = LfsObjectDir.userCache(config(), new HashMap<>(Map.of("HOME", tmp.resolve("home").toString())));
        assertThat(LfsObjectDir.locate(repo, off, oid).state()).isEqualTo(ObjectState.ABSENT);
    }

    @Test
    void anObjectPlacedInTheRepositoryIsMirroredToTheCacheByLinkAndNotAgain() throws Exception {
        LfsObjectDir repo = LfsObjectDir.at(tmp.resolve("repo-objs"));
        LfsObjectDir cache = LfsObjectDir.at(tmp.resolve("cache"));
        byte[] data = LfsObjectDirTest.b("uploaded");
        String oid = LfsObjectDirTest.sha256(data);
        repo.put(oid, new ByteArrayInputStream(data), -1, -1);
        assertThat(cache.adopt(repo.path(oid), oid, data.length)).isEqualTo(LfsObjectDir.Adopted.LINKED);
        assertThat(cache.check(oid)).isEqualTo(ObjectState.OK);
        assertThat(cache.adopt(repo.path(oid), oid, data.length)).isEqualTo(LfsObjectDir.Adopted.ALREADY_PRESENT);
    }

    @Test
    void largefilesCacheIsOffUnlessAFolderIsNamed() throws Exception {
        assertThat(LargefileDir.userCache(config(), Map.of())).isNull();
        assertThat(LargefileDir.userCache(config("largefiles", "usercache", ""), Map.of())).isNull();
        assertThat(LargefileDir.userCache(config("largefiles", "usercache", tmp.resolve("lf").toString()), Map.of()).root())
                .isEqualTo(tmp.resolve("lf"));
    }

    private LfsStore storeWithCache(Path cacheDir) throws Exception {
        Path r = tmp.resolve("srv");
        Files.createDirectories(r.resolve(".hg/store"));
        Files.writeString(r.resolve(".hg/requires"), "revlogv1\nstore\n");
        return LfsStore.of(io.github.search5.hg4j.internal.store.RepoLayout.open(r),
                config("experimental", "lfs.disableusercache", "false", "lfs", "usercache", cacheDir.toString()), Map.of());
    }

    /** R3b3-02(실제 hg 관찰과 같음): 저장소의 객체가 손상이면 캐시의 정상 객체가 있어도 저장소 쪽이 이겨 손상으로 답한다. */
    @Test
    void aCorruptRepositoryObjectIsNotMaskedByAGoodCacheObject() throws Exception {
        Path cacheDir = tmp.resolve("cache");
        LfsStore store = storeWithCache(cacheDir);
        byte[] data = LfsObjectDirTest.b("same name, two copies");
        String oid = LfsObjectDirTest.sha256(data);
        LfsObjectDir.at(cacheDir).put(oid, new ByteArrayInputStream(data), -1, -1);
        Path inRepo = store.repoDir().path(oid);
        Files.createDirectories(inRepo.getParent());
        Files.write(inRepo, LfsObjectDirTest.b("same name, wrong bytes"));
        assertThat(store.state(oid)).isEqualTo(ObjectState.CORRUPT);
        try (LfsStore.Opened o = store.open(oid)) {
            assertThat(o.state()).isEqualTo(ObjectState.CORRUPT);
        }
        // 바르게 다시 올리면 고쳐진다(put-repair)
        assertThat(store.put(oid, new ByteArrayInputStream(data), data.length, -1).created()).isFalse();
        assertThat(store.state(oid)).isEqualTo(ObjectState.OK);
    }

    /** R3b3-03: 캐시 폴더를 만들 수 없어도(자리에 파일이 있음) 놓기는 성공하고 저장소에 객체가 남는다(캐시에 두는 것은 덤). */
    @Test
    void aCacheThatCannotBeWrittenDoesNotFailThePut() throws Exception {
        Path cacheDir = tmp.resolve("cache-is-a-file");
        Files.writeString(cacheDir, "not a folder");
        LfsStore store = storeWithCache(cacheDir);
        byte[] data = LfsObjectDirTest.b("uploaded while the cache is broken");
        String oid = LfsObjectDirTest.sha256(data);
        assertThat(store.put(oid, new ByteArrayInputStream(data), data.length, -1).created()).isTrue();
        assertThat(store.repoDir().check(oid)).isEqualTo(ObjectState.OK);
        assertThat(Files.readString(cacheDir)).isEqualTo("not a folder");
    }

    /** R3b3-08: 객체 자리의 이상한 항목가운데 폴더는 입출력 오류(S09 L-26: hg 는 500)이고, 끊어진 링크와 밖으로 가는 링크는 없음이나 손상으로 읽히며 임시 파일은 객체가 아니다. */
    @Test
    void oddEntriesInTheObjectFolderAreErrorsCorruptOrAbsent() throws Exception {
        LfsStore store = storeWithCache(tmp.resolve("cache"));
        // 객체 이름의 폴더
        String dirOid = LfsObjectDirTest.sha256(LfsObjectDirTest.b("a folder"));
        Files.createDirectories(store.repoDir().path(dirOid));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> store.state(dirOid)).isInstanceOf(java.io.IOException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> store.open(dirOid)).isInstanceOf(java.io.IOException.class);
        // 끊어진 심볼릭 링크
        String linkOid = LfsObjectDirTest.sha256(LfsObjectDirTest.b("a dangling link"));
        Files.createDirectories(store.repoDir().path(linkOid).getParent());
        Files.createSymbolicLink(store.repoDir().path(linkOid), tmp.resolve("nowhere"));
        assertThat(store.state(linkOid)).isNotEqualTo(ObjectState.OK);
        // 저장소 밖 파일로 가는 링크: 내용이 이름의 해시와 같을 때만 객체다(그 밖이면 손상)
        byte[] data = LfsObjectDirTest.b("outside but equal");
        String outOid = LfsObjectDirTest.sha256(data);
        Path outside = tmp.resolve("outside.bin");
        Files.write(outside, LfsObjectDirTest.b("outside and different"));
        Files.createDirectories(store.repoDir().path(outOid).getParent());
        Files.createSymbolicLink(store.repoDir().path(outOid), outside);
        assertThat(store.state(outOid)).isEqualTo(ObjectState.CORRUPT);
        // 임시 파일은 객체로 보지 않는다
        String tmpOid = LfsObjectDirTest.sha256(LfsObjectDirTest.b("only a temp file"));
        Files.createDirectories(store.repoDir().path(tmpOid).getParent());
        Files.write(store.repoDir().path(tmpOid).getParent().resolve("tmp-0123456789abcdef"), LfsObjectDirTest.b("x"));
        assertThat(store.state(tmpOid)).isEqualTo(ObjectState.ABSENT);
    }
}
