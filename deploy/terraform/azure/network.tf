# A virtual network whose only route to the internet goes through an Azure Firewall that allows one name,
# login.microsoftonline.com, from which Azure Workload Identity's tokens come; Entra ID has no private endpoint. The
# storage account, the registry, and the Key Vault are reached at private endpoints, and the cluster is network
# isolated: AKS pulls its own images through a private registry cache, so the nodes need nothing else outside.

resource "azurerm_resource_group" "this" {
  name     = var.name
  location = var.location
  tags     = local.tags
}

locals {
  tags = merge(var.tags, { "philterd-ai-stack" = var.name })
}

resource "azurerm_virtual_network" "this" {
  name                = var.name
  location            = azurerm_resource_group.this.location
  resource_group_name = azurerm_resource_group.this.name
  address_space       = [var.vnet_cidr]
  tags                = local.tags
}

resource "azurerm_subnet" "nodes" {
  name                            = "nodes"
  resource_group_name             = azurerm_resource_group.this.name
  virtual_network_name            = azurerm_virtual_network.this.name
  address_prefixes                = [var.nodes_subnet_cidr]
  default_outbound_access_enabled = false
}

resource "azurerm_subnet" "endpoints" {
  name                            = "endpoints"
  resource_group_name             = azurerm_resource_group.this.name
  virtual_network_name            = azurerm_virtual_network.this.name
  address_prefixes                = [var.endpoints_subnet_cidr]
  default_outbound_access_enabled = false
}

resource "azurerm_subnet" "firewall" {
  name                 = "AzureFirewallSubnet"
  resource_group_name  = azurerm_resource_group.this.name
  virtual_network_name = azurerm_virtual_network.this.name
  address_prefixes     = [var.firewall_subnet_cidr]
}

resource "azurerm_subnet" "firewall_management" {
  name                 = "AzureFirewallManagementSubnet"
  resource_group_name  = azurerm_resource_group.this.name
  virtual_network_name = azurerm_virtual_network.this.name
  address_prefixes     = [var.firewall_management_subnet_cidr]
}

# --- Egress: everything from the nodes goes to the firewall ---------------------------------------------------------

resource "azurerm_route_table" "nodes" {
  name                          = "${var.name}-nodes"
  location                      = azurerm_resource_group.this.location
  resource_group_name           = azurerm_resource_group.this.name
  bgp_route_propagation_enabled = false
  tags                          = local.tags

  route {
    name                   = "to-firewall"
    address_prefix         = "0.0.0.0/0"
    next_hop_type          = "VirtualAppliance"
    next_hop_in_ip_address = azurerm_firewall.this.ip_configuration[0].private_ip_address
  }
}

resource "azurerm_subnet_route_table_association" "nodes" {
  subnet_id      = azurerm_subnet.nodes.id
  route_table_id = azurerm_route_table.nodes.id
}

resource "azurerm_public_ip" "firewall" {
  for_each            = toset(["data", "management"])
  name                = "${var.name}-firewall-${each.key}"
  location            = azurerm_resource_group.this.location
  resource_group_name = azurerm_resource_group.this.name
  allocation_method   = "Static"
  sku                 = "Standard"
  zones               = length(var.zones) > 0 ? var.zones : null
  tags                = local.tags
}

resource "azurerm_firewall_policy" "this" {
  name                = var.name
  location            = azurerm_resource_group.this.location
  resource_group_name = azurerm_resource_group.this.name
  sku                 = "Basic"
  tags                = local.tags
}

# The one destination allowed, by the name in the TLS handshake. Everything else is denied: Azure Firewall denies
# what no rule allows.
resource "azurerm_firewall_policy_rule_collection_group" "this" {
  name               = "philter-batch"
  firewall_policy_id = azurerm_firewall_policy.this.id
  priority           = 100

  application_rule_collection {
    name     = "entra-id"
    priority = 100
    action   = "Allow"

    rule {
      name = "workload-identity-tokens"
      protocols {
        type = "Https"
        port = 443
      }
      source_addresses  = [var.nodes_subnet_cidr]
      destination_fqdns = ["login.microsoftonline.com"]
    }
  }
}

resource "azurerm_firewall" "this" {
  name                = var.name
  location            = azurerm_resource_group.this.location
  resource_group_name = azurerm_resource_group.this.name
  sku_name            = "AZFW_VNet"
  sku_tier            = "Basic"
  firewall_policy_id  = azurerm_firewall_policy.this.id
  zones               = length(var.zones) > 0 ? var.zones : null
  tags                = local.tags

  ip_configuration {
    name                 = "data"
    subnet_id            = azurerm_subnet.firewall.id
    public_ip_address_id = azurerm_public_ip.firewall["data"].id
  }

  management_ip_configuration {
    name                 = "management"
    subnet_id            = azurerm_subnet.firewall_management.id
    public_ip_address_id = azurerm_public_ip.firewall["management"].id
  }
}

