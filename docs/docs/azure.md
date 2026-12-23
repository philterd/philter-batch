# Azure

Philter Batch runs on AKS with its input and output in Azure Blob Storage and its pseudonymization secret in Azure Key
Vault. There are two ways to deploy it:

- [With Helm](#deploy-with-helm) onto an AKS cluster you already run.
- [With Terraform](#deploy-with-terraform): `deploy/terraform/azure` creates a temporary environment in one resource
  group. That is a virtual network whose only route to the internet is an Azure Firewall allowing
  `login.microsoftonline.com`, private endpoints to the storage account, the registry, and the Key Vault, a private,
  network-isolated AKS cluster with a regular and a Spot node pool, the workers' and the console's managed identities
  through Workload Identity, and, with Helm, Argo Workflows and the Philter Batch chart.

Either way, an operator runs the redaction through the console ([Kubernetes](kubernetes.md#run-a-job-from-the-console))
and the documents, the output, and every run's state stay in Blob Storage. Phileas runs in the worker pods; no Philter
server is needed.

## Why there is a route to the internet

Azure Workload Identity gives a pod a token by exchanging its Kubernetes service account token with Microsoft Entra ID
at `login.microsoftonline.com`. Entra ID has no private endpoint, so every pod that reaches Blob Storage or Key Vault
also reaches that one public name. AKS lists it as the only outbound requirement of Workload Identity
([outbound rules](https://learn.microsoft.com/azure/aks/outbound-rules-control-egress)). The Terraform sends all of the
nodes' outbound traffic through an Azure Firewall whose policy allows HTTPS to that name and nothing else, and the
cluster pulls AKS's own images through a private registry cache, so nothing else leaves the network.

The Terraform was applied, run, and destroyed in an Azure subscription on 2026-12-05 (AKS 1.36.5, with an existing Key
Vault secret): a run with `FPE_ENCRYPT_REPLACE` and `HMAC_SHA256_REPLACE` passed both gates and succeeded, with the
sample and the workers on a Spot node scaled up from zero. Probes using each identity's service account matched
[Least access](#least-access): neither could list a container outside its prefix or read outside it, only the workers
read the secret, and neither reached `example.com` or `management.azure.com`. The data, the registry, and the Key Vault
were unchanged by the destroy. The Helm steps below were not run separately from the Terraform.

## Least access

Each identity has only what its part of a run needs:

| Identity | Access |
| --- | --- |
| Workers' managed identity (the workflow's pods: inventory, sample, workers, finalize) | Storage Blob Data Reader on the input container and Storage Blob Data Contributor on the output container, each limited to its prefix with a role assignment condition; Key Vault Secrets User on the pseudonymization secret only, if there is one. |
| Console's managed identity | Storage Blob Data Contributor on the output container, limited to the output prefix. Nothing on the input, and not the secret. |
| Nodes' (kubelet) identity | AcrPull on the images' registry. No access to the data. |

A condition limits reads, writes, and deletes by the blob's path, and listing by the prefix the request asks for, as in
[Microsoft's examples](https://learn.microsoft.com/azure/storage/blobs/storage-auth-abac-examples). Unlike a Cloud
Storage IAM condition, it does limit listing: an identity cannot list names outside its prefix. Composing a large
file's segments copies blocks with Put Block From URL, which reads the source with the same identity, so the source
must be under the output prefix too, as staging is. Accounts with a hierarchical namespace are not tested and are
refused by the Terraform.

Each managed identity is federated with its own Kubernetes service account only (subject
`system:serviceaccount:NAMESPACE:KSA`, audience `api://AzureADTokenExchange`).

## Deploy with Helm

These steps assume an AKS cluster with the OIDC issuer and Workload Identity on, a network policy engine (Azure CNI
powered by Cilium, or Calico), and outbound access to `login.microsoftonline.com`. Run Argo's controller and the console
on regular nodes and the workers on Spot nodes, as the chart's `nodeSelector` and `tolerations` values allow. AKS taints
Spot nodes `kubernetes.azure.com/scalesetpriority=spot:NoSchedule`, so the workers need that toleration.

1. **Identities.** Create the workers' and the console's managed identities, federate each with its Kubernetes service
    account, and grant them the [access above](#least-access). With invented names:

    ```sh
    GROUP=example-group
    ACCOUNT=$(az storage account show --resource-group example-data --name examplestorage --query id --output tsv)
    ISSUER=$(az aks show --resource-group $GROUP --name example-cluster --query oidcIssuerProfile.issuerUrl --output tsv)
    for who in workers console; do
      az identity create --resource-group $GROUP --name philter-batch-$who --output none
    done
    WORKERS=$(az identity show --resource-group $GROUP --name philter-batch-workers --query principalId --output tsv)
    CONSOLE=$(az identity show --resource-group $GROUP --name philter-batch-console --query principalId --output tsv)

    # The chart's Kubernetes service accounts, in namespace philter-batch, for release philter-batch:
    az identity federated-credential create --resource-group $GROUP --identity-name philter-batch-workers \
      --name philter-batch-workers --issuer "$ISSUER" --audiences api://AzureADTokenExchange \
      --subject system:serviceaccount:philter-batch:philter-batch
    az identity federated-credential create --resource-group $GROUP --identity-name philter-batch-console \
      --name philter-batch-console --issuer "$ISSUER" --audiences api://AzureADTokenExchange \
      --subject system:serviceaccount:philter-batch:philter-batch-console

    # A condition limiting a role to blobs under a prefix, by path and by listing prefix.
    B=Microsoft.Storage/storageAccounts/blobServices/containers/blobs
    condition() {
      echo "((!(ActionMatches{'$B/read'} AND NOT SubOperationMatches{'Blob.List'}) AND !(ActionMatches{'$B/write'}) AND !(ActionMatches{'$B/add/action'}) AND !(ActionMatches{'$B/delete'})) OR (@Resource[$B:path] StringStartsWith '$1')) AND ((!(ActionMatches{'$B/read'} AND SubOperationMatches{'Blob.List'})) OR (@Request[$B:prefix] StringStartsWith '$1'))"
    }
    az role assignment create --assignee-object-id $WORKERS --assignee-principal-type ServicePrincipal \
      --role "Storage Blob Data Reader" --scope $ACCOUNT/blobServices/default/containers/input \
      --condition "$(condition documents/)" --condition-version 2.0
    for who in $WORKERS $CONSOLE; do
      az role assignment create --assignee-object-id $who --assignee-principal-type ServicePrincipal \
        --role "Storage Blob Data Contributor" --scope $ACCOUNT/blobServices/default/containers/output \
        --condition "$(condition philter-batch/)" --condition-version 2.0
    done
    ```

    The Kubernetes service accounts' names default to the release's full name and `<full name>-console`; set
    `serviceAccount.name` and `console.serviceAccount.name` to fix them.

2. **Images.** Copy the images into a Premium Azure Container Registry by digest ([Images](#images)), and let the
   nodes pull from it: `az aks update --resource-group $GROUP --name example-cluster --attach-acr examplebatch`.

3. **The pseudonymization secret**, if a policy uses `FPE_ENCRYPT_REPLACE`, `CRYPTO_REPLACE`, `HMAC_SHA256_REPLACE`, or
   a `shiftKey` ([The pseudonymization secret](#the-pseudonymization-secret)).

4. **Argo Workflows**, as in [Kubernetes](kubernetes.md#install-argo-workflows), with `REGISTRY` set to the registry,
   such as `examplebatch.azurecr.io`.

5. **The chart**, as in [Kubernetes](kubernetes.md#install-the-chart), with values like these:

    ```yaml
    image:
      registry: examplebatch.azurecr.io
    store:
      type: azure
      endpoint: https://examplestorage.blob.core.windows.net
    output:
      bucket: output              # the output container
      prefix: philter-batch/
    pseudonymization:
      azureSecret: https://example-vault.vault.azure.net/secrets/philter-batch-pseudonymization
    serviceAccount:
      annotations:
        azure.workload.identity/client-id: <the workers' identity's client ID>
    console:
      serviceAccount:
        annotations:
          azure.workload.identity/client-id: <the console's identity's client ID>
    networkPolicy:
      kubernetesApi:
        to: [{ipBlock: {cidr: 10.40.0.0/20}}]   # see Network policy below
      objectStore:
        to: [{ipBlock: {cidr: 10.40.16.4/32}}]
      secretsManager:
        to: [{ipBlock: {cidr: 10.40.16.5/32}}]
      entraId:
        to: [{ipBlock: {cidr: 0.0.0.0/0, except: [10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16]}}]
    ```

    The chart labels the pods `azure.workload.identity/use: "true"`, which Workload Identity's webhook needs, when the
    store is `azure` or `pseudonymization.azureSecret` is set. It refuses `credentialsSecret` with an `azure` store: its
    pods get Azure credentials only through Workload Identity.

6. **Run the job** from the console ([Kubernetes](kubernetes.md#run-a-job-from-the-console)), through the release
   gate.

### Network policy

The chart's egress policy needs these destinations on AKS:

| Value | Destination |
| --- | --- |
| `networkPolicy.kubernetesApi.to` | The API server: `kubectl get endpointslices -n default -l kubernetes.io/service-name=kubernetes` shows its address. For a private cluster, its private endpoint is in the nodes' subnet. Also list the `kubernetes` Service's ClusterIP. With Azure CNI powered by Cilium, an `ipBlock` cannot select node or pod addresses ([AKS's Cilium limitations](https://learn.microsoft.com/azure/aks/azure-cni-powered-by-cilium)); the API's private endpoint is neither. |
| `networkPolicy.objectStore.to` | The storage account's private endpoint. Without one, its public addresses, which a CIDR policy cannot follow. |
| `networkPolicy.secretsManager.to` | The Key Vault's private endpoint, when `pseudonymization.azureSecret` is set. |
| `networkPolicy.entraId.to` | Microsoft Entra ID (`login.microsoftonline.com`), where Workload Identity's tokens come from. It has no private endpoint and many public addresses, so this is any public address, and a firewall restricts it by name. Required when the store is `azure` or `pseudonymization.azureSecret` is set. |

## Images

`scripts/push-images-azure.sh` copies every image in `deploy/helm/philter-batch/images.yaml` by digest into an Azure
Container Registry. It skips `fluent-bit`, which only the AWS stack uses. It creates the registry with the Premium SKU,
which private endpoints need, if it is missing, and refuses an existing registry that is not Premium. It locks each
image it copies (write and delete disabled), so the tag cannot be moved, and skips an image already there at the same
digest. It needs the Azure CLI, signed in, and [crane](https://github.com/google/go-containerregistry). Until the
philter-batch image is published, give your build's digest:

```sh
PHILTER_BATCH_IMAGE=registry.example.com/philter-batch@sha256:<digest> \
  scripts/push-images-azure.sh examplebatch example-images eastus
```

Images land at `<registry>.azurecr.io/<repository>`, where `<repository>` is each image's path in `images.yaml`.
`crane copy` keeps the digest.

## The pseudonymization secret

A Key Vault secret holding one random value of at least 32 bytes
([configuration](configuration.md#pseudonymization-secret)), in a vault that uses Azure RBAC:

```sh
az keyvault create --resource-group example-secrets --name example-vault --location eastus \
  --enable-rbac-authorization true --enable-purge-protection true
openssl rand -base64 48 | tr -d '\n' > /dev/shm/secret
az keyvault secret set --vault-name example-vault --name philter-batch-pseudonymization --file /dev/shm/secret \
  --output none
rm /dev/shm/secret
```

The value goes through a file in memory, not the command line, where other processes could read it. Creating the
secret needs Key Vault Secrets Officer on the vault, and network access to it.

Each pod reads it with its own managed identity, so the value is never in a Kubernetes object. A run pins the version it
started with, by Key Vault's version identifier, and refuses to resume if that version is gone or disabled. Do not set
new versions to change the keys mid-project: a new version gives later runs other keys. Disabling or deleting a version
that runs used makes their `FPE_ENCRYPT_REPLACE` values irreversible; purge protection keeps a deleted secret
recoverable for its retention period.

## Deploy with Terraform

`terraform apply` does not start a run, and the stack never creates, changes, or deletes the storage account, its
containers, the registry, or the Key Vault: it adds private endpoints to them and role assignments on them.

1. **Tools and permissions.** Terraform 1.16, the Azure CLI with its `bastion` extension
   (`az extension add --name bastion`), `ssh`, `kubectl`, [kubelogin](https://azure.github.io/kubelogin/), and `crane`. Sign in
   with `az login`. The operator needs Owner on the subscription, or Contributor and Role Based Access Control
   Administrator on it, plus the same on the resource groups of the storage account, the registry, and the Key Vault
   (for their private endpoints and role assignments).

2. **Resource providers, once per subscription:**

    ```sh
    for p in Microsoft.ContainerService Microsoft.Network Microsoft.ManagedIdentity Microsoft.ContainerRegistry \
        Microsoft.KeyVault Microsoft.Storage; do
      az provider register --namespace $p
    done
    ```

3. **State container, once per subscription.** Create a storage account and container for Terraform's state, with
    versioning, and point the backend at it:

    ```sh
    az group create --name example-tfstate --location eastus
    az storage account create --resource-group example-tfstate --name exampletfstate --sku Standard_LRS \
      --allow-blob-public-access false --allow-shared-key-access false --min-tls-version TLS1_2
    az storage account blob-service-properties update --resource-group example-tfstate \
      --account-name exampletfstate --enable-versioning true
    az storage container create --account-name exampletfstate --name tfstate --auth-mode login
    cp deploy/terraform/azure/backend.hcl.example deploy/terraform/azure/backend.hcl   # then edit
    ```

    The operator needs Storage Blob Data Contributor on that account.

4. **Images** ([Images](#images)).

5. **Variables.** In `deploy/terraform/azure`, copy `terraform.tfvars.example` to `terraform.tfvars`. Set the
   subscription, the location, the storage account, the input and output containers and prefixes, and the registry.
   Until `images.yaml` pins the philter-batch image, set `image_digests["philter-batch"]` to the digest from step 4.
   For pseudonymization, set `pseudonymization_key_vault_id` (and `pseudonymization_secret_name` if it is not
   `philter-batch-pseudonymization`). Set `access_host_ssh_public_key` to the operator's SSH public key, for the access
   host the tunnel goes through.

6. **Apply**, in two steps. The API is private, so the Helm provider reaches it through a tunnel, which needs the
    cluster first. The tunnel command takes the SSH private key as its last argument (`~/.ssh/id_ed25519` in the
    output; change it if yours is elsewhere):

    ```sh
    cd deploy/terraform/azure
    terraform init -backend-config=backend.hcl
    terraform apply -var install_software=false
    $(terraform output -raw tunnel_command) &      # keeps 127.0.0.1:8443 open to the API
    terraform apply -var kubernetes_api_server=https://127.0.0.1:8443
    ```

    For `kubectl`, write a kubeconfig and point it at the tunnel:

    ```sh
    $(terraform output -raw kubeconfig_command)
    kubectl config set-cluster philter-batch --server https://127.0.0.1:8443 \
      --tls-server-name "$(terraform output -raw cluster_private_fqdn)"
    ```

    The Helm provider does not notice a change inside the chart's own files. After updating the repository, reinstall
    the chart with `terraform apply -replace='helm_release.philter_batch[0]'`.

7. **Run the job** from the console ([Kubernetes](kubernetes.md#run-a-job-from-the-console)):
   `terraform output -raw console_command` opens a shell in it.

8. **Destroy** ([Destroy](#destroy)).

### What it creates

- A resource group named for the stack, holding everything below.
- A virtual network with subnets for the nodes, the private endpoints, the firewall, Bastion, and the access host. The nodes' subnet has
  no default outbound access, and its route table sends everything to an Azure Firewall (Basic SKU). The firewall's
  policy allows HTTPS from the nodes to `login.microsoftonline.com` and denies everything else.
- Private endpoints to the storage account's blob service, the registry, the bootstrap registry, and the Key Vault, with private DNS zones
  (`privatelink.blob.core.windows.net`, `privatelink.azurecr.io`, `privatelink.vaultcore.azure.net`) linked to the
  network, so their public names resolve to the endpoints inside it.
- A private AKS cluster:
    - network isolated: AKS pulls its own images (CoreDNS, Cilium, and its other add-ons) from Microsoft Artifact
      Registry through a cache in a Premium registry the stack creates, with public access off and the cache rule AKS
      requires (`aks-managed-mcr`), and the cluster's outbound type is `none`. AKS manages such a registry itself only in
      a network it creates;
    - Azure CNI Overlay powered by Cilium, which enforces the chart's NetworkPolicy;
    - Entra ID authentication and Azure RBAC, with local accounts disabled. The identity running Terraform gets Azure
      Kubernetes Service RBAC Cluster Admin, as do any in `cluster_admin_object_ids`;
    - the OIDC issuer and Workload Identity;
    - automatic patch upgrades and node image upgrades.
- Two node pools. The system pool is regular VMs and autoscales. The workers pool is Spot by default, tainted for
  workers only, and autoscales from zero.
- The managed identities and role assignments in [Least access](#least-access), and the cluster's own identity, with
  Network Contributor on the nodes' subnet and route table.
- With `bastion_enabled` (the default), Azure Bastion (Standard SKU, native client tunneling) and an access host: a
  small Ubuntu VM with no public address, no identity, no extensions, and SSH keys only, whose network security group
  allows SSH in from Bastion's subnet and HTTPS out to the nodes' subnet, nothing else. `scripts/api-tunnel.sh`
  tunnels a local port to the access host's SSH through Bastion and forwards another over SSH to the API's private
  endpoint. Bastion's IP-based tunnels allow only ports 22 and 3389, so they cannot reach the API directly.
- With Helm, Argo Workflows (without its server) and the Philter Batch chart, with the chart's network policy filled in.

### Logs

Container logs stay on the nodes, readable with `kubectl logs` while a pod exists. Container insights and the Azure
Policy add-on need outbound access to Azure Monitor and Azure Policy, which a network-isolated cluster has only through
an Azure Monitor Private Link Scope or more firewall rules; the stack creates neither. Logs carry IDs, counts, and reason
codes, never document text or detected values.

### Destroy

Destroy the stack when the job is done, with the tunnel open:

```sh
terraform destroy -var kubernetes_api_server=https://127.0.0.1:8443
```

A check first refuses the destroy while a workflow is running or waiting at a gate
(`scripts/check-no-running-workflows.sh`). `allow_destroy_while_running = true` skips it. A run stopped this way
resumes on a new stack with `submit`.

The storage account, the registry, and the Key Vault are not part of the stack and stay, with their data. Destroying
removes only the private endpoints to them and the role assignments on them.
