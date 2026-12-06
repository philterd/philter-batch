locals {
  # --- Images, from the file push-images-azure.sh copies by ----------------------------------------------------------
  images_file = "${path.module}/../../helm/philter-batch/images.yaml"
  # Fluent Bit is only for the AWS stack: AKS has its own log collection.
  images = { for k, v in yamldecode(file(local.images_file)).images : k => v if k != "fluent-bit" }
  digests = {
    for name, image in local.images : name => (
      try(image.digest, "") != "" ? image.digest : lookup(var.image_digests, name, "")
    )
  }
  digest_mismatches = [
    for name, digest in var.image_digests : name
    if try(local.images[name].digest, "") != "" && local.images[name].digest != digest
  ]
  unknown_images  = [for name in keys(var.image_digests) : name if !contains(keys(local.images), name)]
  missing_digests = [for name, digest in local.digests : name if digest == ""]
  registry        = data.azurerm_container_registry.images.login_server
  image_ref       = { for name, image in local.images : name => { registry = local.registry, repository = image.repository } }
  argo_tag        = { for name in ["workflow-controller", "argoexec", "argo-workflows-crdinstaller"] : name => "${local.images[name].tag}@${local.digests[name]}" }

  # --- Resources this stack only refers to, by their IDs: /subscriptions/S/resourceGroups/G/providers/P/T/NAME --------
  storage_account          = { group = split("/", var.storage_account_id)[4], name = split("/", var.storage_account_id)[8] }
  registry_parts           = { group = split("/", var.container_registry_id)[4], name = split("/", var.container_registry_id)[8] }
  pseudonymization_enabled = var.pseudonymization_key_vault_id != null
  key_vault = local.pseudonymization_enabled ? {
    group = split("/", var.pseudonymization_key_vault_id)[4], name = split("/", var.pseudonymization_key_vault_id)[8]
  } : null
  # The secret's identifier without a version, which the chart's pseudonymization.azureSecret takes.
  pseudonymization_secret = local.pseudonymization_enabled ? "${trimsuffix(data.azurerm_key_vault.pseudonymization[0].vault_uri, "/")}/secrets/${var.pseudonymization_secret_name}" : null

  containers = {
    input  = "${var.storage_account_id}/blobServices/default/containers/${var.input_container}"
    output = "${var.storage_account_id}/blobServices/default/containers/${var.output_container}"
  }

  # --- Placement: one label and one taint, shared by the node pools and the chart values -----------------------------
  node_pool_label  = "philterd.ai/node-pool"
  system_selector  = { (local.node_pool_label) = "system" }
  workers_selector = { (local.node_pool_label) = "workers" }
  # AKS taints Spot nodes kubernetes.azure.com/scalesetpriority=spot:NoSchedule; the workers tolerate it too.
  workers_tolerations = [
    { key = local.node_pool_label, operator = "Equal", value = "workers", effect = "NoSchedule" },
    { key = "kubernetes.azure.com/scalesetpriority", operator = "Equal", value = "spot", effect = "NoSchedule" },
  ]

  # --- The chart's Kubernetes service accounts, federated with managed identities through Workload Identity ---------
  release_name            = "philter-batch"
  workers_service_account = "philter-batch"
  console_service_account = "philter-batch-console"

  api_server            = coalesce(var.kubernetes_api_server, "https://${azurerm_kubernetes_cluster.this.private_fqdn}")
  kubernetes_service_ip = cidrhost(var.service_cidr, 1)

  # --- Chart values ---------------------------------------------------------------------------------------------------
  argo_values = {
    server = { enabled = false } # the console replaces it; nothing listens outside the cluster
    crds = {
      upgradeJob = {
        image        = merge(local.image_ref["argo-workflows-crdinstaller"], { tag = local.argo_tag["argo-workflows-crdinstaller"] })
        nodeSelector = local.system_selector
      }
    }
    controller = {
      image        = merge(local.image_ref["workflow-controller"], { tag = local.argo_tag["workflow-controller"] })
      nodeSelector = local.system_selector
      # Only workflows that reference a WorkflowTemplate run, as the console's submit does, so the console's
      # permission to create workflows cannot run an arbitrary pod as the workers' service account.
      workflowRestrictions = { templateReferencing = "Strict" }
    }
    executor = {
      image = merge(local.image_ref["argoexec"], { tag = local.argo_tag["argoexec"] })
    }
  }

  philter_batch_values = {
    image = merge(
      { registry = local.registry },
      try(local.images["philter-batch"].digest, "") == "" ? { digest = local.digests["philter-batch"] } : {}
    )
    store            = { type = "azure", endpoint = data.azurerm_storage_account.data.primary_blob_endpoint }
    pseudonymization = local.pseudonymization_enabled ? { azureSecret = local.pseudonymization_secret } : {}
    output           = { bucket = var.output_container, prefix = var.output_prefix }
    serviceAccount = {
      create      = true
      name        = local.workers_service_account
      annotations = { "azure.workload.identity/client-id" = azurerm_user_assigned_identity.workers.client_id }
    }
    console = {
      serviceAccount = {
        create      = true
        name        = local.console_service_account
        annotations = { "azure.workload.identity/client-id" = azurerm_user_assigned_identity.console.client_id }
      }
      nodeSelector = local.system_selector
    }
    workers = {
      count        = var.workers.count
      cpu          = var.workers.cpu
      memory       = var.workers.memory
      threads      = var.workers.threads
      nodeSelector = local.workers_selector
      tolerations  = local.workers_tolerations
    }
    steps = { nodeSelector = local.system_selector }
    networkPolicy = {
      enabled = true
      # The API's private endpoint is in the nodes' subnet. The kubernetes Service's ClusterIP is listed too, for a
      # dataplane that matches the address before it is translated.
      kubernetesApi = { to = [
        { ipBlock = { cidr = var.nodes_subnet_cidr } },
        { ipBlock = { cidr = "${local.kubernetes_service_ip}/32" } },
      ] }
      # The storage account and the Key Vault, at their private endpoints.
      objectStore = { to = [{ ipBlock = { cidr = "${azurerm_private_endpoint.blob.private_service_connection[0].private_ip_address}/32" } }] }
      secretsManager = { to = local.pseudonymization_enabled ? [
        { ipBlock = { cidr = "${azurerm_private_endpoint.vault[0].private_service_connection[0].private_ip_address}/32" } }
      ] : [] }
      # Microsoft Entra ID, which has no private endpoint: any public address here, which the firewall narrows to
      # login.microsoftonline.com by name.
      entraId = { to = [{ ipBlock = { cidr = "0.0.0.0/0", except = ["10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "100.64.0.0/10", "169.254.0.0/16"] } }] }
    }
  }
}

# The data's and the images' resources, read only to check them and find their endpoints. Never managed by this stack.
data "azurerm_storage_account" "data" {
  name                = local.storage_account.name
  resource_group_name = local.storage_account.group
}

data "azurerm_storage_container" "input" {
  name               = var.input_container
  storage_account_id = var.storage_account_id
}

data "azurerm_storage_container" "output" {
  name               = var.output_container
  storage_account_id = var.storage_account_id
}

data "azurerm_container_registry" "images" {
  name                = local.registry_parts.name
  resource_group_name = local.registry_parts.group
}

data "azurerm_key_vault" "pseudonymization" {
  count               = local.pseudonymization_enabled ? 1 : 0
  name                = local.key_vault.name
  resource_group_name = local.key_vault.group
}

# Checks across variables, so a bad combination fails the plan.
resource "terraform_data" "input_checks" {
  lifecycle {
    precondition {
      condition = var.input_container != var.output_container || (
        var.input_prefix != "" && var.output_prefix != "" &&
        !startswith(var.output_prefix, var.input_prefix) && !startswith(var.input_prefix, var.output_prefix)
      )
      error_message = "The output (output_container and output_prefix) must not overlap the input (input_container and input_prefix)."
    }
    precondition {
      condition     = length(local.digest_mismatches) == 0
      error_message = "image_digests differs from deploy/helm/philter-batch/images.yaml for: ${join(", ", local.digest_mismatches)}."
    }
    precondition {
      condition     = length(local.unknown_images) == 0
      error_message = "image_digests names images not in deploy/helm/philter-batch/images.yaml: ${join(", ", local.unknown_images)}."
    }
    precondition {
      condition     = length(local.missing_digests) == 0
      error_message = "No digest for: ${join(", ", local.missing_digests)}. images.yaml does not pin it; set it in image_digests."
    }
    # Hierarchical namespace accounts are untested, and their access conditions need runAsSuperUser too.
    precondition {
      condition     = !data.azurerm_storage_account.data.is_hns_enabled
      error_message = "The storage account has a hierarchical namespace (Data Lake Storage), which Philter Batch is not tested with."
    }
    precondition {
      condition     = !local.pseudonymization_enabled || try(data.azurerm_key_vault.pseudonymization[0].rbac_authorization_enabled, false)
      error_message = "The Key Vault must use Azure RBAC, so the workers can be given the secret alone."
    }
  }
}
