FROM gcr.io/oss-fuzz-base/base-builder-jvm@sha256:0cec8eedba99060b8fe93deb62a4fe0d2244f316dd31e09fee1def11aeb21a57

# No Maven or JDK 25 needed — build.sh compiles only the 4 vendored
# utility classes with javac. JDK version is auto-detected (17 or 21).

COPY . $SRC/project
WORKDIR $SRC/project
COPY .clusterfuzzlite/build.sh $SRC/
