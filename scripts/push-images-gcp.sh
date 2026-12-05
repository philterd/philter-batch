#!/usr/bin/env bash
# Copies the images pinned in deploy/helm/philter-batch/images.yaml, by digest, into a Google Artifact Registry
# Docker repository.
#
#   scripts/push-images-gcp.sh <project> <region> [repository]
#
# The repository defaults to philter-batch, so images land at <region>-docker.pkg.dev/<project>/philter-batch/<path>,
# where <path> is each image's `repository` in images.yaml. A missing repository is created with immutable tags. An
# existing one must have immutable tags, or the script stops. An image already there is skipped, so the script can be
# run again. An image with no digest in images.yaml is skipped with a note, and fluent-bit (used only by the AWS
# Terraform) is not copied.
#
# PHILTER_BATCH_IMAGE=<image>@sha256:<digest> copies philter-batch from there instead, for example a build you pushed
# to your own registry before the image is published.
#
# Needs the gcloud CLI, signed in with permission to create the repository and write to it, and crane
# (https://github.com/google/go-containerregistry).
set -euo pipefail

[ $# -ge 2 ] || { echo "usage: $0 <project> <region> [repository]" >&2; exit 1; }
project="$1"; region="$2"; repo="${3:-philter-batch}"
images="$(dirname "$0")/../deploy/helm/philter-batch/images.yaml"
host="$region-docker.pkg.dev"
registry="$host/$project/$repo"

if immutable="$(gcloud artifacts repositories describe "$repo" --project "$project" --location "$region" \
    --format='value(dockerConfig.immutableTags)' 2>/dev/null)"; then
  # Pushed to only if its tags are immutable, so a tag cannot be moved under it.
  if [ "$immutable" != True ]; then
    echo "push-images-gcp: $registry exists without immutable tags; not pushing to it" >&2
    exit 1
  fi
else
  gcloud artifacts repositories create "$repo" --project "$project" --location "$region" \
    --repository-format docker --immutable-tags --description "Philter Batch images, copied by digest" >/dev/null
fi

# The login goes to a temporary configuration, removed on exit, not to ~/.docker/config.json.
DOCKER_CONFIG="$(mktemp -d)"; export DOCKER_CONFIG
trap 'rm -rf "$DOCKER_CONFIG"' EXIT
gcloud auth print-access-token | crane auth login "$host" -u oauth2accesstoken --password-stdin

# images.yaml: under `images:`, a two-space-indented name, then four-space-indented source, tag, digest, repository.
awk 'function v(x) { gsub(/"/, "", x); return x == "" ? "-" : x }
     /^  [a-z]/ { if (n) print n, s, t, d, r; n = $1; sub(/:$/, "", n); s = t = d = r = "-" }
     /^    source:/ { s = v($2) } /^    tag:/ { t = v($2) } /^    digest:/ { d = v($2) } /^    repository:/ { r = v($2) }
     END { if (n) print n, s, t, d, r }' "$images" > "$DOCKER_CONFIG/images"
# Read on descriptor 3, so no command in the loop can consume the list from standard input.
while read -r name source tag digest repository <&3; do
  [ "$name" = fluent-bit ] && continue
  ref="$source@$digest"
  if [ "$name" = philter-batch ] && [ -n "${PHILTER_BATCH_IMAGE:-}" ]; then
    ref="$PHILTER_BATCH_IMAGE"; digest="${ref##*@}"
  fi
  if [ "$digest" = - ]; then
    echo "Skipping $name: images.yaml has no digest for it (set PHILTER_BATCH_IMAGE for philter-batch)."
    continue
  fi
  if [ "$(crane digest "$registry/$repository:$tag" 2>/dev/null)" = "$digest" ]; then
    echo "$name is already in $registry at $digest."
  else
    crane copy "$ref" "$registry/$repository:$tag"
  fi
done 3< "$DOCKER_CONFIG/images"
