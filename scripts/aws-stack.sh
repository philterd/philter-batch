#!/usr/bin/env bash
# Brings the AWS stack up and down through the access host's port forward, so the operator does not run the two
# applies, the port forward, and the kubeconfig by hand (docs/docs/aws.md, Apply).
#
#   scripts/aws-stack.sh up [--kubeconfig FILE] [TERRAFORM_ARGS...]
#   scripts/aws-stack.sh down [TERRAFORM_ARGS...]
#   scripts/aws-stack.sh tunnel [start|restart|stop]
#   scripts/aws-stack.sh status
#
# up      Applies the stack. With the access host (the default), the first apply runs with install_software=false
#         when there is no cluster yet; then the port forward starts, the API is waited for, and the second apply runs
#         with kubernetes_api_server=https://127.0.0.1:8443. Safe to run again. Leaves the port forward running.
# down    Starts the port forward if needed, runs the destroy check (unless allow_destroy_while_running), runs
#         terraform destroy, then stops the port forward.
# tunnel  Starts the port forward in the background, restarts it, or stops it. It reconnects when the session drops.
# status  Whether the stack, the access host, and the port forward exist.
#
# TERRAFORM_ARGS go to terraform apply or destroy, such as -var-file=customer.tfvars or -auto-approve; -var and
# -var-file also go to the terraform console that reads the variables. Terraform runs in deploy/terraform/aws, so a
# relative -var-file is found there. The kubeconfig is written to --kubeconfig, by
# default deploy/terraform/aws/.philter-batch/kubeconfig, never to ~/.kube/config. The port forward's PID and log are
# kept in that directory too. Run terraform init -backend-config=backend.hcl first.
#
# Needs Terraform, the AWS CLI with the Session Manager plugin, and kubectl.
set -euo pipefail

dir="$(cd "$(dirname "$0")/../deploy/terraform/aws" && pwd)"
state="$dir/.philter-batch"
pidfile="$state/tunnel.pid"
log="$state/tunnel.log"
port=8443
server="https://127.0.0.1:$port"

die() { printf 'aws-stack: %s\n' "$*" >&2; exit 1; }
say() { printf '==> %s\n' "$*" >&2; }
usage() { sed -n '2,24p' "$0" | sed 's/^# \{0,1\}//'; }

need() {
  local tool
  for tool in "$@"; do
    command -v "$tool" >/dev/null 2>&1 || die "$tool is not installed or not on PATH"
  done
}

# Stops a process and every process under it, such as the AWS CLI and its Session Manager plugin.
kill_tree() {
  local child
  for child in $(pgrep -P "$1" 2>/dev/null); do
    kill_tree "$child" "$2"
  done
  kill "-$2" "$1" 2>/dev/null || true
}

tf() { terraform -chdir="$dir" "$@"; }

# The arguments of TERRAFORM_ARGS that set variables, for terraform console.
var_args=()
collect_var_args() {
  var_args=()
  while [ $# -gt 0 ]; do
    case "$1" in
      -var|-var-file) var_args+=("$1" "${2:?$1 needs a value}"); shift 2 ;;
      -var=*|-var-file=*) var_args+=("$1"); shift ;;
      *) shift ;;
    esac
  done
}

# Reads the variables up needs before anything exists: region, namespace, access_host_enabled, and
# allow_destroy_while_running, from terraform.tfvars and the -var arguments.
region="" namespace="" host_enabled="" allow_running=""
read_variables() {
  local out
  # shellcheck disable=SC2016 # A Terraform expression, for terraform console, not for the shell.
  out="$(printf '%s\n' '"${var.region} ${var.namespace} ${var.access_host_enabled} ${var.allow_destroy_while_running}"' \
    | tf console ${var_args[@]+"${var_args[@]}"})" || die "terraform console failed: run terraform init -backend-config=backend.hcl in $dir"
  out="${out#\"}"; out="${out%\"}"
  read -r region namespace host_enabled allow_running <<< "$out"
  [ -n "$allow_running" ] || die "could not read the variables (got: $out)"
}

