# On premises

Philter Batch runs on any Kubernetes cluster with Argo Workflows and an S3-compatible object store. Outside AWS it
calls no AWS service: the store is reached at its own endpoint with an access key, the pseudonymization secret can be
a Kubernetes Secret, and the PhEye model is in the image, so a run needs no internet access.

Tested on k3s v1.35.10 with Argo Workflows v4.1.6 and RustFS 1.0.6 in the cluster, with the network policy on. Other
distributions and stores have not been run.

The steps, each detailed below and in [Kubernetes](kubernetes.md):

1. [Check the object store](#the-object-store), and create a Secret with its access key.
2. [Copy the images](#images) into a registry the nodes can pull from.
3. [Install Argo Workflows](kubernetes.md#install-argo-workflows) from that registry.
4. Optionally, [create the pseudonymization secret](#the-pseudonymization-secret).
5. [Install the chart](#install-the-chart).
6. [Run a job from the console](kubernetes.md#run-a-job-from-the-console), as on AWS.

## The object store

Workers coordinate through conditional writes, so the store must refuse with 412 a PutObject with `If-None-Match: *`
on an existing key and one with a stale `If-Match`, and must return a `Date` header, which leases are timed by.
`check-store` checks both and the clock difference, from any machine that can reach the store, with a run
configuration naming the store and output bucket:

```sh
java -jar target/philter-batch.jar check-store -c run.yaml
```

The workflow runs it first too, and stops if it fails. Keep the nodes' clocks synchronized (NTP): a worker whose
clock is more than `lease.max_clock_skew_seconds` (300) from the store's refuses to start.

In the store's settings (`store` in the chart's values, as in a run's configuration):

- `endpoint`: the store's URL, such as `https://s3.storage.example.test` or `http://rustfs.storage:9000`.
- `path_style: true`, unless the store serves buckets as host names (`<bucket>.s3.storage.example.test`).
- `region`: the store's region, often `us-east-1`. The AWS SDK needs one, and the chart sets none.

Give Philter Batch an access key in a Secret, named by `credentialsSecret`:

```sh
kubectl create secret generic philter-batch-store -n philter-batch \
  --from-literal=AWS_ACCESS_KEY_ID="$STORE_ACCESS_KEY_ID" \
  --from-literal=AWS_SECRET_ACCESS_KEY="$STORE_SECRET_ACCESS_KEY"
```

Every pod gets that key, the console's included, so the console has the workers' access: read on the input, and
read, write, and delete under the output prefix. Grant the key no more than that, plus listing the output bucket
([the two identities](kubernetes.md#install-the-chart)).

### A certificate from a private CA

The image trusts the JDK's default certificate authorities. For a store whose certificate is issued by your own CA,
build an image that adds it, push that image, and set `image.repository` and `image.digest` to it:

```dockerfile
FROM registry.example.test/philter-batch@sha256:<digest>
USER root
COPY storage-ca.pem /tmp/storage-ca.pem
RUN keytool -importcert -cacerts -storepass changeit -noprompt -alias storage-ca -file /tmp/storage-ca.pem \
    && rm /tmp/storage-ca.pem
USER 10001
```

The root file system is read-only in the pods, so the CA cannot be added when they start.

## Images

`scripts/push-images.sh` copies into ECR only. For another registry, copy each image in
`deploy/helm/philter-batch/images.yaml` except `fluent-bit` (used only by the AWS Terraform) by digest, to its
`repository` path, with [crane](https://github.com/google/go-containerregistry):

```sh
REGISTRY=registry.example.test
crane auth login $REGISTRY -u "$REGISTRY_USER" -p "$REGISTRY_PASSWORD"
crane copy quay.io/argoproj/workflow-controller@sha256:<digest> $REGISTRY/argoproj/workflow-controller:v4.1.6
```

and likewise `argoexec` and `argo-workflows-crdinstaller`, with the source, digest, tag, and repository each has in
`images.yaml`. `crane copy` keeps the digest, with every platform the image has.

Without a connection from the registry's network, pull each image to a directory on a connected machine, carry the
directory in, and push it from there. The digest is kept:

```sh
crane pull --format=oci quay.io/argoproj/workflow-controller@sha256:<digest> workflow-controller
crane push workflow-controller $REGISTRY/argoproj/workflow-controller:v4.1.6
```

Only a pre-release of the philter-batch image, `0.1.0-rc1`, is published. Build the current one
(`docker build -t philter-batch:0.1.0 .`), push it to the
registry as `philter-batch`, and set `image.digest` to the digest the push prints.

A registry that needs credentials to pull: create a `kubernetes.io/dockerconfigjson` Secret in each namespace, name
it in the chart's `imagePullSecrets` and, for Argo, in its chart's `images.pullSecrets`
(`--set images.pullSecrets[0].name=<secret>`).

## The pseudonymization secret

A policy using `FPE_ENCRYPT_REPLACE`, `CRYPTO_REPLACE`, `HMAC_SHA256_REPLACE`, or a date filter's `shiftKey` needs a
secret to key them. Outside AWS it is a Kubernetes Secret: create it as in
[configuration](configuration.md#a-kubernetes-secret), then encrypt Secrets at rest and limit who can read them, as
[Kubernetes](kubernetes.md#a-kubernetes-secret-for-the-keys) describes. Without one, a policy using those strategies
is refused.

## Install the chart

A values file for a cluster outside AWS:

```yaml
image:
  registry: registry.example.test
  digest: sha256:<digest>
imagePullSecrets: [{name: registry-pull}]
store: {type: s3, endpoint: "https://s3.storage.example.test", path_style: true, region: us-east-1}
output: {bucket: example-output-bucket, prefix: philter-batch/}
credentialsSecret: philter-batch-store
pseudonymization:
  kubernetesSecret: philter-batch-pseudonymization
networkPolicy:
  kubernetesApi:
    to: [{ipBlock: {cidr: 192.0.2.10/32}}]
    ports: [{port: 6443, protocol: TCP}]
  objectStore:
    to: [{ipBlock: {cidr: 198.51.100.0/24}}]
```

```sh
helm install philter-batch deploy/helm/philter-batch -n philter-batch --create-namespace -f values.yaml
```

Create the Secrets it names first: a pod whose Secret is missing does not start. For the
[network policy](kubernetes.md#network-policy), the API server's port is the one its endpoint slice lists (6443 on
k3s), and an in-cluster store is reached at its pods' port, such as 9000, through a `namespaceSelector` and
`podSelector`. Its DNS rule matches `k8s-app: kube-dns` in `kube-system`, which k3s's CoreDNS carries; change
`networkPolicy.dns` for a cluster whose DNS pods are labeled otherwise.

## Logs

Pods log IDs, counts, and reason codes, never document text. Argo deletes a run's pods, and their logs, as
`workflow.podGC` says (`OnWorkflowSuccess`). Outside AWS nothing ships them elsewhere, so collect container logs
with the cluster's own log collector if you need them after the pods are gone. A run's reports, manifest, and gate
decisions are in the bucket either way.
