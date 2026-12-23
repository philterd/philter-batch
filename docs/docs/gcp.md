# Google Cloud

Philter Batch runs on GKE with its input and output in Cloud Storage and its pseudonymization secret in Secret
Manager. There are two ways to deploy it:

- [With Helm](#deploy-with-helm) onto a GKE cluster you already run.
- [With Terraform](#deploy-with-terraform): `deploy/terraform/gcp` creates a temporary environment in one project.
  That is a private network with no route to the internet, a GKE cluster with private nodes, an on-demand node pool
  and a Spot worker pool, the workers' and the console's Google service accounts bound through Workload Identity, and,
  with Helm, Argo Workflows and the Philter Batch chart.

Either way, an operator runs the redaction through the console ([Kubernetes](kubernetes.md#run-a-job-from-the-console))
and the documents, the output, and every run's state stay in Cloud Storage. Phileas runs in the worker pods; no
Philter server is needed.

The Terraform was applied, run, and destroyed in a Google Cloud project on 2026-12-05 (GKE 1.36.4, the REGULAR
channel, with a created pseudonymization secret): a run with `FPE_ENCRYPT_REPLACE` passed both gates and succeeded,
with the sample and the workers on Spot nodes scaled up from zero, and the console's access matched
[Least access](#least-access). The Helm steps below were not run separately from the Terraform.

## Least access

Each identity has only what its part of a run needs:

| Identity | Access |
| --- | --- |
| Workers' Google service account (the workflow's pods: inventory, sample, workers, finalize) | `roles/storage.objectViewer` on the input bucket, `roles/storage.objectUser` on the output bucket, each limited to its prefix with an IAM condition; `roles/secretmanager.secretAccessor` on the pseudonymization secret only, if there is one. |
| Console's Google service account | `roles/storage.objectUser` on the output bucket, limited to the output prefix. Nothing on the input, and not the secret. |
| Nodes' Google service account | `roles/container.defaultNodeServiceAccount` (logs and metrics) and `roles/artifactregistry.reader` on the images' repository. No access to the data. |

Overwriting an object needs `storage.objects.delete`, which `roles/storage.objectUser` includes and
`roles/storage.objectCreator` does not. An IAM condition matches the bucket itself as well as the objects under the
prefix, since a listing names the bucket. So listing is not limited by prefix, and an identity can list every object
name in the bucket. IAM conditions on a bucket need uniform bucket-level access.

Each Kubernetes service account may impersonate only its own Google service account
(`roles/iam.workloadIdentityUser` for `serviceAccount:PROJECT.svc.id.goog[NAMESPACE/KSA]`).

## Deploy with Helm

These steps assume a GKE Standard cluster with Workload Identity on, and either Dataplane V2 or another way of enforcing
NetworkPolicy. Run Argo's controller and the console on regular nodes and the workers on Spot nodes, as the chart's
`nodeSelector` and `tolerations` values allow.

1. **Service accounts.** Create the workers' and the console's Google service accounts and grant them the
    [access above](#least-access). With invented names:

    ```sh
    PROJECT=example-project
    gcloud iam service-accounts create philter-batch-workers --project $PROJECT
    gcloud iam service-accounts create philter-batch-console --project $PROJECT
    WORKERS=philter-batch-workers@$PROJECT.iam.gserviceaccount.com
    CONSOLE=philter-batch-console@$PROJECT.iam.gserviceaccount.com

    gcloud storage buckets add-iam-policy-binding gs://example-input-bucket \
      --member serviceAccount:$WORKERS --role roles/storage.objectViewer \
      --condition 'title=input-prefix,expression=resource.name == "projects/_/buckets/example-input-bucket" || resource.name.startsWith("projects/_/buckets/example-input-bucket/objects/documents/")'
    for sa in $WORKERS $CONSOLE; do
      gcloud storage buckets add-iam-policy-binding gs://example-output-bucket \
        --member serviceAccount:$sa --role roles/storage.objectUser \
        --condition 'title=output-prefix,expression=resource.name == "projects/_/buckets/example-output-bucket" || resource.name.startsWith("projects/_/buckets/example-output-bucket/objects/philter-batch/")'
    done

    # The chart's Kubernetes service accounts, in namespace philter-batch, for release philter-batch:
    gcloud iam service-accounts add-iam-policy-binding $WORKERS --role roles/iam.workloadIdentityUser \
      --member "serviceAccount:$PROJECT.svc.id.goog[philter-batch/philter-batch]"
    gcloud iam service-accounts add-iam-policy-binding $CONSOLE --role roles/iam.workloadIdentityUser \
      --member "serviceAccount:$PROJECT.svc.id.goog[philter-batch/philter-batch-console]"
    ```

    The Kubernetes service accounts' names default to the release's full name and `<full name>-console`; set
    `serviceAccount.name` and `console.serviceAccount.name` to fix them.

2. **Images.** Copy the images into an Artifact Registry repository by digest ([Images](#images)), and grant the nodes'
   service account `roles/artifactregistry.reader` on it.

3. **The pseudonymization secret**, if a policy uses `FPE_ENCRYPT_REPLACE`, `CRYPTO_REPLACE`, `HMAC_SHA256_REPLACE`, or
   a `shiftKey` ([The pseudonymization secret](#the-pseudonymization-secret)).

4. **Argo Workflows**, as in [Kubernetes](kubernetes.md#install-argo-workflows), with `REGISTRY` set to the
   repository, such as `us-central1-docker.pkg.dev/example-project/philter-batch`.

5. **The chart**, as in [Kubernetes](kubernetes.md#install-the-chart), with values like these:

    ```yaml
    image:
      registry: us-central1-docker.pkg.dev/example-project/philter-batch
    store:
      type: gcs
    output:
      bucket: example-output-bucket
      prefix: philter-batch/
    pseudonymization:
      gcpSecret: projects/example-project/secrets/philter-batch-pseudonymization
    serviceAccount:
      annotations:
        iam.gke.io/gcp-service-account: philter-batch-workers@example-project.iam.gserviceaccount.com
    console:
      serviceAccount:
        annotations:
          iam.gke.io/gcp-service-account: philter-batch-console@example-project.iam.gserviceaccount.com
    networkPolicy:
      kubernetesApi:
        to: [{ipBlock: {cidr: 10.10.0.0/20}}]   # see Network policy below
      objectStore:
        to: [{ipBlock: {cidr: 199.36.153.8/30}}]
      secretsManager:
        to: [{ipBlock: {cidr: 199.36.153.8/30}}]
      metadataServer:
        to: [{ipBlock: {cidr: 169.254.169.254/32}}]
        ports: [{port: 80, protocol: TCP}, {port: 8080, protocol: TCP}]
    ```

    The chart refuses `credentialsSecret` with a `gcs` store: its pods get Google credentials only through Workload
    Identity.

6. **Run the job** from the console ([Kubernetes](kubernetes.md#run-a-job-from-the-console)), through the release
   gate.

### Network policy

The chart's egress policy needs these destinations on GKE:

| Value | Destination |
| --- | --- |
| `networkPolicy.kubernetesApi.to` | The control plane's private endpoint: `kubectl get endpointslices -n default -l kubernetes.io/service-name=kubernetes` shows its address. Also list the `kubernetes` Service's ClusterIP. |
| `networkPolicy.objectStore.to` | Cloud Storage. With Private Google Access and DNS for `private.googleapis.com`, `199.36.153.8/30`. With Google's default domains, its addresses are public and change, and a CIDR policy cannot follow them. |
| `networkPolicy.secretsManager.to` | Secret Manager, when `pseudonymization.gcpSecret` is set: the same range as the store. |
| `networkPolicy.dns` | The default allows both `kube-dns` and `node-local-dns` in `kube-system`. GKE turns NodeLocal DNSCache on by default from 1.36, and with Dataplane V2 a pod's DNS queries go to the `node-local-dns` pod, so a policy allowing only `kube-dns` breaks every name lookup. |
| `networkPolicy.metadataServer.to` | GKE's metadata server, where Workload Identity's credentials come from. With Dataplane V2, `169.254.169.254/32` on ports 80 and 8080. Otherwise `169.254.169.252/32` on ports 987 and 988 ([GKE's network policy page](https://cloud.google.com/kubernetes-engine/docs/how-to/network-policy)). |

The chart requires `metadataServer.to` when the store is `gcs` or `pseudonymization.gcpSecret` is set.

## Images

`scripts/push-images-gcp.sh` copies every image in `deploy/helm/philter-batch/images.yaml` by digest into an Artifact
Registry Docker repository. It skips `fluent-bit`, which only the AWS stack uses. It creates the repository with
immutable tags if it is missing. It refuses an existing repository whose tags are not immutable, and skips an image
already there. It needs `gcloud`, signed in, and [crane](https://github.com/google/go-containerregistry). Until the
philter-batch image is published, give your build's digest:

```sh
PHILTER_BATCH_IMAGE=registry.example.com/philter-batch@sha256:<digest> \
  scripts/push-images-gcp.sh example-project us-central1
```

Images land at `<region>-docker.pkg.dev/<project>/philter-batch/<repository>`, where `<repository>` is each image's
path in `images.yaml`. `crane copy` keeps the digest.

## The pseudonymization secret

A Secret Manager secret holding one random value of at least 32 bytes ([configuration](configuration.md#pseudonymization-secret)):

```sh
openssl rand -base64 48 | tr -d '\n' | gcloud secrets create philter-batch-pseudonymization \
  --project example-project --replication-policy automatic --data-file=-
```

Each pod reads it with its own Google service account, so the value is never in a Kubernetes object. A run pins the
version it started with, by number, and refuses to resume if that version is gone or disabled. Do not add versions to
change the keys mid-project: a new version gives later runs other keys. Disabling or destroying a version that runs
used makes their `FPE_ENCRYPT_REPLACE` values irreversible.

## Deploy with Terraform

`terraform apply` does not start a run, and the stack never creates, changes, or deletes the data buckets.

1. **Tools and permissions.** Terraform 1.16, the gcloud CLI, `kubectl` with `gke-gcloud-auth-plugin`, and `crane`.
   Sign in with `gcloud auth login` and `gcloud auth application-default login`. The operator needs to create the
   network, DNS zones, cluster, service accounts, and IAM bindings: `roles/owner` on a project used only for this,
   or `roles/compute.networkAdmin`, `roles/dns.admin`, `roles/container.admin`, `roles/iam.serviceAccountAdmin`,
   `roles/iam.serviceAccountUser`, `roles/resourcemanager.projectIamAdmin`, `roles/storage.admin` on the two buckets
   (for their IAM bindings), and `roles/secretmanager.admin` with a pseudonymization secret.

2. **APIs, once per project:**

    ```sh
    gcloud services enable compute.googleapis.com container.googleapis.com dns.googleapis.com \
      artifactregistry.googleapis.com secretmanager.googleapis.com iam.googleapis.com --project example-project
    ```

3. **State bucket, once per project.** Create a bucket for Terraform's state, with versioning, and point the backend at
    it:

    ```sh
    gcloud storage buckets create gs://example-project-philter-batch-tfstate --project example-project \
      --location us-central1 --uniform-bucket-level-access --public-access-prevention
    gcloud storage buckets update gs://example-project-philter-batch-tfstate --versioning
    cp deploy/terraform/gcp/backend.hcl.example deploy/terraform/gcp/backend.hcl   # then edit
    ```

4. **Images** ([Images](#images)).

5. **Variables.** In `deploy/terraform/gcp`, copy `terraform.tfvars.example` to `terraform.tfvars`. Set the project,
   the region, and the input and output buckets and prefixes. Until `images.yaml` pins the philter-batch image, set
   `image_digests["philter-batch"]` to the digest from step 4. For pseudonymization, set `pseudonymization_secret`
   (an existing secret) or `create_pseudonymization_secret`.

6. **Apply**, in two steps: the Helm provider needs the cluster to exist before it can reach it.

    ```sh
    cd deploy/terraform/gcp
    terraform init -backend-config=backend.hcl
    terraform apply -var install_software=false
    terraform apply
    $(terraform output -raw kubeconfig_command)
    ```

    The Helm provider does not notice a change inside the chart's own files. After updating the repository, reinstall
    the chart with `terraform apply -replace='helm_release.philter_batch[0]'`.

7. **Run the job** from the console ([Kubernetes](kubernetes.md#run-a-job-from-the-console)):
   `terraform output -raw console_command` opens a shell in it.

8. **Destroy** ([Destroy](#destroy)).

### What it creates

- A VPC whose only route out is to `private.googleapis.com` (`199.36.153.8/30`), with no Cloud NAT. Firewall rules
  deny egress except inside the network and to that range on port 443. Private DNS zones resolve `googleapis.com`,
  `pkg.dev`, and `gcr.io` to it, so Cloud Storage, Secret Manager, Artifact Registry, and Cloud Logging are reached
  privately. The nodes' subnet keeps flow logs.
- A regional GKE Standard cluster on the chosen release channel:
    - private nodes, Dataplane V2, Workload Identity, and Shielded nodes with Secure Boot;
    - application-layer encryption of Secrets with `secrets_kms_key`;
    - a control plane reached only at its DNS endpoint, by IAM. Its IP endpoints are off.
- Two node pools. The system pool is on-demand and autoscales per zone. The workers pool is Spot by default, tainted
  for workers only, and autoscales from zero.
- The three service accounts and the grants in [Least access](#least-access).
- With `create_pseudonymization_secret`, the secret `<name>-pseudonymization`. Its value comes from an ephemeral
  resource and is written once through a write-only argument, so it is in neither the plan nor the state.
- With Helm, Argo Workflows (without its server) and the Philter Batch chart, with the chart's network policy filled in.

Container logs go to Cloud Logging, as on any GKE cluster.

### Destroy

Destroy the stack when the job is done:

```sh
terraform destroy
```

A check first refuses the destroy while a workflow is running or waiting at a gate
(`scripts/check-no-running-workflows.sh`). `allow_destroy_while_running = true` skips it. A run stopped this way
resumes on a new stack with `submit`.

The buckets and the Artifact Registry repository are not part of the stack and stay. A secret the stack created is
kept too: `prevent_destroy` makes the destroy fail until it is removed from the state:

```sh
terraform state rm google_secret_manager_secret.pseudonymization google_secret_manager_secret_version.pseudonymization
terraform destroy
```

A later stack uses it again with `pseudonymization_secret = "philter-batch-pseudonymization"`.
