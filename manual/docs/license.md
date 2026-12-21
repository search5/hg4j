# License

hg4j is licensed under the Apache License, Version 2.0. The full text is in the `LICENSE` file at the root of the source tree and in `META-INF/LICENSE` of the jar. Every source file carries the standard short Apache-2.0 header.

The `NOTICE` file (also in `META-INF/NOTICE`) lists the third-party libraries that hg4j needs at run time: JSpecify, Bouncy Castle, Apache MINA SSHD, SLF4J, zstd-jni and XZ for Java. They are pulled in as dependencies and are not copied into the hg4j jar. The license texts of these libraries are in the `licenses` folder of the source tree and under `META-INF/licenses` in the jar. An application that ships these libraries (for example a fat jar or a war) must also carry their license texts and notices.

The zstd-jni jar contains native builds of Zstandard, which is available under the BSD license or GPL version 2; `NOTICE` records both texts.