# An output's raw value, or nothing when the state has no such output or it is null.
output() {
  local value
  value="$(tf output -json "$1" 2>/dev/null)" || return 0
  [ "$value" = "null" ] && return 0
  tf output -raw "$1" 2>/dev/null || true
}

# The access host's instance ID: from the access_host_id output, or from access_host_tunnel's --target in a state
# applied before that output existed.
host_id() {
  local id tunnel
  id="$(output access_host_id)"
  if [ -z "$id" ]; then
    tunnel="$(output access_host_tunnel)"
    id="$(printf '%s\n' "$tunnel" | sed -n 's/.*--target \(i-[0-9a-f]*\).*/\1/p')"
  fi
  printf '%s\n' "$id"
}

port_open() { (exec 3<>"/dev/tcp/127.0.0.1/$port") 2>/dev/null; }

# The port forward's supervisor, when it is running. A PID reused by another process is not taken for it.
tunnel_pid() {
  local pid
  [ -f "$pidfile" ] || return 1
  pid="$(cat "$pidfile")"
  if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null \
      && ps -o args= -p "$pid" 2>/dev/null | grep -q 'aws-stack\.sh'; then
    printf '%s\n' "$pid"
  else
    rm -f "$pidfile"
    return 1
  fi
}

# Writes the kubeconfig for the cluster; with the access host, points it at the port forward. Prints the endpoint's
# host name, which the port forward connects to.
write_kubeconfig() {
  local cluster context endpoint
  cluster="$(output cluster_name)"
  [ -n "$cluster" ] || die "the state has no cluster: run up first"
  mkdir -p "$(dirname "$kubeconfig")"
  aws eks update-kubeconfig --region "$region" --name "$cluster" --kubeconfig "$kubeconfig" >/dev/null
  chmod 600 "$kubeconfig"
  context="$(KUBECONFIG="$kubeconfig" kubectl config current-context)"
  endpoint="$(KUBECONFIG="$kubeconfig" kubectl config view \
    -o jsonpath="{.clusters[?(@.name==\"$context\")].cluster.server}")"
  endpoint="${endpoint#https://}"
  [ -n "$endpoint" ] || die "the kubeconfig has no server for $context"
  if [ "$host_enabled" = "true" ]; then
    KUBECONFIG="$kubeconfig" kubectl config set-cluster "$context" --server="$server" \
      --tls-server-name="$endpoint" >/dev/null
  fi
  printf '%s\n' "$endpoint"
}

# Runs the SSM port forward, starting it again whenever the session ends, until stopped.
supervise() {
  local host_id="$1" endpoint="$2" child=""
  trap '[ -n "$child" ] && kill_tree "$child" TERM; exit 0' TERM INT
  while true; do
    printf '%s starting the port forward\n' "$(date -u +%Y-%m-%dT%H:%M:%SZ)"
    aws ssm start-session --region "$region" --target "$host_id" \
      --document-name AWS-StartPortForwardingSessionToRemoteHost \
      --parameters "{\"host\":[\"$endpoint\"],\"portNumber\":[\"443\"],\"localPortNumber\":[\"$port\"]}" &
    child=$!
    wait "$child" || true
    child=""
    sleep 3
  done
}

started_tunnel=""

start_tunnel() {
  local endpoint="$1" host_id pid
  if pid="$(tunnel_pid)"; then
    port_open && { say "The port forward is running (PID $pid)."; return 0; }
  elif port_open; then
    die "something else is listening on 127.0.0.1:$port; stop it first (another port forward?)"
  fi
  host_id="$(host_id)"
  [ -n "$host_id" ] || die "the state has no access host"
  if [ -z "${pid:-}" ]; then
    mkdir -p "$state"
    # In a process group of its own (set -m), so a Ctrl-C in the terminal reaches this script, whose exit stops the
    # port forward it started, and not the port forward directly.
    set -m
    supervise "$host_id" "$endpoint" >> "$log" 2>&1 < /dev/null &
    pid=$!
    set +m
    disown "$pid" 2>/dev/null || true
    printf '%s\n' "$pid" > "$pidfile"
    started_tunnel="$pid"
    say "Started the port forward (PID $pid; log $log)."
  fi
  for _ in $(seq 1 30); do
    port_open && return 0
    kill -0 "$pid" 2>/dev/null || die "the port forward stopped; see $log"
    sleep 2
  done
  die "the port forward did not open 127.0.0.1:$port within a minute; see $log"
}

stop_tunnel() {
  local pid
  if pid="$(tunnel_pid)"; then
    kill -TERM "$pid" 2>/dev/null || true
    for _ in 1 2 3 4 5 6 7 8 9 10; do
      kill -0 "$pid" 2>/dev/null || break
      sleep 1
    done
    kill -0 "$pid" 2>/dev/null && kill_tree "$pid" KILL
    rm -f "$pidfile"
    say "Stopped the port forward (PID $pid)."
  fi
}

# Stops a port forward this command started, if the command fails.
on_exit() {
  local status=$?
  if [ "$status" -ne 0 ] && [ -n "$started_tunnel" ]; then
    stop_tunnel
  fi
  exit "$status"
}

api_answers() {
  local tries="$1"
  for _ in $(seq 1 "$tries"); do
    if KUBECONFIG="$kubeconfig" kubectl get --raw /readyz --request-timeout=10s >/dev/null 2>&1; then
      return 0
    fi
    sleep 5
  done
  return 1
}

# Waits for the API through the port forward. A session can stay open while no longer reaching the endpoint
# ("Connection to destination port failed" in the log), so after a minute without an answer the port forward is
# started again, once.
wait_for_api() {
  local endpoint="$1"
  api_answers 6 && return 0
  if [ "$host_enabled" = "true" ] && tunnel_pid >/dev/null; then
    say "The API does not answer through the port forward: starting it again."
    stop_tunnel
    start_tunnel "$endpoint"
  fi
  api_answers 24 || die "the cluster's API did not answer through $server within a few minutes; see $log"
}

cmd_up() {
  read_variables
  need aws kubectl
  [ "$host_enabled" != "true" ] || need session-manager-plugin
  if [ "$host_enabled" != "true" ]; then
    say "No access host: one apply."
    tf apply ${tf_args[@]+"${tf_args[@]}"}
    write_kubeconfig >/dev/null
  else
    if [ -n "$(host_id)" ]; then
      say "The access host exists: skipping the first apply."
    elif [ -z "$(output cluster_name)" ]; then
      say "First apply: the network, the cluster, and the access host."
      tf apply -var install_software=false ${tf_args[@]+"${tf_args[@]}"}
    else
      # An apply with install_software=false would uninstall Argo Workflows and Philter Batch from this cluster.
      die "the cluster exists without an access host; add it with terraform apply -target=module.eks first"
    fi
    local endpoint
    endpoint="$(write_kubeconfig)"
    start_tunnel "$endpoint"
    wait_for_api "$endpoint"
    say "Second apply: Argo Workflows and Philter Batch, through the port forward."
    tf apply -var "kubernetes_api_server=$server" ${tf_args[@]+"${tf_args[@]}"}
  fi
  started_tunnel=""
  printf '\nThe stack is up. Point kubectl at it:\n\n  export KUBECONFIG=%q\n\n' "$kubeconfig"
  if [ "$host_enabled" = "true" ]; then
    printf 'The port forward keeps running in the background; scripts/aws-stack.sh down stops it.\n\n'
  fi
  printf 'The console:\n\n'
  tf output console_commands
}

cmd_down() {
  read_variables
  need aws kubectl
  [ "$host_enabled" != "true" ] || need session-manager-plugin
  local cluster destroy_server=()
  cluster="$(output cluster_name)"
  [ -n "$cluster" ] || die "the state has no cluster: nothing to destroy"
  if [ "$host_enabled" = "true" ] && [ -n "$(host_id)" ]; then
    local endpoint
    endpoint="$(write_kubeconfig)"
    start_tunnel "$endpoint"
    wait_for_api "$endpoint"
    destroy_server=(--server "$server")
  fi
  if [ "$allow_running" = "true" ]; then
    say "allow_destroy_while_running is set: skipping the check for running workflows."
  else
    say "Checking for running workflows."
    "$dir/scripts/check-no-running-workflows.sh" --cluster "$cluster" --region "$region" --namespace "$namespace" \
      ${destroy_server[@]+"${destroy_server[@]}"} \
      || die "stopped: a workflow is running or the cluster could not be asked (see above)"
  fi
  if [ ${#destroy_server[@]} -gt 0 ]; then
    tf destroy -var "kubernetes_api_server=$server" ${tf_args[@]+"${tf_args[@]}"}
  else
    tf destroy ${tf_args[@]+"${tf_args[@]}"}
  fi
  stop_tunnel
  if [ "$kubeconfig" = "$state/kubeconfig" ]; then
    rm -f "$kubeconfig"
  fi
  say "The stack is destroyed."
}

cmd_tunnel() {
  case "${1:-start}" in
    start|restart)
      [ "${1:-start}" = "restart" ] && stop_tunnel
      read_variables
      [ "$host_enabled" = "true" ] || die "access_host_enabled is false: there is no port forward"
      local endpoint
      endpoint="$(write_kubeconfig)"
      start_tunnel "$endpoint"
      started_tunnel=""
      printf 'Port forward on %s. export KUBECONFIG=%q\n' "$server" "$kubeconfig"
      ;;
    stop) stop_tunnel ;;
    *) die "tunnel takes start, restart, or stop" ;;
  esac
}

cmd_status() {
  local cluster host_id ping pid
  cluster="$(output cluster_name)"
  if [ -z "$cluster" ]; then
    printf 'Stack:        none in the state\n'
  else
    printf 'Stack:        cluster %s\n' "$cluster"
  fi
  host_id="$(host_id)"
  if [ -n "$host_id" ]; then
    read_variables
    ping="$(aws ssm describe-instance-information --region "$region" \
      --filters "Key=InstanceIds,Values=$host_id" --query 'InstanceInformationList[0].PingStatus' \
      --output text 2>/dev/null || true)"
    printf 'Access host:  %s (Session Manager: %s)\n' "$host_id" "${ping:-unknown}"
  else
    printf 'Access host:  none\n'
  fi
  if pid="$(tunnel_pid)"; then
    if port_open; then
      printf 'Port forward: running (PID %s) on %s\n' "$pid" "$server"
    else
      printf 'Port forward: started (PID %s) but %s is not open; see %s\n' "$pid" "$server" "$log"
    fi
  elif port_open; then
    printf 'Port forward: not this script'"'"'s, but something listens on 127.0.0.1:%s\n' "$port"
  else
    printf 'Port forward: not running\n'
  fi
  if [ -f "$kubeconfig" ]; then
    printf 'Kubeconfig:   %s\n' "$kubeconfig"
  fi
}

[ $# -gt 0 ] || { usage; exit 2; }
command="$1"; shift
kubeconfig="$state/kubeconfig"
tf_args=()
if [ "$command" = "up" ] || [ "$command" = "down" ]; then
  while [ $# -gt 0 ]; do
    case "$1" in
      --kubeconfig) kubeconfig="${2:?--kubeconfig needs a file}"; shift 2 ;;
      --kubeconfig=*) kubeconfig="${1#--kubeconfig=}"; shift ;;
      *) tf_args+=("$1"); shift ;;
    esac
  done
  collect_var_args ${tf_args[@]+"${tf_args[@]}"}
fi
case "$kubeconfig" in /*) ;; *) kubeconfig="$PWD/$kubeconfig" ;; esac
need terraform
[ -d "$dir/.terraform" ] || [ "$command" = "-h" ] || [ "$command" = "--help" ] \
  || die "run terraform init -backend-config=backend.hcl in $dir first"
trap on_exit EXIT
# Bash does not run the EXIT trap when a signal kills it: exit instead, so a Ctrl-C stops a port forward it started.
trap 'exit 130' INT
trap 'exit 143' TERM

case "$command" in
  up) cmd_up ;;
  down) cmd_down ;;
  tunnel) cmd_tunnel "$@" ;;
  status) cmd_status ;;
  -h|--help) usage ;;
  *) usage; exit 2 ;;
esac
