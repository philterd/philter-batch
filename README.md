# Philter Batch

Philter Batch redacts a large body of documents in object storage, for example to prepare AI training data. It
runs [Phileas](https://github.com/philterd/phileas) and the PhEye model in-process, so it needs no Philter
server, and it keeps all of its coordination state in the same object storage as the data, so it needs no
database or queue. A run can be stopped and resumed on any machine that can reach the bucket.

It redacts plain text files in Amazon S3 (or an S3-compatible store), Google Cloud Storage, or Azure Blob Storage and, when configured, CSV, PDF, Word
(`.docx`), Excel (`.xlsx`), RTF, and email (`.eml` and `.msg`) files, each with its Phileas service
([input types](docs/docs/configuration.md#input-types)). Other files are recorded as skipped and never copied. A run can be driven step by step, in one process, or on Kubernetes with Argo
Workflows, the Helm chart in `deploy/helm/philter-batch`, and its console pod ([Kubernetes](docs/docs/kubernetes.md)).

## How a run works

1. **Inventory** lists the input, chooses the files of the handled types by extension, splits large plain-text
   files into line-range segments, chooses a sample (50 entries by default, spread across file types and sizes), and writes shards of
   about 128 MiB each.
2. **Sample.** The sample is redacted first, into `sample/`, with a JSON report and a self-contained HTML report:
   the redacted text with the replacements highlighted by type, counts, quarantines, the files skipped (which the
   run neither redacts nor copies), the measured throughput, and the estimated time and cost of the rest. The run
   waits until a person approves the sample, or ends if they reject it.
3. **Workers** claim shards through conditional writes to the store, detect each file's type from its content,
   redact it with Phileas, and write
   redacted text as JSONL, a redacted file of the same type, or both. A file that cannot be decoded or
   redacted is quarantined with a reason code, and nothing is written for it. The sample is not redone.
4. **Finalize** removes output from workers that lost their shards, assembles redacted documents, and writes a
   manifest, a report, and `_SUCCESS`. On Kubernetes the run then waits at a release gate.

A finished run's quarantined entries can be redacted again by a new run with `retry_of`, which takes only those
entries, optionally for some reason codes, and keeps their document IDs so the two runs' output combines
([retrying quarantined entries](docs/docs/configuration.md#retrying-quarantined-entries)).

Output never carries input keys or file names: records use an opaque ID, and the mapping back to keys is only in
the run's manifest. Logs carry IDs, counts, and reason codes, never document text or detected values; a refused
policy is reported by the settings it names, without its patterns. On AWS, every pod's and
node's logs are shipped to CloudWatch Logs by default, so they outlive the run's pods and the cluster
([pod logs](docs/docs/aws.md#pod-logs)).

Any Phileas strategy can be used. `FPE_ENCRYPT_REPLACE`, `CRYPTO_REPLACE`, `HMAC_SHA256_REPLACE`, and a date
filter's `shiftKey` are keyed from an AWS Secrets Manager secret (outside AWS, a Kubernetes Secret), never from the
policy, so an identifier such as an SSN gets the same format-preserving replacement, a name the same keyed token, or
a patient's dates the same shift, in every document; see [strategies and keys](docs/docs/configuration.md#strategies-and-keys).

Redaction is probabilistic and does not catch every value; validate output against your own data before use.
Phileas's leftover check is not run for now; see [configuration](docs/docs/configuration.md).

## Build

Philter Batch builds against Phileas 4.6.0-SNAPSHOT, from Maven Central's snapshot repository, until Phileas
4.6.0 is released. `./mvnw -Prelease verify` refuses snapshot dependencies.

Java 25 and Maven (the wrapper is included):

```sh
./mvnw verify
```

This runs the unit tests and the integration tests, which start [RustFS](https://github.com/rustfs/rustfs) in
Docker as an S3-compatible store, [fake-gcs-server](https://github.com/fsouza/fake-gcs-server) as Google Cloud
Storage, and [Azurite](https://github.com/Azure/Azurite) as Azure Blob Storage. With `PHILTER_BATCH_TEST_GCS_BUCKET` naming a bucket, the GCS store's tests run against that bucket
instead, with Application Default Credentials, and leave their objects under `contract/` in it. With
`PHILTER_BATCH_TEST_AZURE_ENDPOINT` and `PHILTER_BATCH_TEST_AZURE_CONTAINER` naming an account's blob endpoint and a
container, the Azure store's tests run against that container with `DefaultAzureCredential`, likewise. The test that runs the PhEye model is skipped unless
`PHILTER_BATCH_TEST_MODELS` names a directory holding `ph-eye-pii-en-small`.

The image bundles the model at a pinned revision:

```sh
docker build -t philter-batch:dev .
```

A release image is pushed to Docker Hub by hand, never from CI, with `scripts/publish-image.sh <version>`. It refuses
snapshot dependencies (except for a pre-release version such as `0.1.0-rc1`) or a tag already published, and scans the image with trivy before pushing. Set the digest it
prints in `deploy/helm/philter-batch/images.yaml`.

## Run

Write a configuration ([reference](docs/docs/configuration.md), [example](examples/run.yaml)) and a Phileas policy
([example](examples/policy.json); [with consistent pseudonymization](examples/policy-consistent.json), which needs the
[pseudonymization secret](docs/docs/configuration.md#pseudonymization-secret)), then check that the store supports the coordination:

```sh
java -jar target/philter-batch.jar check-store -c run.yaml
```

Run everything in one process, with as many worker threads as configured (the pilot mode). It redacts the sample,
then waits at the sample gate; review `sample/report.html` in the run's prefix and approve or reject from another
shell:

```sh
java -jar target/philter-batch.jar run -c run.yaml
java -jar target/philter-batch.jar approve -c run.yaml sample --by "Avery Example"   # or reject
```

Or step by step, with any number of worker processes on any number of machines:

```sh
java -jar target/philter-batch.jar inventory -c run.yaml
java -jar target/philter-batch.jar sample -c run.yaml
java -jar target/philter-batch.jar approve -c run.yaml sample
java -jar target/philter-batch.jar work -c run.yaml      # on each worker
java -jar target/philter-batch.jar finalize -c run.yaml
```

`work` refuses to start until the sample is approved. Set `sample.enabled: false` to skip the sample.

With the image, mount the configuration and policy and pass the same arguments:

```sh
docker run --rm --read-only --tmpfs /tmp:exec -v "$PWD:/config:ro" philter-batch:dev run -c /config/run.yaml
```

The image keeps nothing on disk and runs with a read-only root file system, but needs a writable `/tmp`, where
ONNX Runtime and the tokenizer extract and load their native libraries at startup, so it must allow execution
(Docker mounts `--tmpfs` with `noexec` unless given `:exec`). In Kubernetes, mount an `emptyDir`
with `medium: Memory` there.

On Kubernetes, install Argo Workflows and the Helm chart, then work through the console pod, one `kubectl exec`
line per step: `configure`, `set-policy`, `submit`, `status`, `sample-report`, `approve` or `reject` (and
`fpe-key`, to reverse FPE values elsewhere), or `tui`, a terminal UI that shows the runs and decides their gates. See
[Kubernetes](docs/docs/kubernetes.md). `scripts/push-images.sh` copies the images pinned in
`deploy/helm/philter-batch/images.yaml`, by digest, into the account's private ECR; with the Terraform's
`internet_access`, the nodes pull them from their public registries instead.

On AWS, the Terraform in `deploy/terraform/aws` creates a temporary environment for a run (a private VPC, an EKS
cluster with an on-demand and a Spot node group, the VPC endpoints, the IAM roles, Argo Workflows, and the chart) and
destroys it afterwards without touching the data. See [AWS](docs/docs/aws.md).

On Google Cloud, the chart runs on GKE with Cloud Storage, Workload Identity, and the pseudonymization secret in
Secret Manager, and the Terraform in `deploy/terraform/gcp` creates a temporary environment as the AWS one does. See
[Google Cloud](docs/docs/gcp.md).

On Azure, the chart runs on AKS with Blob Storage, Workload Identity, and the pseudonymization secret in Key Vault,
and the Terraform in `deploy/terraform/azure` creates a temporary environment whose only route out is a firewall
allowing Entra ID. See [Azure](docs/docs/azure.md).

On another cluster, with an S3-compatible store, see [on premises](docs/docs/on-premises.md): the store's checks and
access key, copying the images to another registry or without a connection, and the pseudonymization secret as a
Kubernetes Secret.

`work` exits 0 when no work is left, 4 when work remains but every shard is claimed by another worker, 3
when stopped by SIGTERM after saving progress, and 7 when the store kept failing, as in an outage. The [formats](docs/docs/formats.md) page lists every exit code.

## Output

Under `<output.prefix>runs/<run_id>/`:

- `parts/*.jsonl`: redacted text, one record per file or segment ([record schema](docs/docs/record-schema.md)).
- `documents/`: redacted files, named by opaque ID (document and both modes).
- `report.json` and `_SUCCESS`: counts by status, reason, and PII type; the quarantined percentage against
  `quarantine.max_percent`; the policy hash; the Phileas versions and
  the SHA-256 of each model; and the image digest when `PHILTER_BATCH_IMAGE_DIGEST` is set.
- `manifest/`: the mapping from opaque IDs to input keys, every skipped object, and the attachments removed
  from each email message rather than redacted. It holds file names, which can contain names: do not give it to
  the training pipeline.
- `sample/`: the sample's redacted records or documents, `report.json`, and `report.html`. Redacted text only.
- `gates/`: the decisions at the sample and release gates, with who decided and when.
- `config/`: in a deployment, the run's configuration and policy as stored by the console.

The run's coordination objects (shards, claims, progress, done markers) are specified in
[docs/docs/formats.md](docs/docs/formats.md).

## License

Copyright 2026 Philterd, LLC.

This project is licensed under the Apache License 2.0.
