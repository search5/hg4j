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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.search5.hg4j.transport.Credentials;
import io.github.search5.hg4j.transport.SshHostVerification;
import java.lang.reflect.Modifier;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/** The access path from the public {@link Credentials} to the internal transport layer, and the public surface of the transport (the public API does not grow). */
class CredentialsAccessTest {

    @Test
    void passwordFactoryReturnsInternalImplementationThatTheTransportCanRead() {
        char[] pw = "s3cret-pw".toCharArray();
        Credentials c = Credentials.password("alice", pw);
        RemoteCredentials rc = RemoteCredentials.of(c);
        assertThat(rc).isNotNull();
        assertThat(rc.user()).isEqualTo("alice");
        assertThat(rc.passwordCopy()).containsExactly("s3cret-pw".toCharArray());
        assertThat(rc.isSshKey()).isFalse();
        pw[0] = 'X';
        assertThat(rc.passwordCopy()).startsWith('s');
    }

    @Test
    void sshKeyFactoryExposesKeyAndPassphraseToTheTransport() {
        Path key = Path.of("/nonexistent/id_ed25519");
        Credentials c = Credentials.sshKey("bob", key, "pass-phrase".toCharArray(), new SshHostVerification.PinnedFingerprints(java.util.Set.of("SHA256:AAAA")));
        RemoteCredentials rc = RemoteCredentials.of(c);
        assertThat(rc.isSshKey()).isTrue();
        assertThat(rc.keyFile()).isEqualTo(key);
        assertThat(rc.passphraseCopy()).containsExactly("pass-phrase".toCharArray());
        assertThat(rc.hostVerification()).isNotNull();
    }

    @Test
    void secretsAreNotInToStringEqualsOrHashCode() {
        Credentials a = Credentials.password("alice", "s3cret-pw".toCharArray());
        Credentials b = Credentials.password("alice", "s3cret-pw".toCharArray());
        assertThat(a.toString()).doesNotContain("s3cret-pw").contains("alice");
        assertThat(a).isNotEqualTo(b);
        assertThat(a).isEqualTo(a);
        Credentials k = Credentials.sshKey("bob", Path.of("/x/id"), "pass-phrase".toCharArray(), null);
        assertThat(k.toString()).doesNotContain("pass-phrase");
    }

    @Test
    void aForeignCredentialsIsNotAcceptedByTheTransport() {
        assertThat(RemoteCredentials.of(null)).isNull();
    }

    @Test
    void anApplicationSubclassCannotBeCreated() {
        assertThatThrownBy(() -> new Credentials() {
            @Override
            public String user() {
                return "x";
            }
        }).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void transportPackageGainsNoPublicImplementationClass() {
        assertThatThrownBy(() -> Class.forName("io.github.search5.hg4j.transport.CredentialsImpl")).isInstanceOf(ClassNotFoundException.class);
        // Credentials exposes only {@code user} and two factories publicly; the accessors exist only on the internal side.
        var names = new java.util.TreeSet<String>();
        for (var m : Credentials.class.getDeclaredMethods()) {
            if (Modifier.isPublic(m.getModifiers())) names.add(m.getName());
        }
        assertThat(names).containsExactly("password", "sshKey", "user");
    }
}
