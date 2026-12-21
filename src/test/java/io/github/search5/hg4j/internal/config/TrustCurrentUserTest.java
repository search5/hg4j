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
package io.github.search5.hg4j.internal.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import vectors.SafeFiles;

/**
 * S03 C-33: the current process user is taken to be the owner of {@code /proc/self} (or {@code user.name} if that cannot be read), and files of the same user are trusted. Files owned by another user (root)
 * are trusted only when the users and groups of {@code [trusted]} allow it (C-21, C-22).
 */
class TrustCurrentUserTest {
    @Test
    void S03_C_33_내가_소유한_파일은_믿고_다른_사용자의_파일은_trusted_목록이_있어야_믿는다() throws Exception {
        assumeTrue(Files.exists(Path.of("/proc/self")) && Files.exists(Path.of("/etc/hosts")));
        String me = Files.getOwner(Path.of("/proc/self")).getName();
        String hostsOwner = Files.getOwner(Path.of("/etc/hosts")).getName();
        assumeTrue(!me.equals(hostsOwner), "이 시험은 /etc/hosts 가 다른 사용자 소유일 때만 의미가 있다");
        Path dir = SafeFiles.newTempDir("trust");
        try {
            Path mine = Files.writeString(dir.resolve("hgrc"), "[ui]\nusername = x\n");
            assertThat(new Trust(new ConfigSet()).untrustedWarning(mine)).as("내 파일").isNull();
            String group = Files.readAttributes(Path.of("/etc/hosts"), java.nio.file.attribute.PosixFileAttributes.class).group().getName();
            Path other = Path.of("/etc/hosts");
            String warn = new Trust(new ConfigSet()).untrustedWarning(other);
            assertThat(warn).isEqualTo("not trusting file /etc/hosts from untrusted user " + hostsOwner + ", group " + group);
            ConfigSet users = new ConfigSet();
            users.set("trusted", "users", "foo, " + hostsOwner);
            assertThat(new Trust(users).untrustedWarning(other)).isNull();
            ConfigSet star = new ConfigSet();
            star.set("trusted", "users", "*");
            assertThat(new Trust(star).untrustedWarning(other)).isNull();
            ConfigSet groups = new ConfigSet();
            groups.set("trusted", "groups", group);
            assertThat(new Trust(groups).untrustedWarning(other)).isNull();
            ConfigSet unrelated = new ConfigSet();
            unrelated.set("trusted", "users", "nobody-" + me);
            unrelated.set("trusted", "groups", "nogroup-" + me);
            assertThat(new Trust(unrelated).untrustedWarning(other)).isNotNull();
        } finally {
            SafeFiles.deleteTree(dir);
        }
    }
}
