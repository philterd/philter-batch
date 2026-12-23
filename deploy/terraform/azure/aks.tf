# A private, network-isolated AKS cluster: its API has only a private endpoint, it pulls AKS's own images through a
# private registry cache (bootstrap artifact source Cache, outbound type none), and Azure CNI Overlay with Cilium
# enforces the chart's NetworkPolicy. Access to the API is by Entra ID and Azure RBAC, with local accounts disabled.
# Workload Identity gives the pods their managed identities.

resource "azurerm_user_assigned_identity" "cluster" {
  name                = "${var.name}-cluster"
  location            = azurerm_resource_group.this.location
  resource_group_name = azurerm_resource_group.this.name
  tags                = local.tags
}

# The nodes' identity, which pulls the images. Created here rather than by AKS, so it can pull before the first node
# starts. The control plane's identity assigns it to the nodes.
resource "azurerm_user_assigned_identity" "kubelet" {
  name                = "${var.name}-kubelet"
  location            = azurerm_resource_group.this.location
  resource_group_name = azurerm_resource_group.this.name
  tags                = local.tags
}

resource "azurerm_role_assignment" "cluster_kubelet" {
  scope                = azurerm_user_assigned_identity.kubelet.id
  role_definition_name = "Managed Identity Operator"
  principal_id         = azurerm_user_assigned_identity.cluster.principal_id
  principal_type       = "ServicePrincipal"
}

# The nodes pull the images from the registry, through its private endpoint.
resource "azurerm_role_assignment" "nodes_acr_pull" {
  scope                = var.container_registry_id
  role_definition_name = "AcrPull"
  principal_id         = azurerm_user_assigned_identity.kubelet.principal_id
  principal_type       = "ServicePrincipal"
}

# AKS's own images (its add-ons, CoreDNS, Cilium, and the rest) come from Microsoft Artifact Registry through this
# private registry's cache, which is what makes the cluster network isolated. AKS manages such a registry itself only
# in a network it creates, so with this stack's network the registry is the stack's. The cache rule's name and
# repositories are the ones AKS requires (https://learn.microsoft.com/azure/aks/network-isolated).
resource "azurerm_container_registry" "bootstrap" {
  name                          = "${replace(var.name, "-", "")}${substr(md5("${var.subscription_id}/${var.name}"), 0, 8)}"
  location                      = azurerm_resource_group.this.location
  resource_group_name           = azurerm_resource_group.this.name
  sku                           = "Premium"
  admin_enabled                 = false
  public_network_access_enabled = false
  tags                          = local.tags
}

resource "azurerm_container_registry_cache_rule" "bootstrap" {
  name                  = "aks-managed-mcr"
  container_registry_id = azurerm_container_registry.bootstrap.id
  source_repo           = "mcr.microsoft.com/*"
  target_repo           = "aks-managed-repository/*"
}

resource "azurerm_role_assignment" "nodes_bootstrap_pull" {
  scope                = azurerm_container_registry.bootstrap.id
  role_definition_name = "AcrPull"
  principal_id         = azurerm_user_assigned_identity.kubelet.principal_id
  principal_type       = "ServicePrincipal"
}

# The control plane's identity manages the nodes' network interfaces in the subnet and reads its route table.
resource "azurerm_role_assignment" "cluster_network" {
  for_each = {
    subnet      = azurerm_subnet.nodes.id
    route-table = azurerm_route_table.nodes.id
  }
  scope                = each.value
  role_definition_name = "Network Contributor"
  principal_id         = azurerm_user_assigned_identity.cluster.principal_id
  principal_type       = "ServicePrincipal"
}

