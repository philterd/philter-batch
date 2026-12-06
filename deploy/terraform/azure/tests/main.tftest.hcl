# Plans the whole stack against mocked Azure and Helm providers: no subscription, credentials, or cluster. Invented
# names throughout. Run from deploy/terraform/azure: terraform init -backend=false && terraform test

mock_provider "azurerm" {
  mock_data "azurerm_client_config" {
    defaults = {
      tenant_id = "00000000-0000-0000-0000-0000000000aa"
      object_id = "00000000-0000-0000-0000-0000000000bb"
    }
  }
  mock_data "azurerm_storage_account" {
    defaults = {
      primary_blob_endpoint = "https://examplestorage.blob.core.windows.net/"
      is_hns_enabled        = false
    }
  }
  mock_data "azurerm_container_registry" {
    defaults = { login_server = "examplebatch.azurecr.io" }
  }
  mock_data "azurerm_key_vault" {
    defaults = {
      vault_uri                  = "https://example-vault.vault.azure.net/"
      rbac_authorization_enabled = true
    }
  }
  mock_resource "azurerm_kubernetes_cluster" {
    override_during = plan
    defaults = {
      id              = "/subscriptions/00000000-0000-0000-0000-000000000000/resourceGroups/philter-batch/providers/Microsoft.ContainerService/managedClusters/philter-batch"
      private_fqdn    = "philter-batch-0123abcd.0123abcd-0000-0000-0000-000000000000.privatelink.eastus.azmk8s.io"
      oidc_issuer_url = "https://eastus.oic.prod-aks.azure.com/00000000-0000-0000-0000-0000000000aa/00000000-0000-0000-0000-0000000000cc/"
      kube_config     = [{ cluster_ca_certificate = "SW52ZW50ZWQgQ0E=" }]
    }
  }
  mock_resource "azurerm_resource_group" {
    defaults = { id = "/subscriptions/00000000-0000-0000-0000-000000000000/resourceGroups/philter-batch" }
  }
  mock_resource "azurerm_virtual_network" {
    defaults = { id = "/subscriptions/00000000-0000-0000-0000-000000000000/resourceGroups/philter-batch/providers/Microsoft.Network/virtualNetworks/philter-batch" }
  }
  mock_resource "azurerm_subnet" {
    defaults = { id = "/subscriptions/00000000-0000-0000-0000-000000000000/resourceGroups/philter-batch/providers/Microsoft.Network/virtualNetworks/philter-batch/subnets/nodes" }
  }
  mock_resource "azurerm_route_table" {
    defaults = { id = "/subscriptions/00000000-0000-0000-0000-000000000000/resourceGroups/philter-batch/providers/Microsoft.Network/routeTables/philter-batch-nodes" }
  }
  mock_resource "azurerm_public_ip" {
    defaults = { id = "/subscriptions/00000000-0000-0000-0000-000000000000/resourceGroups/philter-batch/providers/Microsoft.Network/publicIPAddresses/philter-batch-firewall" }
  }
  mock_resource "azurerm_firewall_policy" {
    defaults = { id = "/subscriptions/00000000-0000-0000-0000-000000000000/resourceGroups/philter-batch/providers/Microsoft.Network/firewallPolicies/philter-batch" }
  }
  mock_resource "azurerm_private_dns_zone" {
    defaults = { id = "/subscriptions/00000000-0000-0000-0000-000000000000/resourceGroups/philter-batch/providers/Microsoft.Network/privateDnsZones/privatelink.blob.core.windows.net" }
  }
  mock_resource "azurerm_user_assigned_identity" {
    override_during = plan
    defaults = {
      id           = "/subscriptions/00000000-0000-0000-0000-000000000000/resourceGroups/philter-batch/providers/Microsoft.ManagedIdentity/userAssignedIdentities/philter-batch-cluster"
      client_id    = "00000000-0000-0000-0000-000000000001"
      principal_id = "00000000-0000-0000-0000-000000000002"
    }
  }
}

mock_provider "helm" {}

