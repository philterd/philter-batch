# Two managed identities, used by the pods through Workload Identity: the workers' (read the input, write under the
# output prefix, read the pseudonymization secret) and the console's (the output prefix only). Each is federated
# with its own Kubernetes service account only. Container access is limited to the prefixes with role assignment
# conditions.

resource "azurerm_user_assigned_identity" "workers" {
  name                = "${var.name}-workers"
  location            = azurerm_resource_group.this.location
  resource_group_name = azurerm_resource_group.this.name
  tags                = local.tags
}

resource "azurerm_user_assigned_identity" "console" {
  name                = "${var.name}-console"
  location            = azurerm_resource_group.this.location
  resource_group_name = azurerm_resource_group.this.name
  tags                = local.tags
}

resource "azurerm_federated_identity_credential" "this" {
  for_each = {
    workers = { identity = azurerm_user_assigned_identity.workers.id, service_account = local.workers_service_account }
    console = { identity = azurerm_user_assigned_identity.console.id, service_account = local.console_service_account }
  }
  name                      = "${var.name}-${each.key}"
  user_assigned_identity_id = each.value.identity
  issuer                    = azurerm_kubernetes_cluster.this.oidc_issuer_url
  subject                   = "system:serviceaccount:${var.namespace}:${each.value.service_account}"
  audience                  = ["api://AzureADTokenExchange"]
}

locals {
  blob_actions = "Microsoft.Storage/storageAccounts/blobServices/containers/blobs"

  # A condition limiting a role on a container to blobs under the prefix: reads (other than listing), writes, adds,
  # and deletes by the blob's path, and listing by the prefix asked for. Microsoft's example of the form:
  # https://learn.microsoft.com/azure/storage/blobs/storage-auth-abac-examples
  # A condition may name only actions its role has, so the reader's names reads alone.
  path_actions = {
    input  = ["read"]
    output = ["read", "write", "add/action", "delete"]
  }
  prefix_condition = { for name, prefix in { input = var.input_prefix, output = var.output_prefix } : name => (
    prefix == "" ? null : join(" AND ", [
      "((${join(" AND ", [for a in local.path_actions[name] : a == "read" ? "!(ActionMatches{'${local.blob_actions}/read'} AND NOT SubOperationMatches{'Blob.List'})" : "!(ActionMatches{'${local.blob_actions}/${a}'})"])}) OR (@Resource[${local.blob_actions}:path] StringStartsWith '${prefix}'))",
      "((!(ActionMatches{'${local.blob_actions}/read'} AND SubOperationMatches{'Blob.List'})) OR (@Request[${local.blob_actions}:prefix] StringStartsWith '${prefix}'))",
    ])
  ) }

  container_grants = {
    workers-input  = { scope = local.containers.input, role = "Storage Blob Data Reader", principal = azurerm_user_assigned_identity.workers.principal_id, condition = local.prefix_condition.input }
    workers-output = { scope = local.containers.output, role = "Storage Blob Data Contributor", principal = azurerm_user_assigned_identity.workers.principal_id, condition = local.prefix_condition.output }
    console-output = { scope = local.containers.output, role = "Storage Blob Data Contributor", principal = azurerm_user_assigned_identity.console.principal_id, condition = local.prefix_condition.output }
  }
}

resource "azurerm_role_assignment" "containers" {
  for_each             = local.container_grants
  scope                = each.value.scope
  role_definition_name = each.value.role
  principal_id         = each.value.principal
  principal_type       = "ServicePrincipal"
  condition            = each.value.condition
  condition_version    = each.value.condition == null ? null : "2.0"

  depends_on = [data.azurerm_storage_container.input, data.azurerm_storage_container.output]
}

resource "azurerm_role_assignment" "workers_secret" {
  count                = local.pseudonymization_enabled ? 1 : 0
  scope                = "${var.pseudonymization_key_vault_id}/secrets/${var.pseudonymization_secret_name}"
  role_definition_name = "Key Vault Secrets User"
  principal_id         = azurerm_user_assigned_identity.workers.principal_id
  principal_type       = "ServicePrincipal"
}
