#!/usr/bin/env bash
# Copies the images pinned in deploy/helm/philter-batch/images.yaml, by digest, into an Azure Container Registry.
#
#   scripts/push-images-azure.sh <registry> <resource-group> <location>
#
# Images land at <registry>.azurecr.io/<path>, where <path> is each image's `repository` in images.yaml. A missing
# registry is created with the Premium SKU (which private endpoints need) and the admin user off, in the resource
# group, which is created if missing. An existing registry must be Premium, or the script stops. Each copied image is
# locked (write and delete disabled), so its tag cannot be moved or removed. An image already there at the same
# digest is skipped, so the script can be run again. An image with no digest in images.yaml is skipped with a note,
# and fluent-bit (used only by the AWS Terraform) is not copied.
#
# PHILTER_BATCH_IMAGE=<image>@sha256:<digest> copies philter-batch from there instead, for example a build you pushed
# to your own registry before the image is published.
#
# Needs the Azure CLI, signed in with permission to create the registry and push to it (AcrPush, and Contributor on
# the registry to lock images), and crane (https://github.com/google/go-containerregistry).
set -euo pipefail

[ $# -eq 3 ] || { echo "usage: $0 <registry> <resource-group> <location>" >&2; exit 1; }
name="$1"; group="$2"; location="$3"
images="$(dirname "$0")/../deploy/helm/philter-batch/images.yaml"

if sku="$(az acr show --name "$name" --resource-group "$group" --query sku.name --output tsv 2>/dev/null)"; then
  if [ "$sku" != Premium ]; then
    echo "push-images-azure: $name is $sku; a private endpoint needs Premium. Not pushing to it." >&2
    exit 1
  fi
else
  if [ "$(az group exists --name "$group")" != true ]; then
    az group create --name "$group" --location "$location" --output none
  fi
  az acr create --name "$name" --resource-group "$group" --location "$location" --sku Premium \
    --admin-enabled false --output none
fi
registry="$(az acr show --name "$name" --resource-group "$group" --query loginServer --output tsv)"

# The login goes to a temporary configuration, removed on exit, not to ~/.docker/config.json. The token is ACR's
# refresh token for the signed-in identity; its user name is the empty GUID.
DOCKER_CONFIG="$(mktemp -d)"; export DOCKER_CONFIG
trap 'rm -rf "$DOCKER_CONFIG"' EXIT
az acr login --name "$name" --expose-token --query accessToken --output tsv \
  | crane auth login "$registry" -u 00000000-0000-0000-0000-000000000000 --password-stdin

# images.yaml: under `images:`, a two-space-indented name, then four-space-indented source, tag, digest, repository.
awk 'function v(x) { gsub(/"/, "", x); return x == "" ? "-" : x }
     /^  [a-z]/ { if (n) print n, s, t, d, r; n = $1; sub(/:$/, "", n); s = t = d = r = "-" }
     /^    source:/ { s = v($2) } /^    tag:/ { t = v($2) } /^    digest:/ { d = v($2) } /^    repository:/ { r = v($2) }
     END { if (n) print n, s, t, d, r }' "$images" > "$DOCKER_CONFIG/images"
# Read on descriptor 3, so no command in the loop can consume the list from standard input.
while read -r image source tag digest repository <&3; do
  [ "$image" = fluent-bit ] && continue
  ref="$source@$digest"
  if [ "$image" = philter-batch ] && [ -n "${PHILTER_BATCH_IMAGE:-}" ]; then
    ref="$PHILTER_BATCH_IMAGE"; digest="${ref##*@}"
  fi
  if [ "$digest" = - ]; then
    echo "Skipping $image: images.yaml has no digest for it (set PHILTER_BATCH_IMAGE for philter-batch)."
    continue
  fi
  if [ "$(crane digest "$registry/$repository:$tag" 2>/dev/null)" = "$digest" ]; then
    echo "$image is already in $registry at $digest."
  else
    crane copy "$ref" "$registry/$repository:$tag"
  fi
  az acr repository update --name "$name" --image "$repository:$tag" --write-enabled false --delete-enabled false \
    --output none
done 3< "$DOCKER_CONFIG/images"