# --- Private endpoints, and the private DNS zones that resolve the services' public names to them -------------------

locals {
  private_zones = merge(
    { blob = "privatelink.blob.core.windows.net", registry = "privatelink.azurecr.io" },
    local.pseudonymization_enabled ? { vault = "privatelink.vaultcore.azure.net" } : {}
  )
}

resource "azurerm_private_dns_zone" "this" {
  for_each            = local.private_zones
  name                = each.value
  resource_group_name = azurerm_resource_group.this.name
  tags                = local.tags
}

resource "azurerm_private_dns_zone_virtual_network_link" "this" {
  for_each            = local.private_zones
  name                = each.key
  private_dns_zone_id = azurerm_private_dns_zone.this[each.key].id
  virtual_network_id  = azurerm_virtual_network.this.id
  tags                = local.tags
}

resource "azurerm_private_endpoint" "blob" {
  name                = "${var.name}-blob"
  location            = azurerm_resource_group.this.location
  resource_group_name = azurerm_resource_group.this.name
  subnet_id           = azurerm_subnet.endpoints.id
  tags                = local.tags

  private_service_connection {
    name                           = "blob"
    private_connection_resource_id = var.storage_account_id
    subresource_names              = ["blob"]
    is_manual_connection           = false
  }
  private_dns_zone_group {
    name                 = "blob"
    private_dns_zone_ids = [azurerm_private_dns_zone.this["blob"].id]
  }
}

resource "azurerm_private_endpoint" "registry" {
  name                = "${var.name}-registry"
  location            = azurerm_resource_group.this.location
  resource_group_name = azurerm_resource_group.this.name
  subnet_id           = azurerm_subnet.endpoints.id
  tags                = local.tags

  private_service_connection {
    name                           = "registry"
    private_connection_resource_id = var.container_registry_id
    subresource_names              = ["registry"]
    is_manual_connection           = false
  }
  private_dns_zone_group {
    name                 = "registry"
    private_dns_zone_ids = [azurerm_private_dns_zone.this["registry"].id]
  }
}

resource "azurerm_private_endpoint" "bootstrap" {
  name                = "${var.name}-bootstrap"
  location            = azurerm_resource_group.this.location
  resource_group_name = azurerm_resource_group.this.name
  subnet_id           = azurerm_subnet.endpoints.id
  tags                = local.tags

  private_service_connection {
    name                           = "bootstrap"
    private_connection_resource_id = azurerm_container_registry.bootstrap.id
    subresource_names              = ["registry"]
    is_manual_connection           = false
  }
  private_dns_zone_group {
    name                 = "registry"
    private_dns_zone_ids = [azurerm_private_dns_zone.this["registry"].id]
  }
}

resource "azurerm_private_endpoint" "vault" {
  count               = local.pseudonymization_enabled ? 1 : 0
  name                = "${var.name}-vault"
  location            = azurerm_resource_group.this.location
  resource_group_name = azurerm_resource_group.this.name
  subnet_id           = azurerm_subnet.endpoints.id
  tags                = local.tags

  private_service_connection {
    name                           = "vault"
    private_connection_resource_id = var.pseudonymization_key_vault_id
    subresource_names              = ["vault"]
    is_manual_connection           = false
  }
  private_dns_zone_group {
    name                 = "vault"
    private_dns_zone_ids = [azurerm_private_dns_zone.this["vault"].id]
  }
}

# --- Operator access: an access host behind Azure Bastion, through which the operator forwards a local port to the
# private API over SSH. Bastion's IP-based tunnels allow only ports 22 and 3389, so they cannot reach the API itself.

resource "azurerm_subnet" "bastion" {
  count                = var.bastion_enabled ? 1 : 0
  name                 = "AzureBastionSubnet"
  resource_group_name  = azurerm_resource_group.this.name
  virtual_network_name = azurerm_virtual_network.this.name
  address_prefixes     = [var.bastion_subnet_cidr]
}

resource "azurerm_public_ip" "bastion" {
  count               = var.bastion_enabled ? 1 : 0
  name                = "${var.name}-bastion"
  location            = azurerm_resource_group.this.location
  resource_group_name = azurerm_resource_group.this.name
  allocation_method   = "Static"
  sku                 = "Standard"
  tags                = local.tags
}

