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
package io.github.search5.hg4j.internal.exchange;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * A bundle2 part: a header (kind, id, parameters) and a payload stream.
 *
 * <p>The payload can be read only while this part is current in its {@link BundleReader}. A kind that contains an upper-case
 * letter marks a mandatory part.
 */
public final class Part {
    private final BundleReader owner;
    private final byte[] typeBytes;
    private final String kind;
    private final boolean mandatory;
    private final long id;
    private final List<PartParam> params;
    private final boolean interrupted;
    private final InputStream payload;

    Part(BundleReader owner, byte[] typeBytes, long id, List<PartParam> params, boolean interrupted,
            InputStream payload) {
        this.owner = owner;
        this.typeBytes = typeBytes;
        String t = new String(typeBytes, StandardCharsets.ISO_8859_1);
        this.kind = t.toLowerCase(java.util.Locale.ROOT);
        this.mandatory = !t.equals(kind);
        this.id = id;
        this.params = List.copyOf(params);
        this.interrupted = interrupted;
        this.payload = payload;
    }

    /** Returns the kind name bytes exactly as received. */
    public byte[] typeBytes() {
        return typeBytes.clone();
    }

    /** Returns the kind in lower case. */
    public String kind() {
        return kind;
    }

    /** Returns whether the part is mandatory, that is, whether the kind has an upper-case letter. */
    public boolean mandatory() {
        return mandatory;
    }

    /** Returns the part id. */
    public long id() {
        return id;
    }

    /** Returns the part parameters, mandatory ones and advisory ones. */
    public List<PartParam> params() {
        return params;
    }

    /** Returns a copy of the value for {@code key} from either parameter section, or {@code null} when absent. */
    public byte @Nullable [] param(String key) {
        byte[] k = key.getBytes(StandardCharsets.ISO_8859_1);
        for (PartParam p : params) {
            if (Arrays.equals(p.key(), k)) {
                return p.value().clone();
            }
        }
        return null;
    }

    /** Returns whether this part arrived as an interruption of another part's payload. */
    public boolean interrupted() {
        return interrupted;
    }

    /** Returns the payload stream, unframed from chunks; interruptions are handled while reading. */
    public InputStream payload() {
        return payload;
    }

    /**
     * Reads the whole payload into memory within the per-part memory limit.
     *
     * @return the payload bytes
     * @throws IOException with reason {@code LIMIT} when the payload exceeds the limit
     */
    public byte[] payloadBytes() throws IOException {
        return payloadBytes(Long.MAX_VALUE);
    }

    /**
     * Reads the whole payload into memory and charges it to the reader's memory total.
     *
     * @param max maximum payload size; the per-part memory limit also applies
     * @return the payload bytes
     * @throws IOException with reason {@code LIMIT} when {@code max} or the total limit is exceeded
     * @implNote Memory grows with the bytes actually read; the declared length is never preallocated.
     */
    public byte[] payloadBytes(long max) throws IOException {
        max = Math.min(max, owner.memoryPartMax());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        long total = 0;
        int n;
        while ((n = payload.read(buf)) >= 0) {
            total += n;
            if (total > max) {
                throw new BundleException(BundleException.Reason.LIMIT, "part payload is too large");
            }
            owner.charge(n);
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }
}
