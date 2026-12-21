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
package io.github.search5.hg4j.transport;

import io.github.search5.hg4j.internal.remote.RemoteCredentials;
import org.jspecify.annotations.Nullable;
import java.nio.file.Path;

/**
 * Credentials for a remote: an HTTP user and password, or an SSH key. Immutable and <b>never prompts</b> (the
 * library is non-interactive).
 *
 * <p>HTTP follows Basic and Digest. SSH is handled by the built-in SSH client, without passing a password to SSH and
 * non-interactively.
 *
 * @apiNote Passwords and passphrases are never kept in any repository file ({@code undo.desc}, {@code journal.desc},
 *     {@code hgrc}, logs), nor in error messages or result objects. Therefore an implementation's
 *     {@code toString} and {@code equals} must not expose the secret.
 * @apiNote When a redirect goes to another origin, credentials are not carried over. {@code ui.ssh} is not read.
 */
public abstract class Credentials {

    /**
     * Constructor for the library's internal implementation ({@code internal.remote.RemoteCredentials}) only.
     *
     * @apiNote It is {@code protected} because the implementation class lives in another package, but a subclass
     *     created by the application is refused at construction with {@code IllegalArgumentException}, which has the
     *     same effect as package-private.
     */
    protected Credentials() {
        if (getClass() != RemoteCredentials.class) {
            throw new IllegalArgumentException("Credentials cannot be subclassed; use Credentials.password or Credentials.sshKey");
        }
    }

    /**
     * Creates HTTP(S) credentials from a user and a password.
     *
     * @apiNote The library keeps its own copy of the array and never changes the array you pass. Each use works on a
     *     fresh copy that is overwritten with zeros afterwards, but the secret becomes an immutable {@code String} when a request is
     *     authenticated (the JDK HTTP client takes a {@code String}), and that {@code String} and the copy the credentials object keeps stay
     *     in memory until they are garbage collected; clear your own array if you need to. The password is offered only when the
     *     address has no user or the same user.
     * @param user the user name
     * @param password the password
     * @return the credentials
     */
    public static Credentials password(String user, char[] password) {
        return RemoteCredentials.ofPassword(user, password);
    }

    /**
     * Creates SSH key credentials.
     *
     * @apiNote The passphrase array is copied and your array is never changed. Each connection works on a fresh copy
     *     that is overwritten with zeros after use, but the key loader takes the passphrase as an immutable {@code String}, and that
     *     {@code String} and the copy the credentials object keeps stay in memory until they are garbage collected. Clear your own array
     *     if you need to.
     * @param user the remote user; a user in the address wins
     * @param privateKeyFile the private key file
     * @param passphrase the key passphrase, or {@code null} if none
     * @param hostVerification how the server key is verified; {@code null} uses the system default
     *     ({@code ~/.ssh/known_hosts})
     * @return the credentials
     */
    public static Credentials sshKey(String user, Path privateKeyFile,
                                     char @Nullable [] passphrase,
                                     @Nullable SshHostVerification hostVerification) {
        return RemoteCredentials.ofKey(user, privateKeyFile, passphrase, hostVerification);
    }

    /**
     * Returns the user name.
     *
     * @return the user
     */
    public abstract String user();
}
