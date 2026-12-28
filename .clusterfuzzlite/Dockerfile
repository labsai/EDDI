FROM gcr.io/oss-fuzz-base/base-builder-jvm@sha256:0f037a47b9fe61e5eba0351a329c49255b788e31e1f5293d9f402a0d9c958258

# No Maven or JDK 25 needed — build.sh compiles only the 4 vendored
# utility classes with javac. JDK version is auto-detected (17 or 21).

COPY . $SRC/project
WORKDIR $SRC/project
COPY .clusterfuzzlite/build.sh $SRC/
