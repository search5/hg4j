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

import io.github.search5.hg4j.internal.config.EffectiveConfig;
import io.github.search5.hg4j.internal.store.RepoLayout;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * The LFS object store as the server sees it: the repository object folder and, only when enabled, the user cache.
 *
 * <p>A read looks in the repository first and then in the cache, and writes nothing to the repository (content is read
 * straight from the cache). A put stores the object in the repository and, when the cache is enabled and does not hold a valid
 * copy yet, hard-links it into the cache.
 *
 * @apiNote Failing to place the object in the cache never fails a put.
 */
public final class LfsStore {
    /**
     * An object opened for reading. The caller must close it.
     *
     * @param state result of the check; {@link ObjectState#OK} only if the content hash matched
     * @param channel open channel positioned at the start, present only when {@code state} is {@link ObjectState#OK}
     * @param size number of bytes read while verifying, or -1 when nothing was read (absent or not a regular file)
     */
    public record Opened(ObjectState state, @Nullable FileChannel channel, long size) implements AutoCloseable {
        /**
         * Closes the channel, if any.
         *
         * @throws IOException if closing fails
         */
        @Override
        public void close() throws IOException {
            if (channel != null) {
                channel.close();
            }
        }
    }

    private final LfsObjectDir repoDir;
    private final @Nullable LfsObjectDir cache;

    private LfsStore(LfsObjectDir repoDir, @Nullable LfsObjectDir cache) {
        this.repoDir = repoDir;
        this.cache = cache;
    }

    /**
     * Creates the store from the repository layout and configuration.
     *
     * @param layout repository layout
     * @param config effective configuration (decides whether a user cache is used)
     * @param environment process environment, used to expand {@code ~} in the cache path
     * @return the store
     * @throws IOException if the cache setting is invalid ({@code RepoFormatException}) or the cache cannot be examined
     */
    public static LfsStore of(RepoLayout layout, EffectiveConfig config, Map<String, String> environment) throws IOException {
        return new LfsStore(LfsObjectDir.of(layout), LfsObjectDir.userCache(config, environment));
    }

    /**
     * Returns the repository object folder.
     *
     * @return the repository-side object directory
     */
    public LfsObjectDir repoDir() {
        return repoDir;
    }

    /**
     * Returns the user cache.
     *
     * @return the cache directory, or {@code null} if no cache is enabled
     */
    public @Nullable LfsObjectDir cache() {
        return cache;
    }

    /**
     * Checks an object by streaming it through the hash (repository first, then cache). Writes nothing.
     *
     * @param oid SHA-256 object id as 64 lower-case hex digits
     * @return the state of the object
     * @throws IOException if the object location cannot be examined (folder permission) or is a directory; this is an I/O error
     *     and not an absent or corrupt object, matching Mercurial 7.2 (a 500 for the batch item and for the object GET)
     */
    public ObjectState state(String oid) throws IOException {
        requireInspectable(oid);
        return LfsObjectDir.locate(repoDir, cache, oid).state();
    }

    private void requireInspectable(String oid) throws IOException {
        for (LfsObjectDir dir : cache == null ? List.of(repoDir) : List.of(repoDir, cache)) {
            Path file = dir.path(oid);
            try {
                if (Files.readAttributes(file, BasicFileAttributes.class).isDirectory()) {
                    throw new FileSystemException(file.toString(), null, "Is a directory");
                }
                return;
            } catch (NoSuchFileException e) {
                // look at the next location
            }
        }
    }

    /**
     * Locates an existing file of that name in the repository or the cache, without checking its hash.
     *
     * @param oid object id
     * @return the path, or {@code null} if neither location has the name
     */
    public @Nullable Path find(String oid) {
        Path f = repoDir.path(oid);
        if (Files.exists(f)) {
            return f;
        }
        if (cache != null) {
            Path c = cache.path(oid);
            if (Files.exists(c)) {
                return c;
            }
        }
        return null;
    }

    /**
     * Opens an object once, verifies its hash, rewinds, and returns the same channel.
     *
     * @param oid object id
     * @return the opened object; state {@link ObjectState#CORRUPT} (channel closed) if the hash differs, or
     *     {@link ObjectState#ABSENT} if there is no such file
     * @throws IOException if the location cannot be examined or read
     * @implNote The channel that was verified is the one returned, so the bytes sent are exactly the bytes whose hash was
     *     checked, even if the file is replaced afterwards. The whole object is read once for the hash (64 KiB buffer).
     */
    public Opened open(String oid) throws IOException {
        requireInspectable(oid);
        Path file = find(oid);
        if (file == null || !Files.isRegularFile(file)) {
            return new Opened(file == null ? ObjectState.ABSENT : ObjectState.CORRUPT, null, -1);
        }
        FileChannel ch;
        try {
            ch = FileChannel.open(file, StandardOpenOption.READ);
        } catch (NoSuchFileException e) {
            return new Opened(ObjectState.ABSENT, null, -1);
        }
        boolean keep = false;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            ByteBuffer buf = ByteBuffer.allocate(64 << 10);
            long size = 0;
            int n;
            while ((n = ch.read(buf)) > 0) {
                md.update(buf.array(), 0, n);
                size += n;
                buf.clear();
            }
            if (!HexFormat.of().formatHex(md.digest()).equals(oid)) {
                return new Opened(ObjectState.CORRUPT, null, size);
            }
            ch.position(0);
            keep = true;
            return new Opened(ObjectState.OK, ch, size);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        } finally {
            if (!keep) {
                ch.close();
            }
        }
    }

    /**
     * Stores a body in the repository, then links it into the cache when one is enabled and lacks a valid copy.
     *
     * @param oid expected SHA-256 object id
     * @param body object content
     * @param length declared length, or -1 if unknown (chunked)
     * @param max optional size limit, or -1 for none
     * @return the result of the repository put
     * @throws IOException if the content does not match the id or length ({@link ObjectStoreException}), exceeds the limit, or
     *     cannot be written
     */
    public ObjectDir.PutResult put(String oid, InputStream body, long length, long max) throws IOException {
        ObjectDir.PutResult r = repoDir.put(oid, body, length, max);
        if (cache != null) {
            try {
                if (cache.check(oid) != ObjectState.OK) {
                    cache.adopt(repoDir.path(oid), oid, r.length());
                }
            } catch (IOException | RuntimeException e) {
                // caching is a bonus
            }
        }
        return r;
    }
}
