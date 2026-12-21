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

import io.github.search5.hg4j.internal.wire.WireResponse.Kind;
import io.github.search5.hg4j.internal.hooks.HookResult;
import io.github.search5.hg4j.internal.query.OpenRepo;
import io.github.search5.hg4j.internal.write.WriteSupport;
import java.io.ByteArrayOutputStream;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;

/**
 * The clone bundle commands: {@code clonebundles_manifest}, {@code clonebundles}, and {@code get_cached_bundle_inline}.
 *
 * <p>The manifest {@code .hg/clonebundles.manifest} lists bundle URLs for clients; the bundles offered inline live in
 * {@code .hg/bundle-cache}.
 *
 * @apiNote Everything is read only. File names given by a client are confined to {@code bundle-cache}: names that leave it by
 *     path, {@code ..} or a link are refused before any hook runs.
 * @implNote Names arrive as raw bytes in ISO-8859-1 notation and are matched against directory entries byte by byte for non-ASCII
 *     names, so the result does not depend on the platform's file name encoding.
 */
final class CloneBundleCommands {
    private static final String INLINE = "peer-bundle-cache://";

    private CloneBundleCommands() {}

    /** Normalizes line endings {@code CR LF} and {@code CR} to {@code LF}, and appends a final {@code LF} to non-empty text that lacks one. */
    private static byte[] normalized(byte[] raw) {
        String t = new String(raw, StandardCharsets.ISO_8859_1).replace("\r\n", "\n").replace('\r', '\n');
        if (!t.isEmpty() && !t.endsWith("\n")) {
            t += "\n";
        }
        return Served.ascii(t);
    }

    /** Returns the manifest text; empty when the file is missing or is a link that leaves {@code .hg}. */
    private static byte[] manifest(Path hgDir) throws IOException {
        Path file = PullBundles.confine(hgDir, "clonebundles.manifest");
        if (file == null || !Files.isRegularFile(file)) {
            return new byte[0];
        }
        try {
            return normalized(Files.readAllBytes(file));
        } catch (NoSuchFileException e) {
            return new byte[0];
        }
    }

    /** Returns the normalized manifest text for the {@code clonebundles_manifest} command. */
    static byte[] manifestText(Path hgDir) throws IOException {
        return manifest(hgDir);
    }

    /**
     * Returns the answer of the old {@code clonebundles} command: the manifest without the lines whose URL starts with
     * {@code peer-bundle-cache://}, and with an extra line feed after every remaining line (so each line is followed by an empty
     * line).
     *
     * @apiNote Only a line that starts exactly with the prefix is dropped; a line with leading blanks is kept. This matches the
     *     behavior observed with Mercurial 7.2.
     */
    static byte[] oldClonebundles(Path hgDir) throws IOException {
        String t = new String(manifest(hgDir), StandardCharsets.ISO_8859_1);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int start = 0;
        while (start < t.length()) {
            int nl = t.indexOf('\n', start);
            String line = t.substring(start, nl + 1);
            start = nl + 1;
            if (line.startsWith(INLINE)) { // filtered only at the very start of the line
                continue;
            }
            out.writeBytes(Served.ascii(line + "\n"));
        }
        return out.toByteArray();
    }

    /**
     * Tells whether the name (ISO-8859-1 notation of the bytes) points inside {@code bundle-cache}; an absolute path is fine if
     * it is inside. A name that leaves through a link is not inside.
     *
     * @implNote The text is normalized first, then the file system is walked step by step for the real location, which catches
     *     links.
     */
    private static boolean inside(Path cache, String name) throws IOException {
        if (name.indexOf('\0') >= 0 || name.endsWith("/")) {
            return false;
        }
        Path base = cache.toRealPath();
        // the text check only looks at '/', '.' and '..', so non-ASCII characters are replaced by a placeholder (not left to the platform file name encoding)
        String shape = name.replaceAll("[^\\x00-\\x7f]", "_");
        Path p = base.resolve(shape).normalize();
        if (!p.startsWith(base)) {
            p = cache.toAbsolutePath().resolve(shape).normalize();
            if (!p.startsWith(cache.toAbsolutePath().normalize())) {
                return false;
            }
        }
        if (p.equals(base)) {
            return false;
        }
        Path real = walk(base, name);
        return real == null || real.startsWith(base);
    }

