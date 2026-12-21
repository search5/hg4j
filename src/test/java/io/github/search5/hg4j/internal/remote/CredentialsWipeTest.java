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
package io.github.search5.hg4j.internal.remote;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.search5.hg4j.transport.Credentials;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** S08 R-23a: the {@code char[]} copies of a password and passphrase are overwritten with zeros after use, and the application's original array is left untouched. */
class CredentialsWipeTest {
    @Test
    void thePasswordCopyIsWipedAfterUseAndTheApplicationArrayIsNot() {
        char[] given = "s3cret-pw".toCharArray();
        RemoteCredentials rc = RemoteCredentials.of(Credentials.password("u", given));
        AtomicReference<char[]> seen = new AtomicReference<>();
        String used = rc.usePassword(p -> {
            seen.set(p);
            return new String(p);
        });
        assertThat(used).isEqualTo("s3cret-pw");
        assertThat(seen.get()).containsOnly('\0');
        assertThat(given).containsExactly("s3cret-pw".toCharArray());
        // the credentials stay usable: each use gets a fresh copy
        String again = rc.usePassword(p -> new String(p));
        assertThat(again).isEqualTo("s3cret-pw");
    }

    @Test
    void theCopyIsWipedEvenWhenTheUseFails() {
        RemoteCredentials rc = RemoteCredentials.of(Credentials.password("u", "pw".toCharArray()));
        AtomicReference<char[]> seen = new AtomicReference<>();
        try {
            rc.usePassword(p -> {
                seen.set(p);
                throw new IllegalStateException("boom");
            });
        } catch (IllegalStateException expected) {
            // expected
        }
        assertThat(seen.get()).containsOnly('\0');
    }

    @Test
    void thePassphraseCopyIsWipedAfterUseAndAbsentValuesGiveNull() {
        char[] given = "pass-phrase".toCharArray();
        RemoteCredentials rc = RemoteCredentials.of(Credentials.sshKey("u", Path.of("/k"), given, null));
        AtomicReference<char[]> seen = new AtomicReference<>();
        String used = rc.usePassphrase(p -> {
            seen.set(p);
            return new String(p);
        });
        assertThat(used).isEqualTo("pass-phrase");
        assertThat(seen.get()).containsOnly('\0');
        assertThat(given).containsExactly("pass-phrase".toCharArray());
        RemoteCredentials none = RemoteCredentials.of(Credentials.sshKey("u", Path.of("/k"), null, null));
        assertThat(none.hasPassphrase()).isFalse();
        assertThat(rc.hasPassword()).isFalse();
        assertThat(RemoteCredentials.of(Credentials.password("u", new char[0])).hasPassword()).isTrue();
    }

    @Test
    void theProxyPasswordCopyIsWipedAndTheAuthenticationKeepsItsOwnCopy() {
        AtomicReference<char[]> seen = new AtomicReference<>();
        java.net.PasswordAuthentication a = RemoteSecurity.authentication("u", "proxy-pw", seen::set);
        assertThat(seen.get()).hasSize(8).containsOnly('\0');
        assertThat(a.getPassword()).containsExactly("proxy-pw".toCharArray());
    }
}
