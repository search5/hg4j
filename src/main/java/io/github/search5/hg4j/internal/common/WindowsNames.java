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
package io.github.search5.hg4j.internal.common;

import java.nio.file.Path;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Detects name components that would not become the same name if created on a Windows file system: separators and drive
 * letters, alternate-stream characters, device names, and trailing dots or spaces that Windows strips.
 *
 * <p>Applies only where a repository path is created as a file under its own name; the storage and exchange path rules are
 * unchanged.
 */
public final class WindowsNames {
    private static final Pattern DEVICE = Pattern.compile("(?:con|prn|aux|nul|com[0-9]|lpt[0-9])(?:\\..*)?");
    private static final String FORBIDDEN = "\\:<>\"|?*";

    private WindowsNames() {}

    /**
     * Tells whether {@code part}, one component split at {@code /}, can be created on Windows under exactly that name.
     *
     * @param part one path component
     * @return {@code true} if Windows creates the component under that name
     */
    public static boolean safe(String part) {
        for (int i = 0; i < part.length(); i++) {
            char c = part.charAt(i);
            if (c < 0x20 || FORBIDDEN.indexOf(c) >= 0) {
                return false;
            }
        }
        if (part.endsWith(".") || part.endsWith(" ")) {
            return false;
        }
        return !DEVICE.matcher(part.toLowerCase(Locale.ROOT)).matches();
    }

    /**
     * Tells whether the file system of {@code base} is a Windows one (separator {@code \}).
     *
     * @param base file or directory the check applies to
     * @return {@code true} if the file system is a Windows one
     */
    public static boolean appliesTo(Path base) {
        return base.getFileSystem().getSeparator().equals("\\");
    }
}
