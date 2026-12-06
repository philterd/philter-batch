#!/usr/bin/env bash
# Forwards a local port to the private API endpoint of the stack's AKS cluster, through its Azure Bastion and access
# host, and keeps running until stopped. Bastion tunnels a second local port to the access host's SSH, and SSH
# forwards the first to the API. The API's certificate names its private FQDN, so clients set it as the TLS server
# name (kubectl --tls-server-name, or the stack's kubernetes_api_server, which does it for Terraform).
#
# Usage:
#   api-tunnel.sh <resource-group> <cluster> [local-port] [ssh-private-key]
#
# The key is the private half of access_host_ssh_public_key (default ~/.ssh/id_ed25519). Needs the Azure CLI,
# signed in, with its bastion extension (az extension add --name bastion), and ssh.
set -euo pipefail

[ $# -ge 2 ] || { echo "usage: $0 <resource-group> <cluster> [local-port] [ssh-private-key]" >&2; exit 2; }
group="$1"; cluster="$2"; port="${3:-8443}"; key="${4:-$HOME/.ssh/id_ed25519}"
ssh_port=$((port + 1))

fqdn="$(az aks show --resource-group "$group" --name "$cluster" --query privateFqdn --output tsv)"
nodes="$(az aks show --resource-group "$group" --name "$cluster" --query nodeResourceGroup --output tsv)"
# AKS keeps the API's private DNS record in a zone named for the rest of the FQDN, in the nodes' resource group.
ip="$(az network private-dns record-set a show --resource-group "$nodes" --zone-name "${fqdn#*.}" \
  --name "${fqdn%%.*}" --query 'aRecords[0].ipv4Address' --output tsv)"
bastion="$(az network bastion list --resource-group "$group" --query '[0].name' --output tsv)"
host="$(az vm show --resource-group "$group" --name "$cluster-access" --query id --output tsv)"
[ -n "$ip" ] && [ -n "$bastion" ] && [ -n "$host" ] || {
  echo "api-tunnel: could not find the API's address, the Bastion, or the access host" >&2; exit 2; }

for p in "$port" "$ssh_port"; do
  if (exec 3<>"/dev/tcp/127.0.0.1/$p") 2>/dev/null; then
    echo "api-tunnel: local port $p is in use (an earlier tunnel still running?)" >&2; exit 2
  fi
done

# In its own process group, so stopping it also stops the Python process the az command starts.
setsid az network bastion tunnel --resource-group "$group" --name "$bastion" --target-resource-id "$host" \
  --resource-port 22 --port "$ssh_port" >/dev/null 2>&1 &
tunnel=$!
trap 'kill -- "-$tunnel" 2>/dev/null' EXIT
for _ in $(seq 1 30); do
  (exec 3<>"/dev/tcp/127.0.0.1/$ssh_port") 2>/dev/null && break
  kill -0 "$tunnel" 2>/dev/null || { echo "api-tunnel: the Bastion tunnel stopped" >&2; exit 2; }
  sleep 1
done

echo "Forwarding 127.0.0.1:$port to $fqdn ($ip). TLS server name: $fqdn"
# The access host is new with each stack, so its host key is accepted on first use and not kept.
ssh -N -i "$key" -p "$ssh_port" -o StrictHostKeyChecking=accept-new -o UserKnownHostsFile=/dev/null \
  -o IdentitiesOnly=yes -o ExitOnForwardFailure=yes -o ServerAliveInterval=30 -L "127.0.0.1:$port:$ip:443" azureuser@127.0.0.1