variables {
  subscription_id            = "00000000-0000-0000-0000-000000000000"
  location                   = "eastus"
  storage_account_id         = "/subscriptions/00000000-0000-0000-0000-000000000000/resourceGroups/example-data/providers/Microsoft.Storage/storageAccounts/examplestorage"
  input_container            = "input"
  input_prefix               = "documents/"
  output_container           = "output"
  output_prefix              = "philter-batch/"
  container_registry_id      = "/subscriptions/00000000-0000-0000-0000-000000000000/resourceGroups/example-images/providers/Microsoft.ContainerRegistry/registries/examplebatch"
  access_host_ssh_public_key = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIK2abj50yMV6EAu+qtmtvaAbWhuSQa4tMcgq5/lvhi+y operator@example.com"
  image_digests = {
    "philter-batch" = "sha256:1111111111111111111111111111111111111111111111111111111111111111"
  }
}

run "egress_only_to_entra_id" {
  command = plan

  assert {
    condition     = one(azurerm_route_table.nodes.route).address_prefix == "0.0.0.0/0" && one(azurerm_route_table.nodes.route).next_hop_type == "VirtualAppliance"
    error_message = "Everything from the nodes must go to the firewall."
  }
  assert {
    condition     = one(one(azurerm_firewall_policy_rule_collection_group.this.application_rule_collection).rule).destination_fqdns == tolist(["login.microsoftonline.com"])
    error_message = "The firewall must allow only login.microsoftonline.com."
  }
  assert {
    condition     = one(azurerm_firewall_policy_rule_collection_group.this.application_rule_collection).action == "Allow" && length(azurerm_firewall_policy_rule_collection_group.this.network_rule_collection) == 0
    error_message = "No network rules: only the one application rule."
  }
  assert {
    condition     = !azurerm_subnet.nodes.default_outbound_access_enabled
    error_message = "The nodes' subnet must have no default outbound access."
  }
  assert {
    condition     = toset(keys(azurerm_private_dns_zone.this)) == toset(["blob", "registry"])
    error_message = "Unexpected private DNS zones without a secret."
  }
}

run "cluster" {
  command = plan

  assert {
    condition     = azurerm_kubernetes_cluster.this.private_cluster_enabled
    error_message = "The API must be private."
  }
  assert {
    condition     = azurerm_kubernetes_cluster.this.bootstrap_profile[0].artifact_source == "Cache" && azurerm_kubernetes_cluster.this.network_profile[0].outbound_type == "none"
    error_message = "The cluster must be network isolated."
  }
  assert {
    condition     = azurerm_kubernetes_cluster.this.network_profile[0].network_policy == "cilium"
    error_message = "Cilium enforces the chart's NetworkPolicy."
  }
  assert {
    condition     = azurerm_kubernetes_cluster.this.local_account_disabled && azurerm_kubernetes_cluster.this.azure_active_directory_role_based_access_control[0].azure_rbac_enabled
    error_message = "Access to the API is by Entra ID and Azure RBAC only."
  }
  assert {
    condition     = azurerm_kubernetes_cluster.this.workload_identity_enabled && azurerm_kubernetes_cluster.this.oidc_issuer_enabled
    error_message = "Workload Identity needs the OIDC issuer."
  }
  assert {
    condition     = azurerm_kubernetes_cluster_node_pool.workers.priority == "Spot"
    error_message = "Workers run on Spot VMs by default."
  }
  assert {
    condition     = contains(azurerm_kubernetes_cluster_node_pool.workers.node_taints, "philterd.ai/node-pool=workers:NoSchedule")
    error_message = "The workers' pool must be tainted."
  }
  assert {
    condition     = azurerm_container_registry_cache_rule.bootstrap.name == "aks-managed-mcr" && !azurerm_container_registry.bootstrap.public_network_access_enabled
    error_message = "AKS's images come through the stack's private cache registry."
  }
  assert {
    condition     = length(azurerm_bastion_host.this) == 1 && azurerm_bastion_host.this[0].tunneling_enabled && !azurerm_linux_virtual_machine.access[0].allow_extension_operations
    error_message = "The Bastion must allow native client tunnels."
  }
}