resource "azurerm_bastion_host" "this" {
  count               = var.bastion_enabled ? 1 : 0
  name                = var.name
  location            = azurerm_resource_group.this.location
  resource_group_name = azurerm_resource_group.this.name
  sku                 = "Standard"
  tunneling_enabled   = true
  copy_paste_enabled  = false
  tags                = local.tags

  ip_configuration {
    name                 = "bastion"
    subnet_id            = azurerm_subnet.bastion[0].id
    public_ip_address_id = azurerm_public_ip.bastion[0].id
  }
}

resource "azurerm_subnet" "access" {
  count                           = var.bastion_enabled ? 1 : 0
  name                            = "access"
  resource_group_name             = azurerm_resource_group.this.name
  virtual_network_name            = azurerm_virtual_network.this.name
  address_prefixes                = [var.access_subnet_cidr]
  default_outbound_access_enabled = false
}

resource "azurerm_network_interface" "access" {
  count               = var.bastion_enabled ? 1 : 0
  name                = "${var.name}-access"
  location            = azurerm_resource_group.this.location
  resource_group_name = azurerm_resource_group.this.name
  tags                = local.tags

  ip_configuration {
    name                          = "access"
    subnet_id                     = azurerm_subnet.access[0].id
    private_ip_address_allocation = "Dynamic"
  }
}

# No public address, no identity, no extensions, and no route out: it only forwards the operator's port to the API.
resource "azurerm_linux_virtual_machine" "access" {
  count                      = var.bastion_enabled ? 1 : 0
  name                       = "${var.name}-access"
  location                   = azurerm_resource_group.this.location
  resource_group_name        = azurerm_resource_group.this.name
  size                       = var.access_host_size
  admin_username             = "azureuser" # not "operator": Ubuntu has that group already, so the user cannot be made
  network_interface_ids      = [azurerm_network_interface.access[0].id]
  allow_extension_operations = false
  secure_boot_enabled        = true
  vtpm_enabled               = true
  tags                       = local.tags

  admin_ssh_key {
    username   = "azureuser"
    public_key = var.access_host_ssh_public_key
  }

  os_disk {
    caching              = "ReadWrite"
    storage_account_type = "Standard_LRS"
  }

  source_image_reference {
    publisher = "Canonical"
    offer     = "ubuntu-24_04-lts"
    sku       = "server"
    version   = "latest"
  }

  lifecycle {
    precondition {
      condition     = var.access_host_ssh_public_key != null
      error_message = "bastion_enabled needs access_host_ssh_public_key, the operator's SSH public key for the access host."
    }
  }
}

# SSH in only from Bastion's subnet; out only to the API's private endpoint in the nodes' subnet.
resource "azurerm_network_security_group" "access" {
  count               = var.bastion_enabled ? 1 : 0
  name                = "${var.name}-access"
  location            = azurerm_resource_group.this.location
  resource_group_name = azurerm_resource_group.this.name
  tags                = local.tags

  security_rule {
    name                       = "ssh-from-bastion"
    priority                   = 100
    direction                  = "Inbound"
    access                     = "Allow"
    protocol                   = "Tcp"
    source_port_range          = "*"
    destination_port_range     = "22"
    source_address_prefix      = var.bastion_subnet_cidr
    destination_address_prefix = "*"
  }
  security_rule {
    name                       = "deny-other-inbound"
    priority                   = 4000
    direction                  = "Inbound"
    access                     = "Deny"
    protocol                   = "*"
    source_port_range          = "*"
    destination_port_range     = "*"
    source_address_prefix      = "*"
    destination_address_prefix = "*"
  }
  security_rule {
    name                       = "api"
    priority                   = 100
    direction                  = "Outbound"
    access                     = "Allow"
    protocol                   = "Tcp"
    source_port_range          = "*"
    destination_port_range     = "443"
    source_address_prefix      = "*"
    destination_address_prefix = var.nodes_subnet_cidr
  }
  security_rule {
    name                       = "deny-other-outbound"
    priority                   = 4000
    direction                  = "Outbound"
    access                     = "Deny"
    protocol                   = "*"
    source_port_range          = "*"
    destination_port_range     = "*"
    source_address_prefix      = "*"
    destination_address_prefix = "*"
  }
}

resource "azurerm_network_interface_security_group_association" "access" {
  count                     = var.bastion_enabled ? 1 : 0
  network_interface_id      = azurerm_network_interface.access[0].id
  network_security_group_id = azurerm_network_security_group.access[0].id
}
