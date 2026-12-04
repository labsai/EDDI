#!/usr/bin/env bash
# Installs the Maven distribution that .mvn/wrapper/maven-wrapper.properties pins,
# retrying the download. CI only; run it from any directory, before the first
# Maven wrapper call of a job and after the JDK is set up.
#
# Why: mvnw fetches the distribution with a single wget and no retry. One failed
# request to repo.maven.apache.org failed whole jobs (Build & Test,
# Integration Tests, CodeQL) and pushed PRs out of the merge queue.
#
# How: it runs `mvnw --version` until that succeeds. The wrapper itself computes
# the install directory (~/.m2/wrapper/dists/<name>/<hash>), checks the archive
# against distributionSha256Sum and moves it into place, so nothing here
# re-implements that or can drift from it on a wrapper upgrade. Once installed,
# every later Maven call in the job finds it and downloads nothing. When the
# workflow restored the distribution from the cache, the first attempt succeeds
# at once.
#
# MVNW_VERBOSE=true makes the wrapper print wget's own error (HTTP status, DNS,
# reset), which its quiet default hides behind "Failed to fetch".
set -uo pipefail

cd "$(dirname "$0")/../.." || exit 1

attempts="${MVNW_INSTALL_ATTEMPTS:-5}"
delay="${MVNW_INSTALL_DELAY_SECONDS:-15}"

for ((i = 1; i <= attempts; i++)); do
  # timeout: a stalled download must fail this attempt, not hang the job.
  if MVNW_VERBOSE=true timeout 300 ./mvnw --version; then
    exit 0
  fi
  if ((i < attempts)); then
    echo "::warning::Maven wrapper distribution download failed (attempt ${i}/${attempts}); retrying in ${delay}s"
    sleep "$delay"
    delay=$((delay * 2))
  fi
done

echo "::error::Could not install the Maven wrapper distribution after ${attempts} attempts"
exit 1
