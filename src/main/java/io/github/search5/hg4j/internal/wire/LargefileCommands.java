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
package io.github.search5.hg4j.internal.wire;

import io.github.search5.hg4j.internal.error.RepoFormatException;
import io.github.search5.hg4j.internal.lfs.LargefileDir;
import io.github.search5.hg4j.internal.lfs.ObjectState;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.query.SecretObjects;
import io.github.search5.hg4j.internal.wire.WireResponse.Kind;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * The largefiles read commands {@code statlfile} and {@code getlfile}.
 *
 * <p>The id of an object is the SHA-1 of its content as 40 lower-case hexadecimal characters; a {@code sha} that does not have
 * this form never causes a file to be opened. An object is looked for first in the repository's {@code .hg/largefiles}, and then
 * read directly from the user cache. A server does not use the user cache by default; it is used only when a path is set
 * explicitly in {@code largefiles.usercache}.
 *
 * @apiNote A read request writes nothing to the repository, and an object found in the cache is not linked into the repository.
 *     An object hidden by the secret-object rules is treated as missing.
 */
final class LargefileCommands {
    private static final Pattern SHA = Pattern.compile("[0-9a-f]{40}");
    private static final int BUFFER = 64 << 10;

    private LargefileCommands() {}

    /** Tells whether {@code sha} is 40 lower-case hexadecimal characters. */
    private static boolean wellFormed(byte[] sha) {
        return SHA.matcher(new String(sha, StandardCharsets.ISO_8859_1)).matches();
    }

    /** Returns the file of the object in the repository, else in the user cache, else {@code null}; hidden objects give {@code null}. */
    private static @Nullable Path find(OpenRepo repo, String sha, SecretObjects secrets) throws IOException {
        if (secrets.hidden(sha)) {
            return null;
        }
        LargefileDir own = LargefileDir.of(repo.layout());
        Path f = own.path(sha);
        if (Files.exists(f)) {
            return f;
        }
        LargefileDir cache = LargefileDir.userCache(repo.config(), repo.environment().environmentVariables());
        if (cache != null) {
            Path c = cache.path(sha);
            if (Files.exists(c)) {
                return c;
            }
        }
        return null;
    }

    /**
     * Answers {@code statlfile}: {@code 0} only when the object can be served and its content matches its hash, otherwise
     * {@code 2}.
     *
     * @implNote The content is read as a stream to compute the hash, so the cost is proportional to the object size, and the
     *     result reflects the content at that moment.
     */
    static byte[] stat(OpenRepo repo, byte[] sha, SecretObjects secrets) throws IOException {
        if (!wellFormed(sha)) {
            return Served.ascii("2\n");
        }
        String name = new String(sha, StandardCharsets.ISO_8859_1);
        Path f = find(repo, name, secrets);
        if (f == null) {
            return Served.ascii("2\n");
        }
        LargefileDir dir = LargefileDir.at(f.getParent());
        return Served.ascii(dir.check(name) == ObjectState.OK ? "0\n" : "2\n");
    }

    /**
     * Answers {@code getlfile} with {@code <decimal length> LF <content>} as a raw stream.
     *
     * @throws BadRequest when the id is malformed or the object does not exist
     * @throws IOException if the file cannot be opened or its size read
     * @implNote The file is opened once and its size is used as the length, and the same open channel is streamed, so the length
     *     and the content cannot disagree; the receiver verifies the SHA-1. If the file becomes shorter while it is sent, the
     *     stream fails with {@code IOException}. The channel is closed by the response's {@code close}.
     */
    static WireResponse get(OpenRepo repo, byte[] sha) throws IOException {
        if (!wellFormed(sha)) {
            throw new BadRequest("bad largefile id");
        }
        Path f = find(repo, new String(sha, StandardCharsets.ISO_8859_1), SecretObjects.largefiles(repo));
        if (f == null || !Files.isRegularFile(f)) {
            throw new BadRequest("no such largefile");
        }
        FileChannel ch;
        try {
            ch = FileChannel.open(f, StandardOpenOption.READ);
        } catch (NoSuchFileException e) {
            throw new BadRequest("no such largefile");
        }
        long size;
        try {
            size = ch.size();
        } catch (IOException e) {
            ch.close();
            throw e;
        }
        WireResponse resp = WireResponse.of(Kind.RAWSTREAM, out -> {
            out.write(Served.ascii(size + "\n"));
            ByteBuffer buf = ByteBuffer.allocate(BUFFER);
            long sent = 0;
            while (sent < size) {
                buf.clear();
                buf.limit((int) Math.min(BUFFER, size - sent));
                int n = ch.read(buf);
                if (n < 0) {
                    throw new IOException("the largefile became shorter while it was sent");
                }
                out.write(buf.array(), 0, n);
                sent += n;
            }
        });
        return resp.onClose(ch);
    }
}
