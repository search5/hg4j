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
package io.github.search5.hg4j.internal.sig;

import java.util.ArrayList;
import java.util.List;

/**
 * Minimal OpenPGP packet header reader. It walks the signature bytes from the start and stops at the first packet that is not a
 * signature packet (tag 2) or is damaged (truncated, false length, partial length, malformed subpacket area). Compressed packets
 * are not expanded.
 *
 * @implNote Every length is checked against the remaining bytes before anything is handed to the PGP library, so a false length
 *     cannot cause a large allocation.
 */
final class OpenPgpPackets {
    private OpenPgpPackets() {}

    private static final String BEGIN = "-----BEGIN PGP ";

    /**
     * Decodes ASCII armor to binary, or returns binary input unchanged.
     *
     * @implNote Input whose first byte is not a packet header (high bit clear) is treated as armor and read from the first
     *     line that starts with a {@code SIGNATURE} or {@code MESSAGE} header; other leading text is skipped, but a preceding
     *     cleartext-signed header means the data is not a signature. Damaged armor yields an empty array.
     */
    static byte[] dearmor(byte[] data) {
        if (data.length == 0 || (data[0] & 0x80) != 0) {
            return data;
        }
        String text = new String(data, java.nio.charset.StandardCharsets.ISO_8859_1);
        for (int at = 0; at >= 0 && at < text.length(); at = text.indexOf('\n', at) < 0 ? -1 : text.indexOf('\n', at) + 1) {
            if (text.startsWith(BEGIN + "SIGNED MESSAGE-----", at)) {
                return new byte[0];
            }
            if (text.startsWith(BEGIN + "SIGNATURE-----", at) || text.startsWith(BEGIN + "MESSAGE-----", at)) {
                try (java.io.InputStream in = org.bouncycastle.openpgp.PGPUtil.getDecoderStream(
                        new java.io.ByteArrayInputStream(data, at, data.length - at))) {
                    return in.readAllBytes();
                } catch (java.io.IOException | RuntimeException e) {
                    return new byte[0];
                }
            }
        }
        return data;
    }

    /**
     * Splits the leading run of well-formed signature packets, each including its header.
     *
     * @implNote Handles new-format lengths (one, two and five byte forms) and old-format lengths (one, two and four bytes);
     *     partial and indefinite lengths end the scan because signature packets never use them. A version 6 signature packet
     *     is returned as one entry and ends the scan; the verifier reports it as unsupported.
     */
    static List<byte[]> leadingSignaturePackets(byte[] raw) {
        byte[] data = dearmor(raw);
        List<byte[]> out = new ArrayList<>();
        int pos = 0;
        while (pos < data.length) {
            int b0 = data[pos] & 0xff;
            if ((b0 & 0x80) == 0) {
                break;
            }
            int tag;
            long len;
            int headerLen;
            if ((b0 & 0x40) != 0) {
                tag = b0 & 0x3f;
                if (pos + 1 >= data.length) {
                    break;
                }
                int l0 = data[pos + 1] & 0xff;
                if (l0 < 192) {
                    len = l0;
                    headerLen = 2;
                } else if (l0 < 224) {
                    if (pos + 2 >= data.length) {
                        break;
                    }
                    len = ((l0 - 192L) << 8) + (data[pos + 2] & 0xff) + 192;
                    headerLen = 3;
                } else if (l0 == 255) {
                    if (pos + 5 >= data.length) {
                        break;
                    }
                    len = ((data[pos + 2] & 0xffL) << 24) | ((data[pos + 3] & 0xff) << 16) | ((data[pos + 4] & 0xff) << 8)
                            | (data[pos + 5] & 0xff);
                    headerLen = 6;
                } else {
                    break; // partial length: never used by signature packets
                }
            } else {
                tag = (b0 >> 2) & 0x0f;
                int lt = b0 & 3;
                int n = lt == 0 ? 1 : lt == 1 ? 2 : lt == 2 ? 4 : 0;
                if (n == 0 || pos + n >= data.length) {
                    break; // indefinite length
                }
                long v = 0;
                for (int i = 0; i < n; i++) {
                    v = (v << 8) | (data[pos + 1 + i] & 0xff);
                }
                len = v;
                headerLen = 1 + n;
            }
            if (tag != 2 || len > data.length - pos - headerLen || len < 1) {
                break;
            }
            int bodyStart = pos + headerLen;
            if (!bodyWellFormed(data, bodyStart, (int) len)) {
                break;
            }
            boolean v6 = (data[bodyStart] & 0xff) == 6;
            byte[] packet = new byte[headerLen + (int) len];
            System.arraycopy(data, pos, packet, 0, packet.length);
            out.add(packet);
            pos = bodyStart + (int) len;
            if (v6) {
                break; // version 6: emit one entry (reported as unsupported) and stop reading
            }
        }
        return out;
    }

    /** Structure check of a signature packet body: for versions 4 and 5 both subpacket areas and every subpacket length must fit in the body. Other versions are left to the library. */
    private static boolean bodyWellFormed(byte[] d, int start, int len) {
        int version = d[start] & 0xff;
        if (version != 4 && version != 5) {
            return true; // version 5 uses the same two-byte area lengths as version 4
        }
        int end = start + len;
        int p = start + 4; // version, type, public-key algorithm, hash algorithm
        for (int area = 0; area < 2; area++) {
            if (p + 2 > end) {
                return false;
            }
            int areaLen = ((d[p] & 0xff) << 8) | (d[p + 1] & 0xff);
            p += 2;
            if (areaLen > end - p) {
                return false;
            }
            int q = p;
            int areaEnd = p + areaLen;
            while (q < areaEnd) {
                int l0 = d[q] & 0xff;
                long sub;
                if (l0 < 192) {
                    sub = l0;
                    q += 1;
                } else if (l0 < 255) {
                    if (q + 2 > areaEnd) {
                        return false;
                    }
                    sub = ((l0 - 192L) << 8) + (d[q + 1] & 0xff) + 192;
                    q += 2;
                } else {
                    if (q + 5 > areaEnd) {
                        return false;
                    }
                    sub = ((d[q + 1] & 0xffL) << 24) | ((d[q + 2] & 0xff) << 16) | ((d[q + 3] & 0xff) << 8) | (d[q + 4] & 0xff);
                    q += 5;
                }
                if (sub < 1 || sub > areaEnd - q) {
                    return false;
                }
                q += (int) sub;
            }
            p = areaEnd;
        }
        return p + 2 <= end;
    }
}
