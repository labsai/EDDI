#!/usr/bin/env bash
# Installs the Maven distribution that .mvn/wrapper/maven-wrapper.properties pins,
# retrying the download. CI only; run it from any directory, before the first
# Maven wrapper call of a job and after the JDK is set up.
#
# Why: mvnw fetches the distribution with a single wget and no retry. One failed
# request to repo.maven.apache.org failed whole jobs (Build & Test,
# Integration Tests, CodeQL) and pushed PRs out of the merge queue.
#
# What is verified, and when: the workflows cache only the downloaded zip
# (~/.m2/wrapper/ci-zip), never the extracted Maven. On every run this script
#   1. checks the zip's SHA-256 against distributionSha256Sum from the checked-out
#      properties file (a missing checksum fails the job). A cached zip that does
#      not match is deleted and downloaded again; a download that does not match
#      fails the job without retrying.
#   2. deletes whatever is in the Maven home mvnw will use
#      (~/.m2/wrapper/dists/<name>/<hash>) and unpacks the verified zip there.
#      mvnw runs an existing Maven home without checking it, so nothing in that
#      directory is ever kept from an earlier run or a cache.
#   3. runs `mvnw --version` and requires mvnw to report that it found this
#      directory. If a wrapper upgrade changes how mvnw computes the path, the job
#      fails here instead of mvnw silently downloading a second copy. If Maven
#      does not start, the directory is removed again and the job fails.
# Every later Maven call in the job finds that directory and downloads nothing.
#
# The install path uses mvnw's own hash_string function, read from mvnw.
set -uo pipefail

cd "$(dirname "$0")/../.." || exit 1

attempts="${MVNW_INSTALL_ATTEMPTS:-5}"
delay="${MVNW_INSTALL_DELAY_SECONDS:-15}"

fail() {
  echo "::error::$1"
  exit 1
}

trim() { printf '%s' "${1-}" | tr -d '[:space:]'; }

distributionUrl='' distributionSha256Sum=''
while IFS='=' read -r key value; do
  case "${key-}" in
  distributionUrl) distributionUrl=$(trim "${value-}") ;;
  distributionSha256Sum) distributionSha256Sum=$(trim "${value-}") ;;
  esac
done <.mvn/wrapper/maven-wrapper.properties

[ -n "$distributionUrl" ] || fail "distributionUrl is missing from .mvn/wrapper/maven-wrapper.properties"
[ -n "$distributionSha256Sum" ] || fail "distributionSha256Sum is missing from .mvn/wrapper/maven-wrapper.properties; CI will not install an unverified Maven"

# The same MVNW_REPOURL rewrite as mvnw, so both compute the same install path.
repoPattern=/org/apache/maven/
[ -z "${MVNW_REPOURL-}" ] || distributionUrl="$MVNW_REPOURL$repoPattern${distributionUrl#*"$repoPattern"}"
case "$distributionUrl" in
*/apache-maven-*-bin.zip) ;;
*) fail "only a plain apache-maven-*-bin.zip distributionUrl is supported, found '$distributionUrl'" ;;
esac

zipName="${distributionUrl##*/}"
distName="${zipName%.zip}"
distName="${distName%-bin}"

eval "$(sed -n '/^hash_string() {$/,/^}$/p' mvnw)"
command -v hash_string >/dev/null 2>&1 || fail "could not read hash_string from mvnw"

mavenUserHome="${MAVEN_USER_HOME:-${HOME}/.m2}"
distsDir="$mavenUserHome/wrapper/dists/$distName"
mavenHome="$distsDir/$(hash_string "$distributionUrl")"
zipDir="$mavenUserHome/wrapper/ci-zip"
zip="$zipDir/$zipName"

sha256_matches() {
  printf '%s  %s\n' "$distributionSha256Sum" "$1" | sha256sum -c --status -
}

mkdir -p -- "$zipDir" "$distsDir" || fail "cannot create $zipDir or $distsDir"

if [ -f "$zip" ] && ! sha256_matches "$zip"; then
  echo "::warning::The cached $zipName does not match distributionSha256Sum; deleting it and downloading it again"
  rm -f -- "$zip"
fi

if [ -f "$zip" ]; then
  echo "Using the cached $zipName (SHA-256 verified)"
else
  part="$zip.part"
  for ((i = 1; i <= attempts; i++)); do
    rm -f -- "$part"
    # --max-time: a stalled download must fail this attempt, not hang the job.
    if curl --fail --location --show-error --silent --connect-timeout 30 --max-time 300 \
      --output "$part" "$distributionUrl"; then
      if sha256_matches "$part"; then
        mv -f -- "$part" "$zip" || fail "cannot move the download to $zip"
        echo "Downloaded $zipName (SHA-256 verified)"
        break
      fi
      rm -f -- "$part"
      fail "the downloaded $zipName does not match distributionSha256Sum; it may be compromised"
    fi
    if ((i < attempts)); then
      echo "::warning::Maven distribution download failed (attempt ${i}/${attempts}); retrying in ${delay}s"
      sleep "$delay"
      delay=$((delay * 2))
    fi
  done
  rm -f -- "$part"
  [ -f "$zip" ] || fail "Could not download the Maven distribution after ${attempts} attempts"
fi

# Whatever is in the Maven home is discarded, cache hit or not: mvnw would run it unchecked.
rm -rf -- "$mavenHome" || fail "cannot remove the existing Maven home $mavenHome"
[ ! -e "$mavenHome" ] || fail "the existing Maven home $mavenHome is still there after removal"
unpackDir="$(mktemp -d "$distsDir/unpack.XXXXXX")" || fail "cannot create a temporary directory in $distsDir"
trap 'rm -rf -- "$unpackDir"' EXIT
unzip -q "$zip" -d "$unpackDir" || fail "cannot unzip $zip"
[ -f "$unpackDir/$distName/bin/mvn" ] || fail "$zipName does not contain $distName/bin/mvn"
printf '%s\n' "$distributionUrl" >"$unpackDir/$distName/mvnw.url"
mv -- "$unpackDir/$distName" "$mavenHome" || fail "cannot move Maven to $mavenHome"

if ! output="$(MVNW_VERBOSE=true timeout 300 ./mvnw --version 2>&1)"; then
  printf '%s\n' "$output"
  rm -rf -- "$mavenHome"
  fail "Maven from the verified $zipName did not start; removed $mavenHome"
fi
printf '%s\n' "$output"
case "$output" in
*"found existing MAVEN_HOME at $mavenHome"*) ;;
*)
  rm -rf -- "$mavenHome"
  fail "mvnw did not use $mavenHome; its install path no longer matches this script, update it together with the wrapper"
  ;;
esac
