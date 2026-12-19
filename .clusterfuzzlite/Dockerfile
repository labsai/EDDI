FROM gcr.io/oss-fuzz-base/base-builder-jvm@sha256:a98724acb6cbbccc808a7b41e9b6175d998d3431f6cd180324b274b3e601dca3

# No Maven or JDK 25 needed — build.sh compiles only the 4 vendored
# utility classes with javac. JDK version is auto-detected (17 or 21).

COPY . $SRC/project
WORKDIR $SRC/project
COPY .clusterfuzzlite/build.sh $SRC/
