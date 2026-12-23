# AWS

`deploy/terraform/aws` deploys a temporary Philter Batch environment into one AWS account: a VPC with no route to the
internet by default (see [Internet access](#internet-access)), or an existing VPC, an EKS cluster with a private endpoint, an on-demand node group and a Spot worker node
group, the VPC endpoints the nodes need, the workers' and the console's IAM roles bound through EKS Pod Identity, and,
with Helm, Argo Workflows and the Philter Batch chart. An operator applies it, runs the redaction through the console
([Kubernetes](kubernetes.md#run-a-job-from-the-console)), and destroys it. The documents, the output, and every run's
state stay in S3 and outlive the stack.

`terraform apply` does not start a run. Phileas runs in the worker pods; no Philter server is needed.

The stack was applied, run, and destroyed in an AWS account on 2026-12-02 without `internet_access`: once with a new
VPC and a created pseudonymization secret, and once with an existing VPC and an existing secret under a customer
managed key. On 2026-12-06 it was applied, run, and destroyed in `us-east-1` with `internet_access = true`, a new VPC,
the `0.1.0-rc1` image from Docker Hub, and an existing secret under a customer managed key, and again with
Kubernetes 1.37, the current default.

## Run a job on EKS, step by step

The whole path, from an empty account to a destroyed stack, with the default access host. Each step links to its
details below. Run the commands from the repository's root unless a step changes directory.

1. **Tools and permissions.** Terraform 1.16, the AWS CLI v2, `kubectl`, `crane` (not needed with
   `internet_access`), and the Session Manager plugin,
   with AWS credentials for the customer's account that have the [operator's permissions](#the-operators-permissions)
   and no read on the input bucket.

2. **State bucket, once per account** ([State](#state)):

    ```sh
    (cd deploy/terraform/aws/state-bucket && terraform init && \
      terraform apply -var region=us-east-1 -var bucket=example-philter-batch-tfstate && \
      terraform output -raw backend_config > ../backend.hcl)
    ```

3. **Images** ([Images](#images)). Skip this step with `internet_access = true`: the nodes pull from the public
    registries. Otherwise, copy the images into the account's ECR; until the philter-batch image is published, give
    your build's digest:

    ```sh
    PHILTER_BATCH_IMAGE=registry.example.com/philter-batch@sha256:<digest> scripts/push-images.sh us-east-1
    ```

4. **Variables** ([Variables](#variables)). In `deploy/terraform/aws`, copy `terraform.tfvars.example` to
   `terraform.tfvars` and set the region, the input and output buckets and prefixes,
   `image_digests["philter-batch"]` (the digest from step 3, or with `internet_access` the published one, until
   `images.yaml` pins it), and the worker count.

5. **Apply** ([Apply](#apply)). `scripts/aws-stack.sh up` runs both applies: the first creates the network,
    cluster, and access host; the second installs Argo and Philter Batch through the port forward, which it starts in
    the background and leaves running. It writes a kubeconfig of its own and prints the line that uses it:

    ```sh
    terraform -chdir=deploy/terraform/aws init -backend-config=backend.hcl
    scripts/aws-stack.sh up
    export KUBECONFIG="$PWD/deploy/terraform/aws/.philter-batch/kubeconfig"
    ```

6. **Run the job** ([Kubernetes](kubernetes.md#run-a-job-from-the-console)). Write `run.yaml` with `run_id`, `input`,
    and `output.mode` (the deployment sets the store and output location), and a Phileas policy. Then, with the
    console's `kubectl exec` lines from `terraform output -json console_commands`:

    ```sh
    C="kubectl exec -n philter-batch philter-batch-console-0 --"
    CI="kubectl exec -i -n philter-batch philter-batch-console-0 --"
    $CI philter-batch configure --stdin < run.yaml
    $CI philter-batch set-policy pilot-2026-11 --stdin < policy.json
    $C philter-batch submit pilot-2026-11
    $C philter-batch status pilot-2026-11                                  # until it waits on the sample
    $C philter-batch sample-report pilot-2026-11 > sample-report.html      # the customer reviews it
    $C philter-batch approve pilot-2026-11 sample --by "<reviewer>"        # or reject
    $C philter-batch status pilot-2026-11                                  # until it waits on the release
    $C philter-batch approve pilot-2026-11 release --by "<reviewer>"
    ```

    Or follow the run and decide its gates in the [terminal UI](kubernetes.md#the-terminal-ui):

    ```sh
    kubectl exec -it -n philter-batch philter-batch-console-0 -- philter-batch tui
    ```

7. **Collect the output.** Under `s3://<output_bucket>/<output_prefix>runs/<run_id>/`: `parts/` (JSONL),
   `documents/` (redacted files, in document mode), `report.json`, and `_SUCCESS`. The manifest that maps output
   IDs to input keys is in `manifest/`, which holds input keys: do not give it to the training pipeline
([formats](formats.md)).

8. **Destroy** ([Destroy](#destroy)). `scripts/aws-stack.sh down` starts the port forward if it stopped, runs the
    destroy check (it stops while a workflow is running or waiting), runs `terraform destroy`, then stops the port
    forward:

    ```sh
    scripts/aws-stack.sh down
    ```

    The buckets, the run's state and output, the state bucket, and the ECR repositories (if any) remain. At the end of the
    engagement, delete the ECR repositories (`aws ecr delete-repository --force`) and, if no longer needed, the state
    bucket.

## Internet access

`internet_access` chooses where the nodes pull images from, and whether they can reach the internet at all.

| | `internet_access = false` (default) | `internet_access = true` |
| --- | --- | --- |
| Images | The account's ECR, copied by `scripts/push-images.sh` | Their public registries, from `images.yaml`'s `source`: `docker.io/philterd/philter-batch` and `quay.io/argoproj/*` |
| Pinning | By digest | By digest, the same digests |
| Route to the internet | None | Outbound only, through one NAT gateway in a public subnet. No inbound route to the nodes. |
| VPC endpoints | `ec2`, `ecr.api`, `ecr.dkr`, `eks`, `eks-auth`, S3 (with ECR's layer bucket) | `ec2`, `eks`, `eks-auth`, S3 (with ECR's layer bucket, for EKS's add-on images, which come from EKS's ECR either way, and Docker Hub's). AWS traffic still uses them. |
| Extra cost | ECR storage while the repositories exist | The NAT gateway, by the hour and by the GB; each node pulls the philter-batch image (about 1.1 GB) through it |

With `internet_access`, the nodes, anything on the host network, and Argo's controller (in the `argo` namespace,
which has no NetworkPolicy) can reach the internet. The pods in the Philter Batch namespace, which are the ones that
read documents, cannot: the chart's NetworkPolicy, enforced by the VPC CNI, allows them only DNS, the Kubernetes API,
S3, and the Pod Identity agent, the same as without it. Choose the default when the customer requires that the environment have no
route to the internet.

Docker Hub allows 100 anonymous pulls per 6 hours per IPv4 address
([docs.docker.com/docker-hub/usage](https://docs.docker.com/docker-hub/usage/), read 2026-11-27), and every node pulls
through the NAT gateway's one address. Each node pulls the philter-batch image once (`IfNotPresent`), and a Spot node
that is replaced pulls it again. If pulls fail with "You have reached your pull rate limit", use the default (ECR)
instead.

With `create_vpc = false`, the stack creates no NAT gateway: with `internet_access`, the given subnets must already
route to the internet.

The S3 gateway endpoint's route takes all of the region's S3 traffic, so an image layer a registry serves from S3 in
the stack's region goes through the endpoint, not the NAT gateway. From inside AWS, Docker Hub (and `cr.fluentbit.io`,
which it backs) redirects layer downloads to its bucket `docker-images-prod` in `us-east-1` (seen on EKS on
2026-12-06), so with `internet_access` the endpoint's policy also allows `s3:GetObject` on the buckets in
`registry_layer_buckets`, by default that one. quay.io served its layers from its CDN in the same test. If Docker
changes the bucket, pulls fail with an error from a GET to the new bucket in the pod's events: add it to
`registry_layer_buckets`.

## What it creates, and what it does not

| Created | Notes |
| --- | --- |
| VPC, one private subnet per availability zone (2 by default), one route table | By default no internet gateway and no NAT gateway: the route table holds only the local and S3 gateway routes, and Terraform removes any other route added later. Skipped with `create_vpc = false`. |
| Internet gateway, public subnet (the VPC's last /20), Elastic IP, NAT gateway | Only with `internet_access` and `create_vpc`. The private route table then holds one more route, `0.0.0.0/0` to the NAT gateway. |
| S3 gateway endpoint | Its policy allows only the input (read), the output prefix (read and write), ECR's layer bucket `prod-<region>-starport-layer-bucket`, which EKS's add-on images (the VPC CNI, kube-proxy, the Pod Identity agent) are pulled from with `internet_access` too, and with `internet_access` the registries' layer buckets (`registry_layer_buckets`, read only). |
| Interface endpoints, private DNS on | `ec2`, `eks`, `eks-auth`, `ecr.api` and `ecr.dkr` (without `internet_access`), for the access host `ssm`, `ssmmessages`, `ec2messages`, with a pseudonymization secret `secretsmanager` (with `internet_access` too, so the pods' network policy allows Secrets Manager at the VPC's addresses only), and with `pod_logs` (the default) `logs` (with `internet_access` too, so the logs do not cross the NAT gateway). |
| EKS cluster | Kubernetes 1.37, private endpoint, `API` authentication mode, standard support only, all control plane log types to a log group the stack owns. |
| Add-ons | VPC CNI with `enableNetworkPolicy`, kube-proxy, EKS Pod Identity agent, CoreDNS, at EKS's default version for the Kubernetes version unless `addon_versions` pins them. |
| Node groups | `system`: on demand, label `philterd.ai/node-pool=system`. `workers`: Spot, label `philterd.ai/node-pool=workers`, taint `philterd.ai/node-pool=workers:NoSchedule`. IMDSv2 with a hop limit of 1, encrypted gp3 volumes. |
| Placement | Set in the chart values the stack passes, not by the charts' defaults. On `system`: Argo's controller and CRD installer, the console, and the workflow's preflight, inventory, gate, and finalize steps. On `workers`, with a toleration for its taint: the sample pod and the worker pods. CoreDNS runs on `system`; the add-ons that run on every node (the VPC CNI, kube-proxy, and the Pod Identity agent) run on both. |
| Access entry | The operator's role or user, as cluster admin. |
| IAM roles | Workers, console, cluster, nodes, access host, and with `pod_logs` Fluent Bit's. |
| Pod logs | With `pod_logs` (the default): the log group `/philter-batch/<name>/pods`, and Fluent Bit (chart 0.58.3, image 5.1.5) in `fluent-bit`, on every node. See [Pod logs](#pod-logs). |
| Access host | A `t3.micro` with no public address and no inbound rules, for an SSM port forward to the private endpoint. Skipped with `access_host_enabled = false`. |
| Helm releases | Fluent Bit (with `pod_logs`) in `fluent-bit`; Argo Workflows (chart 2.0.18, v4.1.6, no server) in `argo`; Philter Batch in `philter-batch`. |
| Output bucket | Only with `create_output_bucket = true`; kept on destroy. |
| Pseudonymization secret | Only with `create_pseudonymization_secret = true`: a Secrets Manager secret with a random value of 64 letters and digits, written through `secret_string_wo` so it is in neither the plan nor the state; no rotation; kept on destroy. |

Not created: the input bucket (only referenced), the ECR repositories (`scripts/push-images.sh`, without
`internet_access`), the state bucket
(`state-bucket/`), load balancers, ingress, or persistent volumes. Nothing in the cluster creates AWS resources.

The interface endpoints are those AWS lists for private clusters
([private-clusters.html](https://docs.aws.amazon.com/eks/latest/userguide/private-clusters.html), read 2026-11-26)
that this stack uses: `ec2` (the VPC CNI and node names), `ecr.api` and `ecr.dkr` (images), `eks`, `eks-auth`
(Pod Identity), and `logs` (pod logs). Not created, because nothing here uses them: `sts` and `oidc-eks` (IRSA),
`elasticloadbalancing`, `xray`, `acm`, `route53`, and `autoscaling`. The SSM endpoints are from
[setup-create-vpc.html](https://docs.aws.amazon.com/systems-manager/latest/userguide/setup-create-vpc.html).

## Prerequisites

On the operator's machine: Terraform 1.16, the AWS CLI v2, `kubectl`, and, with the access host (the default), the
[Session Manager plugin](https://docs.aws.amazon.com/systems-manager/latest/userguide/session-manager-working-with-install-plugin.html).
`scripts/push-images.sh` also needs [crane](https://github.com/google/go-containerregistry).

### The operator's permissions

The operator's role is outside this module. It needs to create and delete everything in the table above, and nothing
on the documents. At minimum:

- EKS: clusters, node groups, add-ons (`eks:DescribeAddonVersions`), access entries and access policy associations,
  Pod Identity associations.
- EC2: VPCs, subnets, route tables, security groups and rules, VPC endpoints, launch templates, instances, and
  with `internet_access` internet gateways, NAT gateways, and Elastic IPs,
  `ec2:DescribeNetworkInterfaces` and `ec2:DeleteNetworkInterface` (the destroy-time cleanup), and the `Describe*`
  calls Terraform makes.
- IAM: create, tag, and delete the six roles, their inline policies, attachments, and the access host's instance
  profile; `iam:PassRole` on the cluster, node, and access host roles; `iam:GetRole` on its own role
  (`aws_iam_session_context`).
- CloudWatch Logs: create, tag, set the retention of, and delete `/aws/eks/<name>/cluster` and
  `/philter-batch/<name>/pods`, and with `pod_logs.kms_key_arn`, `kms:DescribeKey` on that key, which CloudWatch Logs
  requires of whoever creates a log group with a key.
- SSM: `ssm:GetParameter` on `/aws/service/ami-amazon-linux-latest/*`; `ssm:StartSession` on the access host with
  the `AWS-StartPortForwardingSessionToRemoteHost` document, and `ssm:TerminateSession` on its own sessions.
- ECR (not with `internet_access`): for `push-images.sh`, `ecr:GetAuthorizationToken`, and on the Philter Batch repositories
  `ecr:DescribeRepositories`, `ecr:CreateRepository`, `ecr:BatchGetImage`, `ecr:BatchCheckLayerAvailability`,
  `ecr:InitiateLayerUpload`, `ecr:UploadLayerPart`, `ecr:CompleteLayerUpload`, and `ecr:PutImage`; for the plan,
  `ecr:DescribeImages` on them.
- S3: on the state bucket only, `s3:ListBucket`, and `s3:GetObject`, `s3:PutObject`, `s3:DeleteObject` on the state
  key and its `.tflock` object. With `create_output_bucket`, creating and configuring that bucket.
- KMS: with `secrets_kms_key_arn`, `kms:DescribeKey` and `kms:CreateGrant` on it.
- Secrets Manager: with `pseudonymization_secret_arn`, `secretsmanager:DescribeSecret` on it (for its KMS key; never
  its value). With `create_pseudonymization_secret`, `secretsmanager:CreateSecret`, `TagResource`, `PutSecretValue`,
  `DescribeSecret`, `GetResourcePolicy`, and `GetSecretValue` on `<name>-pseudonymization-*` (the AWS provider
  refreshes the secret's version with `GetSecretValue`; the value is not kept in the state), and
  `kms:GenerateDataKey` and `kms:Decrypt` on `pseudonymization_secret_kms_key_arn` if set.
- STS: `sts:GetCallerIdentity`.

No read on the input bucket: Terraform only names it. Add an explicit deny to the operator's role so nothing else
grants it:

```json
{"Effect": "Deny", "Action": ["s3:GetObject", "s3:GetObjectVersion"], "Resource": "arn:aws:s3:::<input bucket>/*"}
```

The operator is cluster admin, and so can still start a pod as the workers' service account and act with the workers'
role. The IAM boundary keeps the documents out of the operator's own AWS credentials; it does not stop a cluster admin.
The console cannot do it on the operator's behalf: Argo runs only workflows that reference a `WorkflowTemplate`
(`templateReferencing: Strict`).

The console's `sample-report` prints the redacted sample report to the operator's terminal. It holds redacted text
only.

## State

State goes to an S3 bucket in the customer's account, created once per account with `state-bucket/` (versioned,
encrypted, public access blocked, TLS only, `prevent_destroy`). It is not part of the stack.

```sh
cd deploy/terraform/aws/state-bucket
terraform init
terraform apply -var region=us-east-1 -var bucket=example-philter-batch-tfstate
terraform output -raw backend_config > ../backend.hcl
```

The bootstrap's own state is local; keep it with the engagement, or discard it and delete the bucket by hand at the end
of the engagement (`aws s3 rb s3://<bucket> --force` after removing its versions). `backend.hcl` and `*.tfvars` are
ignored by git: an engagement's values stay with the engagement.

## Images

With `internet_access`, the nodes pull each image from its `source` in `images.yaml`, by digest, and nothing needs
copying. Without it (the default), the nodes cannot reach the internet, so every image comes from the account's ECR,
copied by digest beforehand:

```sh
scripts/push-images.sh us-east-1
```

It copies into the ECR of the account your AWS CLI credentials belong to; see
[Kubernetes](kubernetes.md#images) for what it does and for copying a philter-batch build before the image is
published.

The stack reads `deploy/helm/philter-batch/images.yaml` for the sources, repositories, tags, and digests, and without
`internet_access` looks each image up in ECR at plan time, so a missing image fails the plan. While `images.yaml` does not pin a
`philter-batch` digest, give it in `image_digests`; a digest given for an image that `images.yaml` pins must equal it.
`images.yaml` includes Argo's CRD installer (`argo-workflows-crdinstaller`), which Argo's chart runs as a Job before
installing, and Fluent Bit (`fluent-bit`), which is looked up only with `pod_logs`.

## Variables

Copy `terraform.tfvars.example` to `terraform.tfvars`. Required: `region`, `input_bucket`, `output_bucket`, and, until
the philter-batch image is published, `image_digests["philter-batch"]`.

| Variable | Default | Meaning |
| --- | --- | --- |
| `input_bucket`, `input_prefix` | required, `""` | The documents. Only referenced. |
| `input_kms_key_arns` | `[]` | SSE-KMS keys of the input; the workers may decrypt, through S3 only. |
| `output_bucket`, `output_prefix` | required, `philter-batch/` | Where runs write. Must not overlap the input. |
| `output_kms_key_arns` | `[]` | SSE-KMS keys of the output. |
| `create_output_bucket` | `false` | Create the output bucket (versioned, encrypted, kept on destroy). |
| `pseudonymization_secret_arn` | null | An existing Secrets Manager secret in this account and region that keys `FPE_ENCRYPT_REPLACE`, `CRYPTO_REPLACE`, `HMAC_SHA256_REPLACE`, and a date filter's `shiftKey` ([configuration](configuration.md#pseudonymization-secret)). The workers' role gets `secretsmanager:GetSecretValue` on this ARN only and, if the secret has a customer managed key, `kms:Decrypt` on it through Secrets Manager for this secret only. Terraform never reads or changes the value and never deletes the secret. |
| `create_pseudonymization_secret` | `false` | Create the secret instead (see [What it creates](#what-it-creates-and-what-it-does-not)). Setting it and `pseudonymization_secret_arn` is refused; setting neither leaves the feature off, and keyed policies are refused. |
| `pseudonymization_secret_kms_key_arn` | null | A customer managed key for a created secret. Null: Secrets Manager's AWS managed key. |
| `console_reads_pseudonymization_secret` | `false` | Give the console's role the same read, so `fpe-key` works in the console. Anyone who can run commands in the console can then reverse the runs' FPE values. |
| `internet_access` | `false` | Outbound internet through a NAT gateway, and images from their public registries. See [Internet access](#internet-access). |
| `registry_layer_buckets` | `["docker-images-prod"]` | With `internet_access`, S3 buckets that registries serve image layers from, which the S3 endpoint allows to be read. See [Internet access](#internet-access). |
| `create_vpc` | `true` | Otherwise `vpc_id`, `subnet_ids` (two zones or more), `route_table_ids`. |
| `vpc_cidr`, `availability_zone_count` | `10.80.0.0/16`, `2` | |
| `create_vpc_endpoints` | `true` | Turn off only if the VPC already has all of them. |
| `kubernetes_version` | `1.37` | EKS's default, with standard support to 2027-11-30. Argo Workflows v4.1.6 is tested by its project on 1.34 and 1.36. |
| `service_cidr` | `172.20.0.0/16` | Must not overlap the VPC. |
| `cluster_public_access_cidrs` | `[]` | A public endpoint limited to these CIDRs. Empty: private only. |
| `access_host_enabled` | `true` | The SSM access host. |
| `kubernetes_api_server` | null | The address Terraform uses for the API, such as `https://127.0.0.1:8443` through the access host. |
| `operator_principal_arn` | the caller's role or user | Given cluster admin. |
| `system_nodes`, `worker_nodes` | see `variables.tf` | Instance types and sizes. Workers default to 4 Spot nodes of 8 vCPUs, one worker pod each. |
| `workers` | 4 pods, 4 CPUs, `6Gi`, 1 thread | The chart's worker pool. Keep `worker_nodes.desired_size` at or above `workers.count`; there is no autoscaler. |
| `extra_chart_values` | `[]` | Further Philter Batch chart values, as YAML. |
| `install_software` | `true` | `false` for the first apply through the access host. |
| `check_images_in_ecr` | `true` | Not used with `internet_access`. |
| `allow_destroy_while_running` | `false` | Skip the destroy check. Takes effect after an apply. |
| `secrets_kms_key_arn` | null | A customer key for Kubernetes secrets; EKS envelope-encrypts API data with an AWS owned key otherwise. |
| `cluster_log_types`, `cluster_log_retention_days` | all five, `90` | The log group is deleted with the stack. |
| `pod_logs` | on, `90` days, no customer key, kept on destroy | Ships every pod's and node's logs to CloudWatch Logs. See [Pod logs](#pod-logs). |
| `fluent_bit_chart_version` | `0.58.3` | The fluent-bit chart's version. Its image is pinned in `images.yaml`. |

## Apply

```sh
cd deploy/terraform/aws
terraform init -backend-config=backend.hcl
```

The cluster's endpoint is private. Terraform's Helm provider and `kubectl` reach it in one of three ways.

**Through the access host (the default).** The host does not exist before the first apply, so apply twice.
`scripts/aws-stack.sh` does the steps below:

| Command | What it does |
| --- | --- |
| `up [--kubeconfig FILE] [TERRAFORM_ARGS]` | Applies with `install_software=false` when there is no cluster yet, starts the port forward, waits for the API, applies with `kubernetes_api_server=https://127.0.0.1:8443`, and writes the kubeconfig. Safe to run again. Leaves the port forward running. |
| `down [TERRAFORM_ARGS]` | Starts the port forward if needed, runs the destroy check unless `allow_destroy_while_running` is set, runs `terraform destroy`, and stops the port forward. |
| `tunnel`, optionally with `start`, `restart`, or `stop` | The port forward alone. It runs in the background and reconnects when the Session Manager session drops. |
| `status` | Whether the stack, the access host, and the port forward exist. |

`TERRAFORM_ARGS` go to `terraform apply` or `destroy`, such as `-var-file=customer.tfvars` or `-auto-approve`;
Terraform runs in `deploy/terraform/aws`, so a relative `-var-file` is found there. The
kubeconfig is `deploy/terraform/aws/.philter-batch/kubeconfig` unless `--kubeconfig` names another file; the
operator's `~/.kube/config` is not changed. The port forward's PID and log (`tunnel.log`) are in the same directory,
which git ignores. The script refuses to start a port forward when something else listens on port 8443, and stops one
it started when `up` or `down` fails or is interrupted. If the API does not answer through a running port forward, whose
session can stay open after it stops reaching the endpoint, `up` and `down` start it again once. Without the access host (`access_host_enabled = false`), `up` applies once and
`down` destroys without a port forward. When a cluster exists without an access host, `up` stops rather than apply
with `install_software=false`, which would uninstall the software.

By hand, the same steps:

```sh
terraform apply -var install_software=false
terraform output -raw access_host_tunnel      # run this command in its own terminal or tmux session; leave it running
terraform apply -var kubernetes_api_server=https://127.0.0.1:8443
```

Set `kubernetes_api_server` in `terraform.tfvars` once the host exists, so every later plan and the destroy use the
port forward. Then point `kubectl` at it:

```sh
terraform output -json kubeconfig_commands    # aws eks update-kubeconfig ..., then kubectl config set-cluster ... --server=https://127.0.0.1:8443 --tls-server-name=<endpoint>
```

**From the customer's network** (VPN, Direct Connect, or a peered VPC that resolves the VPC's private DNS):
`access_host_enabled = false`, one `terraform apply`, then `aws eks update-kubeconfig`.

**Through a public endpoint limited to the operator's address:** `cluster_public_access_cidrs = ["192.0.2.10/32"]`,
`access_host_enabled = false`, one `terraform apply`. Prefer the first two: the API is then reachable from nowhere else.

## Run

`terraform output -json console_commands` prints the console steps; [Kubernetes](kubernetes.md#run-a-job-from-the-console)
describes them. The customer reviews the sample report and approves.

## Pod logs

Pod logs outlive their pods: the workflow deletes a run's pods when it succeeds (`podGC`), and the stack's nodes and
cluster when it is destroyed, so `kubectl logs` shows a run's logs only while its pods exist. With `pod_logs` on (the
default), Fluent Bit runs on every node, tolerating every taint, and ships to the log group `/philter-batch/<name>/pods`
(`terraform output -raw pod_log_group`):

- every container's log, in every namespace: the workers, the sample, the workflow's steps, the console, Argo, and the
  cluster's own pods. A pod cannot opt out.
- the kubelet's and containerd's journal, on every node.

Each container's log is in the stream `<namespace>.<pod>.<container>`, and a node's in `node.<host>.<unit>`. Each event
is the line as the container wrote it (`log`), its `stream` and `time`, containerd's partial-line flag (`_p`), and the
pod's namespace, name, and container (`kubernetes`); labels and annotations are left out. Fluent Bit reads every log
from its start and keeps its read offsets and unsent records on the node, so a restart neither drops nor repeats them.
While CloudWatch Logs cannot be reached, it retries until it can, keeping up to 1 GB of unsent records per output on
the node's disk and dropping the oldest past that. A node that is reclaimed (Spot) loses whatever it had not sent.

```sh
aws logs tail "$(terraform output -raw pod_log_group)" --follow --log-stream-name-prefix philter-batch.
```

What is in them: Philter Batch's own logs carry IDs, counts, and reason codes, never document text, detected values,
or input keys, and a library's exception is logged by its class only, since its message could quote the text. One
case differs: when Phileas refuses a policy while building its filters, before any document is read, its message is
logged, since it names the policy's settings, with any regular expression cut from it. Phileas's own warnings are
logged, except its warning that an ignored pattern was slow on a token, which quotes the pattern. A test
(`LogContentTest`) runs a whole run with the shipped logging configuration and checks this. A container that is not
Philter Batch's logs what it logs.

The rest of the setup:

- **Permissions.** Fluent Bit's role, bound by Pod Identity to its service account only, can create log streams in
  the log group and write to them, and nothing else. It does not create the group or set its retention; the stack
  does.
- **Network.** Fluent Bit reaches CloudWatch Logs through the `logs` interface endpoint, with `internet_access` too.
- **Retention and encryption.** `pod_logs.retention_days` (90 by default) is how long CloudWatch Logs keeps the logs.
  CloudWatch Logs encrypts them at rest either way; `pod_logs.kms_key_arn` uses a customer key instead. It must be a
  symmetric key in the stack's region, whose key policy allows the `logs.<region>.amazonaws.com` service principal
  `kms:Encrypt`, `kms:Decrypt`, `kms:ReEncrypt*`, `kms:GenerateDataKey*`, and `kms:Describe*`, which can be limited to
  this log group with a condition on `kms:EncryptionContext:aws:logs:arn` (CloudWatch Logs'
  [encryption guide](https://docs.aws.amazon.com/AmazonCloudWatch/latest/logs/encrypt-log-data-kms.html), read
  2026-11-28).
- **Cost.** CloudWatch Logs bills each GB ingested and each GB stored per month, and Logs Insights queries by the
  data they scan; the `logs` endpoint bills for each hour in each availability zone and for each GB it processes
  ([CloudWatch pricing](https://aws.amazon.com/cloudwatch/pricing/), [PrivateLink
  pricing](https://aws.amazon.com/privatelink/pricing/), read 2026-11-28). Philter Batch logs a few lines per shard, and one or two per
  file that is quarantined or whose content's type differs from its extension, never the documents, so its volume
  grows with the number of shards and quarantines, not with the documents' size.
- **On destroy.** The log group is kept by default (`pod_logs.keep_on_destroy`), with its logs, until its retention
    expires them, so a run's logs outlive the stack; delete it with `aws logs delete-log-group` when they are no longer
    needed. A new stack of the same `name` then finds the group already there: import it in the first apply, or
    delete it. `terraform import` fails before the cluster exists ("depends on values that cannot be determined until
    apply"), so import it with an `import` block in a temporary file, such as `import.tf` in `deploy/terraform/aws`, and
    delete the file after the apply:

    ```hcl
    import {
      to = module.pod_logs[0].aws_cloudwatch_log_group.pods
      id = "/philter-batch/<name>/pods"
    }
    ```

    With `keep_on_destroy = false`, it is deleted with the stack.

- **Off.** `pod_logs = { enabled = false }` installs no Fluent Bit and creates no log group, role, or endpoint. The
  logs are then only in `kubectl logs`, while the pods exist.

## Destroy

```sh
scripts/aws-stack.sh down
```

By hand, with the port forward running:

```sh
terraform output -raw destroy_check   # run it: exits 1 while a workflow is running or waiting at a gate
terraform destroy
```

- **Running workflows.** Destroy runs the same check first and stops if any workflow in the namespace is Pending or
  Running, which includes a run waiting at a gate. A run stopped deliberately (`kubectl delete workflow`) resumes on a
  new stack with `submit`: its state is in the bucket. To skip the check, apply with
  `allow_destroy_while_running = true`, then destroy. Through the access host, keep the port forward running until
  the destroy finishes.
- **A created output bucket** makes `terraform destroy` fail with "Instance cannot be destroyed". Remove it from the
    state first, which leaves it in place:

    ```sh
    terraform state rm 'module.output_bucket[0]'
    ```

- **A created pseudonymization secret** is refused the same way. Remove it from the state first, which leaves it, and
    every run's keys, in place:

    ```sh
    terraform state rm 'module.pseudonymization_secret[0]'
    ```

    Delete it only when no run's FPE or `CRYPTO_REPLACE` values will need reversing, no later run needs to give values
    the same `HMAC_SHA256_REPLACE` tokens or date offsets, and no run will resume: deleting it makes them irreversible
    ([configuration](configuration.md#pseudonymization-secret)). An existing secret given by
    `pseudonymization_secret_arn` is never deleted by the stack.

- **Order.** The Helm releases are removed first, while the nodes, endpoints, and access host still exist; then the
  node groups and the cluster; then the network. Before the subnets are deleted, `scripts/cleanup-cni-enis.sh`
  deletes network interfaces the VPC CNI left behind (status `available`, tagged
  `node.k8s.amazonaws.com/instance_id`). The cluster's own security group is deleted by EKS with the cluster.

- **Kept:** the input and output buckets, the pseudonymization secret, the pods' log group (unless
  `pod_logs.keep_on_destroy` is false), the state bucket, and the ECR repositories, if any (delete those with
  `aws ecr delete-repository --force` at the end of the engagement). The NAT gateway and its Elastic IP are
  destroyed with the stack.

## Troubleshooting

| Symptom | Cause |
| --- | --- |
| `apply` fails at the Helm releases with a connection error | The API is not reachable: start the port forward and set `kubernetes_api_server`, or use one of the other access paths. |
| The plan fails in `data.aws_ecr_image` | An image is not in ECR at its digest: run `scripts/push-images.sh`. |
| Pods stay `ImagePullBackOff` | Without `internet_access`: the S3 endpoint policy or the `ecr.*` endpoints, or an image was copied to another region or registry than `ecr_registry`. With it: no route to the internet (an existing VPC's subnets), or Docker Hub's pull limit ("You have reached your pull rate limit" in the pod's events). |
| The console, Argo's controller, or a preflight, inventory, gate, or finalize pod stays `Pending` | The `system` group lacks room: they all run there, beside CoreDNS. Raise `system_nodes.desired_size` or use larger `system_nodes.instance_types`. |
| Worker pods stay `Pending` | Fewer worker nodes than `workers.count`, or Spot capacity unavailable for the instance types: add types to `worker_nodes.instance_types`, or set `capacity_type = "ON_DEMAND"`. |
| `check-store` fails with access denied | The workers' role, its Pod Identity association, or the network policy's egress to the Pod Identity agent (`169.254.170.23:80`). |
| `apply` fails with "cannot re-use a name that is still in use" | An earlier apply failed while installing that Helm release, which stays in the cluster as `failed` but not in the state. Remove it (`helm uninstall <release> -n <namespace>`, after `helm list -n <namespace>`) and apply again. |
| `destroy` stops at `workflow_guard` | A workflow is running; see Destroy. With exit 2, the API was not reachable. |
| `destroy` fails deleting a subnet or security group | An ENI is still attached: rerun `terraform destroy`, or run `scripts/cleanup-cni-enis.sh --region <r> --vpc-id <vpc>`. |
| `submit` fails with "The Kubernetes API refused the request (429): storage is (re)initializing" | The cluster was created minutes ago and its API is still starting. Run `submit` again. |
| The first apply fails creating `/philter-batch/<name>/pods` because it exists | The pods' log group was kept from an earlier stack of the same `name`: import it with an `import` block (see [Pod logs](#pod-logs)), or delete it. |

On EKS, the chart's NetworkPolicy allows the API at the cluster subnets' CIDRs and at the `kubernetes` Service IP, S3
at the region's S3 prefix list, the Pod Identity agent, and with a pseudonymization secret, Secrets Manager at the VPC's
CIDR. These rules were exercised on EKS on 2026-12-02 without `internet_access`. If a pod cannot reach one of them,
check the network policy agent's logs on the node (`aws-eks-nodeagent` container of `aws-node`).
