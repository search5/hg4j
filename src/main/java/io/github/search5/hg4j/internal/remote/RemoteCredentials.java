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

import io.github.search5.hg4j.transport.Credentials;
import io.github.search5.hg4j.transport.SshHostVerification;
import java.nio.file.Path;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Immutable implementation of {@link Credentials} and the access path for the transport layer.
 *
 * <p>Applications create instances only through the public factories ({@code Credentials.password},
 * {@code Credentials.sshKey}), which return this class; the transport layer reads the values with {@link #of}.
 *
 * @implNote Secrets (password, passphrase) are copied on the way in and out and take no part in {@code toString},
 *     {@code equals}, or {@code hashCode}; equality is identity. The copies handed to the transport are overwritten with
 *     zeros after use ({@link #usePassword}); the array the application passed in is never touched, and the instance itself keeps its
 *     own copy until it is garbage collected.
 */
public final class RemoteCredentials extends Credentials {
    private final String user;
    private final char @Nullable [] password;
    private final @Nullable Path keyFile;
    private final char @Nullable [] passphrase;
    private final @Nullable SshHostVerification hostVerification;

    private RemoteCredentials(String user, char @Nullable [] password, @Nullable Path keyFile, char @Nullable [] passphrase,
            @Nullable SshHostVerification hostVerification) {
        this.user = Objects.requireNonNull(user);
        this.password = password;
        this.keyFile = keyFile;
        this.passphrase = passphrase;
        this.hostVerification = hostVerification;
    }

    /**
     * Returns a credentials object as this implementation so the transport can read its values.
     *
     * @param c credentials given by the application; may be {@code null}
     * @return {@code c} itself, or {@code null} if it is {@code null} or another implementation
     */
    public static @Nullable RemoteCredentials of(@Nullable Credentials c) {
        return c instanceof RemoteCredentials r ? r : null;
    }

    /**
     * Creates password credentials.
     *
     * @param user user name
     * @param password password; copied
     * @return the credentials
     */
    public static Credentials ofPassword(String user, char[] password) {
        return new RemoteCredentials(user, password.clone(), null, null, null);
    }

    /**
     * Creates SSH key credentials.
     *
     * @param user user name
     * @param file private key file
     * @param passphrase key passphrase (copied), or {@code null} for none
     * @param verification server key verification, or {@code null} for the system default
     * @return the credentials
     */
    public static Credentials ofKey(String user, Path file, char @Nullable [] passphrase, @Nullable SshHostVerification verification) {
        return new RemoteCredentials(user, null, Objects.requireNonNull(file), passphrase == null ? null : passphrase.clone(),
                verification);
    }

    @Override
    public String user() {
        return user;
    }

    /**
     * Tells whether these credentials hold a password.
     *
     * @return {@code true} for password credentials
     */
    public boolean hasPassword() {
        return password != null;
    }

    /**
     * Tells whether these credentials hold a key passphrase.
     *
     * @return {@code true} when a passphrase was given
     */
    public boolean hasPassphrase() {
        return passphrase != null;
    }

    /**
     * Gives the function a fresh copy of the password and overwrites the copy with zeros when the function returns or fails.
     *
     * @param <R> the result type
     * @param use the function; it must not keep the array, and a {@code String} made from it is out of this class's reach
     * @return what the function returned
     * @throws IllegalStateException if these are not password credentials
     */
    public <R> R usePassword(java.util.function.Function<char[], R> use) {
        return usingCopy(password, use);
    }

    /**
     * Gives the function a fresh copy of the key passphrase and overwrites the copy with zeros when the function returns or fails.
     *
     * @param <R> the result type
     * @param use the function; it must not keep the array, and a {@code String} made from it is out of this class's reach
     * @return what the function returned
     * @throws IllegalStateException if there is no passphrase
     */
    public <R> R usePassphrase(java.util.function.Function<char[], R> use) {
        return usingCopy(passphrase, use);
    }

    private static <R> R usingCopy(char @Nullable [] secret, java.util.function.Function<char[], R> use) {
        if (secret == null) {
            throw new IllegalStateException("no such secret");
        }
        char[] copy = secret.clone();
        try {
            return use.apply(copy);
        } finally {
            java.util.Arrays.fill(copy, '\0');
        }
    }

    /**
     * Returns a copy of the password.
     *
     * @apiNote The caller owns the copy and should overwrite it with zeros after use; prefer {@link #usePassword}.
     * @return the password, or {@code null} unless these are password credentials
     */
    public char @Nullable [] passwordCopy() {
        return password == null ? null : password.clone();
    }

    /**
     * Returns the SSH private key file.
     *
     * @return the key file, or {@code null} unless these are SSH key credentials
     */
    public @Nullable Path keyFile() {
        return keyFile;
    }

    /**
     * Returns a copy of the key passphrase.
     *
     * @apiNote The caller owns the copy and should overwrite it with zeros after use; prefer {@link #usePassphrase}.
     * @return the passphrase, or {@code null} if there is none
     */
    public char @Nullable [] passphraseCopy() {
        return passphrase == null ? null : passphrase.clone();
    }

    /**
     * Returns the server key verification mode.
     *
     * @return the mode, or {@code null} for the system default
     */
    public @Nullable SshHostVerification hostVerification() {
        return hostVerification;
    }

    /**
     * Tells whether these are SSH key credentials.
     *
     * @return {@code true} for SSH key credentials
     */
    public boolean isSshKey() {
        return keyFile != null;
    }

    @Override
    public String toString() {
        return (keyFile != null ? "Credentials[ssh key, user=" : "Credentials[password, user=") + user + "]";
    }

    @Override
    public boolean equals(Object o) {
        return this == o;
    }

    @Override
    public int hashCode() {
        return System.identityHashCode(this);
    }
}
