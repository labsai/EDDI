FROM gcr.io/oss-fuzz-base/base-builder-jvm@sha256:24121c4fece3bf950c98b214dcf89969fadcd2695f8eccdedcef66caf977785a

# No Maven or JDK 25 needed — build.sh compiles only the 4 vendored
# utility classes with javac. JDK version is auto-detected (17 or 21).

COPY . $SRC/project
WORKDIR $SRC/project
COPY .clusterfuzzlite/build.sh $SRC/