# Container insights and the Azure Policy add-on need egress to Azure Monitor and Azure Policy, which a network
# isolated cluster has only through private link scopes this stack does not create (docs/docs/azure.md, Logs). Disks are
# encrypted with platform-managed keys.
#trivy:ignore:AZU-0040
#trivy:ignore:AZU-0066
#trivy:ignore:AZU-0067
resource "azurerm_kubernetes_cluster" "this" {
  name                = var.name
  location            = azurerm_resource_group.this.location
  resource_group_name = azurerm_resource_group.this.name
  dns_prefix          = var.name
  kubernetes_version  = var.kubernetes_version
  sku_tier            = var.sku_tier
  tags                = local.tags

  private_cluster_enabled = true
  private_dns_zone_id     = "System"

  local_account_disabled            = true
  role_based_access_control_enabled = true
  azure_active_directory_role_based_access_control {
    azure_rbac_enabled = true
    tenant_id          = data.azurerm_client_config.current.tenant_id
  }

  oidc_issuer_enabled       = true
  workload_identity_enabled = true

  automatic_upgrade_channel = "patch"
  node_os_upgrade_channel   = "NodeImage"

  # Node pools are the two below, sized by the cluster autoscaler; node auto-provisioning is off.
  node_provisioning_profile {
    mode = "Manual"
  }

  bootstrap_profile {
    artifact_source       = "Cache"
    container_registry_id = azurerm_container_registry.bootstrap.id
  }

  identity {
    type         = "UserAssigned"
    identity_ids = [azurerm_user_assigned_identity.cluster.id]
  }
  kubelet_identity {
    client_id                 = azurerm_user_assigned_identity.kubelet.client_id
    object_id                 = azurerm_user_assigned_identity.kubelet.principal_id
    user_assigned_identity_id = azurerm_user_assigned_identity.kubelet.id
  }

  default_node_pool {
    name                        = "system"
    temporary_name_for_rotation = "systemtmp"
    vm_size                     = var.system_nodes.vm_size
    vnet_subnet_id              = azurerm_subnet.nodes.id
    auto_scaling_enabled        = true
    min_count                   = var.system_nodes.min_count
    max_count                   = var.system_nodes.max_count
    os_disk_size_gb             = var.system_nodes.disk_size_gb
    zones                       = length(var.zones) > 0 ? var.zones : null
    node_labels                 = local.system_selector

    upgrade_settings {
      max_surge = "10%"
    }
  }

  network_profile {
    network_plugin      = "azure"
    network_plugin_mode = "overlay"
    network_data_plane  = "cilium"
    network_policy      = "cilium"
    outbound_type       = "none"
    pod_cidr            = var.pod_cidr
    service_cidr        = var.service_cidr
    dns_service_ip      = cidrhost(var.service_cidr, 10)
  }

  depends_on = [
    azurerm_role_assignment.cluster_network,
    azurerm_role_assignment.cluster_kubelet,
    azurerm_role_assignment.nodes_acr_pull,
    azurerm_private_endpoint.registry,
    azurerm_private_endpoint.bootstrap,
    azurerm_container_registry_cache_rule.bootstrap,
    azurerm_role_assignment.nodes_bootstrap_pull,
    azurerm_private_dns_zone_virtual_network_link.this,
    azurerm_subnet_route_table_association.nodes,
    azurerm_firewall_policy_rule_collection_group.this,
  ]
}

# Spot VMs by default. Workers only: the taint keeps everything else off, and a worker that loses its node is
# rescheduled and resumes from its last checkpoint.
resource "azurerm_kubernetes_cluster_node_pool" "workers" {
  name                  = "workers"
  kubernetes_cluster_id = azurerm_kubernetes_cluster.this.id
  vm_size               = var.worker_nodes.vm_size
  vnet_subnet_id        = azurerm_subnet.nodes.id
  auto_scaling_enabled  = true
  min_count             = var.worker_nodes.min_count
  max_count             = var.worker_nodes.max_count
  os_disk_size_gb       = var.worker_nodes.disk_size_gb
  zones                 = length(var.zones) > 0 ? var.zones : null
  tags                  = local.tags

  priority        = var.worker_nodes.spot ? "Spot" : "Regular"
  eviction_policy = var.worker_nodes.spot ? "Delete" : null
  spot_max_price  = var.worker_nodes.spot ? -1 : null

  # The Spot label and taint are AKS's own; listing them keeps a plan from removing them.
  node_labels = merge(local.workers_selector,
  var.worker_nodes.spot ? { "kubernetes.azure.com/scalesetpriority" = "spot" } : {})
  node_taints = concat(["${local.node_pool_label}=workers:NoSchedule"],
  var.worker_nodes.spot ? ["kubernetes.azure.com/scalesetpriority=spot:NoSchedule"] : [])
}

# The operator (the identity running Terraform) and any others listed administer the cluster through Azure RBAC.
resource "azurerm_role_assignment" "cluster_admins" {
  for_each             = toset(concat([data.azurerm_client_config.current.object_id], var.cluster_admin_object_ids))
  scope                = azurerm_kubernetes_cluster.this.id
  role_definition_name = "Azure Kubernetes Service RBAC Cluster Admin"
  principal_id         = each.value
}
