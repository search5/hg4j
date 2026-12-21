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
package io.github.search5.hg4j.internal.diff;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;

/**
 * Git-format binary patches and blob hashes. A patch is always written as a {@code literal} block: the content is compressed
 * with zlib at the default level and encoded in git's base85 alphabet, 52 compressed bytes per line. Stateless and thread-safe.
 *
 * @implNote The whole new content and its compressed form are held on the heap, so memory use is proportional to the file size.
 */
public final class GitPatch {
    private static final byte[] ALPHABET =
            "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz!#$%&()*+-;<=>?@^_`{|}~"
                    .getBytes(StandardCharsets.US_ASCII);

    private GitPatch() {}

    /**
     * Computes the git blob id.
     *
     * @param content the file content, or {@code null} for an absent file
     * @return SHA-1 of {@code blob <byte count>\0<content>} as 40 lowercase hex digits; 40 zeros when {@code content} is {@code null}
     * @throws IllegalStateException if the JVM has no SHA-1 provider
     */
    public static String blobHash(byte[] content) {
        if (content == null) {
            return "0".repeat(40);
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            md.update(("blob " + content.length + "\0").getBytes(StandardCharsets.US_ASCII));
            md.update(content);
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Builds the binary patch text from the {@code GIT binary patch} line to the closing blank line.
     *
     * @param newContent the new content, or {@code null} for an absent file (written as {@code literal 0})
     * @return the patch bytes
     * @throws IOException if compression fails
     */
    public static byte[] patch(byte[] newContent) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int n = newContent == null ? 0 : newContent.length;
        out.write("GIT binary patch\n".getBytes(StandardCharsets.US_ASCII));
        out.write(("literal " + n + "\n").getBytes(StandardCharsets.US_ASCII));
        if (n > 0) {
            ByteArrayOutputStream z = new ByteArrayOutputStream();
            try (DeflaterOutputStream d = new DeflaterOutputStream(z, new Deflater(Deflater.DEFAULT_COMPRESSION))) {
                d.write(newContent);
            }
            byte[] comp = z.toByteArray();
            for (int pos = 0; pos < comp.length; pos += 52) {
                int len = Math.min(52, comp.length - pos);
                out.write(len <= 26 ? 'A' + len - 1 : 'a' + len - 27);
                for (int i = 0; i < len; i += 4) {
                    long v = 0;
                    for (int k = 0; k < 4; k++) {
                        v = (v << 8) | (i + k < len ? comp[pos + i + k] & 0xff : 0);
                    }
                    byte[] enc = new byte[5];
                    for (int k = 4; k >= 0; k--) {
                        enc[k] = ALPHABET[(int) (v % 85)];
                        v /= 85;
                    }
                    out.write(enc);
                }
                out.write('\n');
            }
        }
        out.write('\n');
        return out.toByteArray();
    }
}
