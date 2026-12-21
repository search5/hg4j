# hg4j user manual (sources)

This directory holds the sources of the hg4j user manual. It is separate from the internal `docs/` directory.

## Build

The manual is built with [MkDocs](https://www.mkdocs.org/) and the Material theme.

```
pip install mkdocs mkdocs-material
mkdocs build --strict -f manual/mkdocs.yml -d /tmp/hg4j-manual-site
mkdocs serve -f manual/mkdocs.yml        # live preview at http://127.0.0.1:8000
```

`--strict` turns every warning (broken link, missing page) into an error. Do not commit the generated site.

## Checking the code samples

Every Java sample in the manual is compiled against the built jar. A sample is either a complete
compilation unit (it declares a class) or a fragment. Fragments assume the variables listed in
"Conventions" on the *Getting started* page and are wrapped in a method before compiling.

1. Build the jar: `./gradlew jar` (output `build/libs/hg4j-<version>.jar`).
2. Compile each `java` code block with `javac -Xlint:all` using the jar, the dependencies listed in
   `build.gradle.kts` and `jakarta.servlet-api` on the class path.
3. Run the complete programs (they create small repositories in a temporary directory).

## API reference

The generated Javadoc is not part of this manual: run `./gradlew javadoc` and open
`build/docs/javadoc/index.html`.
