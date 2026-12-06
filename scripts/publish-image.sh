#!/usr/bin/env bash
# Builds the philter-batch image and pushes it to Docker Hub by hand (never from CI).
#   scripts/publish-image.sh 0.1.0
# A pre-release version (one with a hyphen, such as 0.1.0-rc1) may depend on snapshots; a release may not.
# Needs `docker login` with push access, and trivy. Set the printed digest in deploy/helm/philter-batch/images.yaml.
set -euo pipefail
version="${1:?give the version, such as 0.1.0}"
image="${IMAGE:-docker.io/philterd/philter-batch}:$version"
cd "$(dirname "$0")/.."

case "$version" in *-*) ;; *) ./mvnw -q -B -Prelease validate ;; esac   # refuses snapshot dependencies
if docker buildx imagetools inspect "$image" > /dev/null 2>&1; then
  echo "$image is already published" >&2; exit 1
fi
docker build --pull -t "$image" .
trivy image --scanners vuln --ignore-unfixed --severity HIGH,CRITICAL --exit-code 1 "$image"
docker push "$image"
echo "Pushed $image at $(docker buildx imagetools inspect "$image" --format '{{json .Manifest.Digest}}' | tr -d '"')"
