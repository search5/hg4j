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
package vectors;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.zip.Inflater;

/** Helper for comparing diff output with the reference: replaces the compressed lines of a git binary patch with the SHA-1 and length of the decompressed content (DF-16), the same normalization the reference replayer applies. */
public final class DiffText {
    private static final HexFormat HEX = HexFormat.of();

    private DiffText() {}

    public static byte[] safeNorm(String t) {
        try {
            return norm(t.getBytes(StandardCharsets.ISO_8859_1));
        } catch (Exception e) {
            return new byte[0];
        }
    }

    public static byte[] norm(byte[] data) throws Exception {
        String s = new String(data, StandardCharsets.ISO_8859_1);
        String[] lines = s.split("\n", -1);
        StringBuilder out = new StringBuilder();
        int i = 0;
        while (i < lines.length) {
            if (lines[i].equals("GIT binary patch") && i + 1 < lines.length && lines[i + 1].startsWith("literal ")) {
                int n = Integer.parseInt(lines[i + 1].substring(8));
                int j = i + 2;
                while (j < lines.length && !lines[j].isEmpty()) {
                    j++;
                }
                byte[] body = new byte[0];
                if (j > i + 2) {
                    ByteArrayOutputStream comp = new ByteArrayOutputStream();
                    for (int k = i + 2; k < j; k++) {
                        String ln = lines[k];
                        char c = ln.charAt(0);
                        int len = c <= 'Z' ? c - 64 : c - 70;
                        byte[] dec = b85(ln.substring(1));
                        comp.write(dec, 0, len);
                    }
                    Inflater inf = new Inflater();
                    inf.setInput(comp.toByteArray());
                    ByteArrayOutputStream plain = new ByteArrayOutputStream();
                    byte[] buf = new byte[8192];
                    while (!inf.finished()) {
                        int r = inf.inflate(buf);
                        if (r == 0 && (inf.needsInput() || inf.needsDictionary())) {
                            break;
                        }
                        plain.write(buf, 0, r);
                    }
                    body = plain.toByteArray();
                }
                out.append("GIT binary patch\nliteral ").append(n).append("\n<")
                        .append(HEX.formatHex(MessageDigest.getInstance("SHA-1").digest(body))).append(' ').append(body.length)
                        .append(">\n");
                i = j;
                continue;
            }
            out.append(lines[i]);
            if (i < lines.length - 1) {
                out.append('\n');
            }
            i++;
        }
        return out.toString().getBytes(StandardCharsets.ISO_8859_1);
    }

    private static final String ALPHA = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz!#$%&()*+-;<=>?@^_`{|}~";

    private static byte[] b85(String s) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int p = 0; p + 5 <= s.length(); p += 5) {
            long v = 0;
            for (int k = 0; k < 5; k++) {
                v = v * 85 + ALPHA.indexOf(s.charAt(p + k));
            }
            for (int k = 3; k >= 0; k--) {
                out.write((int) (v >> (8 * k)) & 0xff);
            }
        }
        return out.toByteArray();
    }

}