run "least_access" {
  command = plan

  assert {
    condition     = azurerm_role_assignment.containers["workers-input"].role_definition_name == "Storage Blob Data Reader"
    error_message = "The workers only read the input."
  }
  assert {
    condition     = strcontains(azurerm_role_assignment.containers["workers-input"].condition, "StringStartsWith 'documents/'") && azurerm_role_assignment.containers["workers-input"].condition_version == "2.0"
    error_message = "The workers' input access must be limited to the input prefix."
  }
  assert {
    condition     = !strcontains(azurerm_role_assignment.containers["workers-input"].condition, "blobs/write") && strcontains(azurerm_role_assignment.containers["workers-output"].condition, "blobs/delete")
    error_message = "A condition names only its role's actions: Azure refuses one naming others."
  }
  assert {
    condition     = strcontains(azurerm_role_assignment.containers["console-output"].condition, "blobs:prefix] StringStartsWith 'philter-batch/'")
    error_message = "The console's listing must be limited to the output prefix."
  }
  assert {
    condition     = endswith(azurerm_role_assignment.containers["workers-output"].scope, "/blobServices/default/containers/output")
    error_message = "The output roles are on the output container."
  }
  assert {
    condition     = !contains(keys(azurerm_role_assignment.containers), "console-input")
    error_message = "The console has nothing on the input."
  }
  assert {
    condition     = azurerm_federated_identity_credential.this["workers"].subject == "system:serviceaccount:philter-batch:philter-batch"
    error_message = "Only the workers' Kubernetes service account may use the workers' identity."
  }
  assert {
    condition     = length(azurerm_role_assignment.workers_secret) == 0 && length(azurerm_private_endpoint.vault) == 0
    error_message = "No secret access or vault endpoint without a pseudonymization secret."
  }
}

run "whole_container_without_conditions" {
  command = plan
  variables {
    input_prefix = ""
  }

  assert {
    condition     = azurerm_role_assignment.containers["workers-input"].condition == null
    error_message = "An empty prefix grants the whole container, with no condition."
  }
}

run "key_vault_secret" {
  command = plan
  variables {
    pseudonymization_key_vault_id = "/subscriptions/00000000-0000-0000-0000-000000000000/resourceGroups/example-secrets/providers/Microsoft.KeyVault/vaults/example-vault"
  }

  assert {
    condition     = azurerm_role_assignment.workers_secret[0].scope == "/subscriptions/00000000-0000-0000-0000-000000000000/resourceGroups/example-secrets/providers/Microsoft.KeyVault/vaults/example-vault/secrets/philter-batch-pseudonymization"
    error_message = "The workers get the one secret, not the vault."
  }
  assert {
    condition     = azurerm_role_assignment.workers_secret[0].role_definition_name == "Key Vault Secrets User"
    error_message = "The workers only read the secret."
  }
  assert {
    condition     = output.pseudonymization_secret == "https://example-vault.vault.azure.net/secrets/philter-batch-pseudonymization"
    error_message = "Unexpected secret: ${output.pseudonymization_secret}"
  }
  assert {
    condition     = length(azurerm_private_endpoint.vault) == 1
    error_message = "The vault is reached at a private endpoint."
  }
}

run "vault_without_rbac_refused" {
  command = plan
  variables {
    pseudonymization_key_vault_id = "/subscriptions/00000000-0000-0000-0000-000000000000/resourceGroups/example-secrets/providers/Microsoft.KeyVault/vaults/example-vault"
  }

  override_data {
    target = data.azurerm_key_vault.pseudonymization[0]
    values = { vault_uri = "https://example-vault.vault.azure.net/", rbac_authorization_enabled = false }
  }
  expect_failures = [terraform_data.input_checks]
}

run "hierarchical_namespace_refused" {
  command = plan

  override_data {
    target = data.azurerm_storage_account.data
    values = { primary_blob_endpoint = "https://examplestorage.blob.core.windows.net/", is_hns_enabled = true }
  }
  expect_failures = [terraform_data.input_checks]
}

run "overlapping_output_refused" {
  command = plan
  variables {
    output_container = "input"
    output_prefix    = "documents/out/"
  }
  expect_failures = [terraform_data.input_checks]
}

run "missing_digest_refused" {
  command = plan
  variables {
    image_digests = {}
  }
  expect_failures = [terraform_data.input_checks]
}

run "access_host_needs_a_key" {
  command = plan
  variables {
    access_host_ssh_public_key = null
  }
  expect_failures = [azurerm_linux_virtual_machine.access]
}

run "regular_workers" {
  command = plan
  variables {
    worker_nodes = { spot = false }
  }

  assert {
    condition     = azurerm_kubernetes_cluster_node_pool.workers.priority == "Regular" && azurerm_kubernetes_cluster_node_pool.workers.node_taints == tolist(["philterd.ai/node-pool=workers:NoSchedule"])
    error_message = "Regular workers keep only the stack's taint."
  }
}
