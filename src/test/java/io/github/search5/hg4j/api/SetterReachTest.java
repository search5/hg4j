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

import io.github.search5.hg4j.BranchName;
import io.github.search5.hg4j.HgProgressMonitor;
import io.github.search5.hg4j.HgUser;
import io.github.search5.hg4j.NodeId;
import io.github.search5.hg4j.OpenOptions;
import io.github.search5.hg4j.Phase;
import io.github.search5.hg4j.RepoPath;
import io.github.search5.hg4j.RevisionSelector;
import io.github.search5.hg4j.hooks.HgHooks;
import io.github.search5.hg4j.query.DiffLimits;
import io.github.search5.hg4j.query.DiffOptions;
import io.github.search5.hg4j.repo.RepositoryFormat;
import io.github.search5.hg4j.repo.ServerFeatures;
import io.github.search5.hg4j.spi.ContentFilters;
import io.github.search5.hg4j.transport.BundleSpec;
import io.github.search5.hg4j.transport.Credentials;
import io.github.search5.hg4j.write.BookmarkExpectation;
import io.github.search5.hg4j.write.Landing;
import io.github.search5.hg4j.write.ParentSpec;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;
import vectors.Vectors;

/**
 * Guards against setters that no test calls directly. For every command object of {@code Hg}, this test calls each {@code set*}, {@code add*}
 * and {@code include*} method once with a sample argument and checks that it neither throws nor returns anything but the same command object
 * (chaining), i.e. that the setter accepts the value up front rather than leaving a rejection to execution. It does not check the <b>effect</b>
 * (whether the value changes the result). Argument types for which no sample can be built are listed by name in {@link #UNSAMPLED}.
 */
class SetterReachTest {
    private static Hg hg;
    private static Path work;
    /** Argument types for which no sample could be built, so this test cannot call those setters (expected to be empty). */
    private static final List<String> UNSAMPLED = List.of();

    @BeforeAll
    static void open() throws Exception {
        work = SafeFiles.newTempDir("setters");
        hg = Hg.open(Vectors.bundle("S11", "repos.tar.xz").freshCopy("basic").resolve("basic"));
    }

    @AfterAll
    static void close() throws Exception {
        hg.close();
        SafeFiles.deleteTree(work);
    }

    private static Object sample(Class<?> t) {
        NodeId node = NodeId.fromHex("0123456789abcdef0123456789abcdef01234567");
        if (t == boolean.class) return true;
        if (t == int.class) return 1;
        if (t == long.class || t == Long.class) return 1L;
        if (t == String.class) return "x";
        if (t == byte[].class) return new byte[] {1};
        if (t == Duration.class) return Duration.ofSeconds(30);
        if (t == Instant.class) return Instant.EPOCH.plusSeconds(1);
        if (t == OffsetDateTime.class) return OffsetDateTime.parse("2020-01-01T00:00:00Z");
        if (t == Path.class) return work.resolve("p");
        if (t == NodeId.class) return node;
        if (t == BranchName.class) return new BranchName("b");
        if (t == HgUser.class) return new HgUser("u <u@e>");
        if (t == HgProgressMonitor.class) return HgProgressMonitor.NONE;
        if (t == OpenOptions.class) return OpenOptions.defaults();
        if (t == Phase.class) return Phase.DRAFT;
        if (t == RepoPath.class) return RepoPath.of("a");
        if (t == RevisionSelector.class) return new RevisionSelector.Tip();
        if (t == Hg.class) return hg;
        if (t == HgHooks.class) return HgHooks.builder().build();
        if (t == ServerFeatures.class) return ServerFeatures.builder().build();
        if (t == RepositoryFormat.class) return RepositoryFormat.builder().build();
        if (t == ContentFilters.class) return ContentFilters.builder().build();
        if (t == DiffOptions.class) return DiffOptions.defaults();
        if (t == DiffLimits.class) return DiffLimits.defaults();
        if (t == BundleSpec.class) return BundleSpec.of(io.github.search5.hg4j.transport.BundleCompression.NONE, 2);
        if (t == Credentials.class) return Credentials.password("u", "p".toCharArray());
        if (t == io.github.search5.hg4j.spi.CredentialsProvider.class) return (io.github.search5.hg4j.spi.CredentialsProvider) a -> null;
        if (t == ParentSpec.class) return new ParentSpec.Root();
        if (t == Landing.class) return new Landing(null, null, false, null);
        if (t == BookmarkExpectation.class) return new BookmarkExpectation.Absent();
        if (t == io.github.search5.hg4j.write.FileChange.class) return new io.github.search5.hg4j.write.FileChange.Delete(RepoPath.of("a"));
        if (t == io.github.search5.hg4j.model.LockState.class) {
            return new io.github.search5.hg4j.model.LockState(io.github.search5.hg4j.model.LockState.Kind.values()[0], "h", null, false);
        }
        if (t == io.github.search5.hg4j.model.RollbackMarker.class) return new io.github.search5.hg4j.model.RollbackMarker(Instant.EPOCH, "x");
        if (t == io.github.search5.hg4j.spi.Signer.class) return (io.github.search5.hg4j.spi.Signer) b -> b;
        if (t == java.io.InputStream.class) return new ByteArrayInputStream(new byte[0]);
        if (t == java.io.OutputStream.class) return new ByteArrayOutputStream();
        if (t == java.util.Collection.class || t == List.class) return List.of();
        if (t == Boolean.class) return Boolean.TRUE;
        if (t.isEnum()) return t.getEnumConstants()[0];
        return null;
    }

    @Test
    void everySetterOfEveryCommandAcceptsASampleAndChains() throws Exception {
        List<String> failures = new ArrayList<>();
        TreeSet<String> unsampled = new TreeSet<>();
        int called = 0;
        List<Object[]> factories = new ArrayList<>();
        for (Method f : Hg.class.getMethods()) {
            if (f.getParameterCount() == 0 && HgCommand.class.isAssignableFrom(f.getReturnType()) && !Modifier.isStatic(f.getModifiers())) {
                factories.add(new Object[] {f.getName(), f});
            }
        }
        assertThat(factories.size()).as("명령 만들기 메서드 수").isGreaterThan(40);
        for (Object[] fa : factories) {
            Method factory = (Method) fa[1];
            for (Method m : factory.getReturnType().getMethods()) {
                String n = m.getName();
                if (!(n.startsWith("set") || n.startsWith("add") || n.startsWith("include")) || m.getParameterCount() == 0
                        || Modifier.isStatic(m.getModifiers())) {
                    continue;
                }
                Object[] args = new Object[m.getParameterCount()];
                boolean ok = true;
                for (int i = 0; i < args.length; i++) {
                    args[i] = sample(m.getParameterTypes()[i]);
                    if (args[i] == null) {
                        unsampled.add(m.getParameterTypes()[i].getSimpleName());
                        ok = false;
                    }
                }
                if (!ok) {
                    continue;
                }
                Object cmd = factory.invoke(hg);
                try {
                    Object r = m.invoke(cmd, args);
                    called++;
                    if (m.getReturnType() != void.class && r != cmd) {
                        failures.add(factory.getName() + "()." + n + " 가 같은 명령 객체를 돌려주지 않음");
                    }
                } catch (InvocationTargetException e) {
                    failures.add(factory.getName() + "()." + n + "(" + java.util.Arrays.toString(args) + ") 가 던짐: " + e.getCause());
                }
            }
        }
        assertThat(failures).isEmpty();
        assertThat(unsampled).containsExactlyElementsOf(UNSAMPLED);
        assertThat(called).as("부른 setter 수").isGreaterThan(250);
    }
}
