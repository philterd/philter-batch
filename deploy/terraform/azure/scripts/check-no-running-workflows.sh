#!/usr/bin/env bash
# Fails while any Argo workflow in the Philter Batch namespace has not finished: Pending, Running (which includes a
# run waiting at a gate), or not yet given a phase. Terraform runs it before destroying the stack; the operator can
# run it first. Needs the Azure CLI, signed in with access to the cluster, and kubectl.
#
# Usage:
#   check-no-running-workflows.sh --server https://<address> --ca-data <cluster CA, base64 PEM> \
#     [--tls-server-name <private FQDN>] --namespace NS
#
# Exit codes: 0 no workflow is running, 1 at least one is, 2 usage or the cluster could not be asked.
set -euo pipefail

server="" ca_data="" server_name="" namespace=""
die() { printf 'check-no-running-workflows: %s\n' "$*" >&2; exit 2; }

while [ $# -gt 0 ]; do
  case "$1" in
    --server) server="${2:?}"; shift 2 ;;
    --ca-data) ca_data="${2:?}"; shift 2 ;;
    --tls-server-name) server_name="${2:?}"; shift 2 ;;
    --namespace) namespace="${2:?}"; shift 2 ;;
    -h|--help) sed -n '2,10p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) die "unknown argument: $1" ;;
  esac
done
{ [ -n "$server" ] && [ -n "$ca_data" ] && [ -n "$namespace" ]; } || die "--server, --ca-data, and --namespace are required"

tmp="$(mktemp -d)"; trap 'rm -rf "$tmp"' EXIT
# A token for AKS's Entra ID application, the audience of the cluster's API.
token="$(az account get-access-token --resource 6dae42f8-4368-4678-94ff-3960e28e3630 --query accessToken \
  --output tsv)" || die "could not get an access token from the Azure CLI"
# The token is passed in a kubeconfig of its own, so it is not on the command line and the operator's is not changed.
export KUBECONFIG="$tmp/kubeconfig"
kubectl config set-cluster aks --server="$server" >/dev/null
kubectl config set clusters.aks.certificate-authority-data "$ca_data" >/dev/null
[ -n "$server_name" ] && kubectl config set-cluster aks --tls-server-name="$server_name" >/dev/null
kubectl config set-credentials aks --token="$token" >/dev/null
kubectl config set-context aks --cluster=aks --user=aks >/dev/null
kubectl config use-context aks >/dev/null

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
