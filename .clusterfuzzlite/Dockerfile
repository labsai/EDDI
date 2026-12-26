FROM gcr.io/oss-fuzz-base/base-builder-jvm@sha256:ee86f36fffe47b26923b1fc2967021daf408c92115c06e5ec1fe40286790b5a8

# No Maven or JDK 25 needed — build.sh compiles only the 4 vendored
# utility classes with javac. JDK version is auto-detected (17 or 21).

COPY . $SRC/project
WORKDIR $SRC/project
COPY .clusterfuzzlite/build.sh $SRC/
