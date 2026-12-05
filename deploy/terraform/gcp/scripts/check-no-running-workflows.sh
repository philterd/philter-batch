#!/usr/bin/env bash
# Fails while any Argo workflow in the Philter Batch namespace has not finished: Pending, Running (which includes a
# run waiting at a gate), or not yet given a phase. Terraform runs it before destroying the stack; the operator can
# run it first. Needs gcloud, signed in with access to the cluster, and kubectl.
#
# Usage:
#   check-no-running-workflows.sh --server https://<cluster DNS endpoint> --namespace NS
#
# Exit codes: 0 no workflow is running, 1 at least one is, 2 usage or the cluster could not be asked.
set -euo pipefail

server="" namespace=""
die() { printf 'check-no-running-workflows: %s\n' "$*" >&2; exit 2; }

while [ $# -gt 0 ]; do
  case "$1" in
    --server) server="${2:?}"; shift 2 ;;
    --namespace) namespace="${2:?}"; shift 2 ;;
    -h|--help) sed -n '2,9p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) die "unknown argument: $1" ;;
  esac
done
{ [ -n "$server" ] && [ -n "$namespace" ]; } || die "--server and --namespace are required"

tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
token="$(gcloud auth print-access-token)" || die "could not get an access token from gcloud"
# The token is passed in a kubeconfig of its own, so it is not on the command line and the operator's is not changed.
export KUBECONFIG="$tmp/kubeconfig"
kubectl config set-cluster gke --server="$server" >/dev/null
kubectl config set-credentials gke --token="$token" >/dev/null
kubectl config set-context gke --cluster=gke --user=gke >/dev/null
kubectl config use-context gke >/dev/null

if ! out="$(kubectl get workflows.argoproj.io -n "$namespace" \
    -o 'custom-columns=NAME:.metadata.name,PHASE:.status.phase' --no-headers 2>"$tmp/err")"; then
  if grep -q "the server doesn't have a resource type" "$tmp/err"; then
    printf 'No Argo Workflows resources in the cluster: nothing is running.\n'
    exit 0
  fi
  cat "$tmp/err" >&2
  die "could not list workflows in $namespace"
fi

running="$(printf '%s\n' "$out" | awk 'NF && ($2 == "Pending" || $2 == "Running" || $2 == "<none>") { print $1 " (" $2 ")" }')"
if [ -n "$running" ]; then
  printf 'Workflows still running in %s:\n%s\n' "$namespace" "$running" >&2
  printf 'Wait for them, or stop one deliberately with kubectl delete workflow -n %s <name>; its run resumes on a new stack with submit.\n' "$namespace" >&2
  exit 1
fi
printf 'No workflow is running in %s.\n' "$namespace"