    /**
     * Follows the name through the file system one component at a time instead of normalizing the text, so {@code x/../x} and
     * {@code nosuch/../x} fail, as they do for a real path lookup.
     *
     * @return the real path, or {@code null} when it does not exist
     */
    private static @Nullable Path walk(Path base, String name) throws IOException {
        Path at = name.startsWith("/") ? base.getRoot() : base;
        for (String part : name.split("/", -1)) {
            if (part.isEmpty() || part.equals(".") || part.equals("..")) {
                if (!Files.isDirectory(at)) {
                    return null;
                }
                if (part.equals("..") && at.getParent() != null) {
                    at = at.getParent();
                }
                continue;
            }
            Path next = child(at, part);
            if (next == null || !Files.exists(next)) {
                return null;
            }
            at = next.toRealPath();
        }
        return at;
    }

    /** Returns the entry of {@code dir} whose name bytes are {@code part} (ISO-8859-1 notation), or {@code null}. Non-ASCII names are compared as bytes, not as text. */
    private static @Nullable Path child(Path dir, String part) throws IOException {
        if (part.chars().allMatch(c -> c < 0x80)) {
            return dir.resolve(part);
        }
        if (!Files.isDirectory(dir)) {
            return null;
        }
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(dir)) {
            for (Path e : entries) {
                if (part.equals(rawName(e))) {
                    return e;
                }
            }
        }
        return null;
    }

    /** Returns the name bytes of an entry as ISO-8859-1 characters; the percent notation of the file URI carries the raw bytes of the name. */
    private static String rawName(Path entry) {
        String uri = entry.toUri().getRawPath();
        int end = uri.endsWith("/") ? uri.length() - 1 : uri.length();
        StringBuilder out = new StringBuilder();
        for (int i = uri.lastIndexOf('/', end - 1) + 1; i < end; i++) {
            char c = uri.charAt(i);
            if (c == '%') {
                out.append((char) Integer.parseInt(uri.substring(i + 1, i + 3), 16));
                i += 2;
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    /** Returns the real path when the name is a readable regular file inside the cache, else {@code null}. */
    private static @Nullable Path resolve(Path cache, String name) throws IOException {
        Path base = cache.toRealPath();
        Path at = walk(base, name);
        return at != null && at.startsWith(base) && Files.isRegularFile(at) && Files.isReadable(at) ? at : null;
    }

    /**
     * Returns the name as the text for a hook environment value: valid UTF-8 is decoded, so a shell hook receives the bytes
     * that were sent; otherwise each byte becomes one character.
     */
    private static String hookText(byte[] name) {
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(name)).toString();
        } catch (java.nio.charset.CharacterCodingException e) {
            return new String(name, StandardCharsets.ISO_8859_1);
        }
    }

    /**
     * Answers {@code get_cached_bundle_inline} with the file {@code .hg/bundle-cache/<name>} as an unsigned varint size followed
     * by the bytes.
     *
     * @throws BadRequest for an empty name, a missing cache directory, a path that is not inside the cache, or a file that does
     *     not exist or is not a readable regular file
     * @apiNote The {@code pretransmit-inline-clone-bundle} hook runs before anything is sent; if it rejects, no byte of the file is
     *     sent and the answer is a {@code FAIL}. The hook output is not mixed into the response stream: over SSH it goes to
     *     the error channel, and over HTTP it is not sent. A name rejected by the path check never reaches the hook.
     */
    static WireResponse inline(OpenRepo repo, WireRequest req, byte[] name) throws IOException {
        Path hgDir = repo.layout().hgDir();
        String n = new String(name, StandardCharsets.ISO_8859_1);
        if (n.isEmpty()) {
            throw new BadRequest("empty bundle name");
        }
        Path cache = hgDir.resolve("bundle-cache");
        if (!Files.isDirectory(cache)) {
            throw new BadRequest("no bundle cache");
        }
        if (!inside(cache, n)) {
            throw new BadRequest("illegal clone bundle path"); // a name that fails the path check does not run the hook
        }
        // the hook runs before sending: a rejection sends no byte; its output is kept out of the response stream
        ByteArrayOutputStream hookOut = new BoundedOutput();
        HookResult r = WriteSupport.runner(repo, req.hooks()).withCancel(req.cancelled()).run("pretransmit-inline-clone-bundle",
                Map.of("HG_CLONEBUNDLEPATH", hookText(name)), null, hookOut);
        if (r.rejected()) {
            return WireResponse.fail().diagnosticOutput(hookOut::writeTo).failMessage(String.valueOf(r.message()));
        }
        Path real = resolve(cache, n);
        if (real == null) {
            throw new BadRequest("no such clone bundle");
        }
        return BundleCommands.fileResponse(Kind.STREAM, real, true).diagnosticOutput(hookOut::writeTo); // SSH sends it on the error channel, HTTP does not send it
    }
}
