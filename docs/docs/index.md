# Philter Batch

Philter Batch redacts a large body of documents in object storage, for example to prepare AI training data. It runs
[Phileas](https://github.com/philterd/phileas) and the PhEye model in-process, so it needs no Philter server. It keeps
its coordination state in the same object storage as the data, so it needs no database or queue, and a run can be
stopped and resumed.

It redacts plain text files in Amazon S3 (or an S3-compatible store), Google Cloud Storage, or Azure Blob Storage.
When configured, it also redacts CSV, PDF, Word (`.docx`), Excel (`.xlsx`), RTF, and email (`.eml` and `.msg`) files.
See [input types](configuration.md#input-types).

Redaction is probabilistic and does not catch every value. Validate output against your own data before use.

## How a run works

1. **Inventory** lists the input, chooses a sample, and divides the work into shards.
2. **Sample.** The sample is redacted first, with a report of the redacted text. The run waits until a person approves
   it, or ends if they reject it.
3. **Workers** redact the rest into JSONL text records, redacted files of the same type, or both. A file that cannot be
   redacted is quarantined with a reason code, and nothing is written for it.
4. **Finalize** writes a manifest, a report, and `_SUCCESS`. On Kubernetes, the run then waits for a person to approve
   its release.

The output never carries input file names. Only the run's manifest maps the output back to them, so do not give the
manifest to a training pipeline. See [run layout and formats](formats.md) and the
[JSONL record schema](record-schema.md).

## Run it in one container

Write a [configuration](configuration.md), such as the example
[`run.yaml`](https://github.com/philterd/philter-batch/blob/main/examples/run.yaml), and a Phileas policy, such as the
example [`policy.json`](https://github.com/philterd/philter-batch/blob/main/examples/policy.json). In the configuration,
give the policy's path in the container, such as `/config/policy.json`. Build the image from the repository:

```sh
docker build -t philter-batch:dev .
```

Check that the store supports the coordination a run needs, then start the run. These examples pass S3 credentials from
the environment:

```sh
docker run --rm --read-only --tmpfs /tmp:exec -v "$PWD:/config:ro" \
  -e AWS_ACCESS_KEY_ID -e AWS_SECRET_ACCESS_KEY \
  philter-batch:dev check-store -c /config/run.yaml

docker run --rm --read-only --tmpfs /tmp:exec -v "$PWD:/config:ro" \
  -e AWS_ACCESS_KEY_ID -e AWS_SECRET_ACCESS_KEY \
  philter-batch:dev run -c /config/run.yaml
```

The run redacts the sample and waits. Review `sample/report.html` in the run's folder of the output bucket, then approve
or reject it from another shell:

```sh
docker run --rm --read-only --tmpfs /tmp:exec -v "$PWD:/config:ro" \
  -e AWS_ACCESS_KEY_ID -e AWS_SECRET_ACCESS_KEY \
  philter-batch:dev approve -c /config/run.yaml sample --by "Avery Example"
```

## Run it on a cluster

For a large dataset, run many workers on [Kubernetes](kubernetes.md) with Argo Workflows and the Helm chart. Terraform
creates a temporary environment on [AWS](aws.md), [Azure](azure.md), or [Google Cloud](gcp.md), and destroys it
afterward without touching the data. For another cluster with an S3-compatible store, see
[on premises](on-premises.md).

## Support

Report a bug or ask a question in the [issue tracker](https://github.com/philterd/philter-batch/issues). For commercial
support, see [philterd.ai](https://philterd.ai/philter-batch/).
