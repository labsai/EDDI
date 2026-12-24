FROM gcr.io/oss-fuzz-base/base-builder-jvm@sha256:545d121c0e795e5e2b86871104efe87eed9c2edbf99d615e06292b7b692e19b9

# No Maven or JDK 25 needed — build.sh compiles only the 4 vendored
# utility classes with javac. JDK version is auto-detected (17 or 21).

COPY . $SRC/project
WORKDIR $SRC/project
COPY .clusterfuzzlite/build.sh $SRC/
