FROM gcr.io/oss-fuzz-base/base-builder-jvm@sha256:576d8a553c8c4b4fc5c31228bced79c3f0550877644024837258ae03ad064ac6

# No Maven or JDK 25 needed — build.sh compiles only the 4 vendored
# utility classes with javac. JDK version is auto-detected (17 or 21).

COPY . $SRC/project
WORKDIR $SRC/project
COPY .clusterfuzzlite/build.sh $SRC/
