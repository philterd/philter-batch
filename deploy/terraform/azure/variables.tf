# --- Where -----------------------------------------------------------------------------------------------------------

variable "subscription_id" {
  description = "The Azure subscription to deploy into."
  type        = string
}

variable "location" {
  description = "The region of the stack's resource group, network, and cluster."
  type        = string
}

variable "name" {
  description = "A name for the stack, used in its resources' names. The stack's resources are in a resource group of this name."
  type        = string
  default     = "philter-batch"

  validation {
    condition     = can(regex("^[a-z][a-z0-9-]{0,18}[a-z0-9]$", var.name))
    error_message = "name must be 2 to 20 lowercase letters, digits, and hyphens, starting with a letter."
  }
}

variable "tags" {
  description = "Tags for every resource that takes them."
  type        = map(string)
  default     = {}
}

# --- Data ------------------------------------------------------------------------------------------------------------

variable "storage_account_id" {
  description = "The storage account holding the input and output containers, by resource ID. Never created, changed, or deleted by this stack: it gets a private endpoint, and the identities get roles on the containers."
  type        = string

  validation {
    condition     = can(regex("^/subscriptions/[^/]+/resourceGroups/[^/]+/providers/Microsoft.Storage/storageAccounts/[a-z0-9]{3,24}$", var.storage_account_id))
    error_message = "storage_account_id must be a storage account's resource ID."
  }
}

variable "input_container" {
  description = "The container runs read."
  type        = string
}

variable "input_prefix" {
  description = "The prefix under which runs read. Empty: the whole container."
  type        = string
  default     = ""
}

variable "output_container" {
  description = "The container runs write to, under output_prefix."
  type        = string
}

variable "output_prefix" {
  description = "The prefix under which runs write (the chart's output.prefix)."
  type        = string
  default     = "philter-batch/"

  validation {
    condition     = var.output_prefix == "" || endswith(var.output_prefix, "/")
    error_message = "output_prefix must end in / (or be empty)."
  }
}

# --- The pseudonymization secret -------------------------------------------------------------------------------------

variable "pseudonymization_key_vault_id" {
  description = "The Key Vault holding the pseudonymization secret, by resource ID. It must use Azure RBAC. It gets a private endpoint; Terraform never reads or changes the secret and never deletes the vault."
  type        = string
  default     = null

  validation {
    condition     = var.pseudonymization_key_vault_id == null || can(regex("^/subscriptions/[^/]+/resourceGroups/[^/]+/providers/Microsoft.KeyVault/vaults/[A-Za-z0-9-]{3,24}$", coalesce(var.pseudonymization_key_vault_id, "x")))
    error_message = "pseudonymization_key_vault_id must be a Key Vault's resource ID."
  }
}

variable "pseudonymization_secret_name" {
  description = "The secret in pseudonymization_key_vault_id that keys FPE_ENCRYPT_REPLACE, CRYPTO_REPLACE, HMAC_SHA256_REPLACE, and a date filter's shiftKey. The workers' identity gets Key Vault Secrets User on this secret only."
  type        = string
  default     = "philter-batch-pseudonymization"

  validation {
    condition     = can(regex("^[A-Za-z0-9-]{1,127}$", var.pseudonymization_secret_name))
    error_message = "pseudonymization_secret_name must be 1 to 127 letters, digits, and hyphens."
  }
}

# --- Network and cluster ---------------------------------------------------------------------------------------------

variable "vnet_cidr" {
  description = "The virtual network. Every subnet below must be inside it."
  type        = string
  default     = "10.40.0.0/16"
}

variable "nodes_subnet_cidr" {
  description = "The nodes' subnet. The cluster's private API endpoint is in it too."
  type        = string
  default     = "10.40.0.0/20"
}

variable "endpoints_subnet_cidr" {
  description = "The private endpoints' subnet: the storage account, the registry, and the Key Vault."
  type        = string
  default     = "10.40.16.0/24"
}

variable "firewall_subnet_cidr" {
  description = "AzureFirewallSubnet, at least /26."
  type        = string
  default     = "10.40.17.0/26"
}

variable "firewall_management_subnet_cidr" {
  description = "AzureFirewallManagementSubnet, at least /26. The Basic SKU needs it."
  type        = string
  default     = "10.40.17.64/26"
}

variable "bastion_subnet_cidr" {
  description = "AzureBastionSubnet, at least /26. Used with bastion_enabled."
  type        = string
  default     = "10.40.18.0/26"
}

variable "pod_cidr" {
  description = "The pods' overlay range. It is not part of the virtual network."
  type        = string
  default     = "10.244.0.0/16"
}

variable "service_cidr" {
  description = "The services' range. It must not overlap the virtual network."
  type        = string
  default     = "10.41.0.0/16"
}

variable "kubernetes_version" {
  description = "The cluster's Kubernetes version. Null: AKS's default."
  type        = string
  default     = null
}

variable "sku_tier" {
  description = "The cluster's AKS tier: Free or Standard (with an uptime SLA)."
  type        = string
  default     = "Standard"

  validation {
    condition     = contains(["Free", "Standard"], var.sku_tier)
    error_message = "sku_tier must be Free or Standard."
  }
}

variable "zones" {
  description = "The availability zones nodes run in. Empty: no zone placement."
  type        = list(string)
  default     = []
}

variable "system_nodes" {
  description = "The regular node pool: Argo's controller, the console, AKS's own pods, and the workflow's small steps."
  type = object({
    vm_size      = optional(string, "Standard_D4s_v5")
    min_count    = optional(number, 1)
    max_count    = optional(number, 3)
    disk_size_gb = optional(number, 64)
  })
  default = {}
}

variable "worker_nodes" {
  description = "The worker node pool: one worker pod per node with the default sizes. spot false uses regular VMs."
  type = object({
    vm_size      = optional(string, "Standard_D8s_v5")
    spot         = optional(bool, true)
    min_count    = optional(number, 0)
    max_count    = optional(number, 20)
    disk_size_gb = optional(number, 64)
  })
  default = {}
}

variable "cluster_admin_object_ids" {
  description = "Further Entra ID users or groups, by object ID, given Azure Kubernetes Service RBAC Cluster Admin on the cluster. The identity running Terraform always gets it."
  type        = list(string)
  default     = []
}

# --- Operator access -------------------------------------------------------------------------------------------------

variable "bastion_enabled" {
  description = "Create an access host (a small VM with no public address) and an Azure Bastion (Standard, with native client tunneling), through which the operator forwards a local port to the private API endpoint over SSH. Turn off when the operator reaches the network another way."
  type        = bool
  default     = true
}

variable "access_host_ssh_public_key" {
  description = "With bastion_enabled: the operator's SSH public key (OpenSSH format) for the access host. Password sign-in is off."
  type        = string
  default     = null
}

variable "access_host_size" {
  description = "The access host's VM size. It only forwards a port, so the smallest size the subscription has quota for will do."
  type        = string
  default     = "Standard_B2ats_v2"
}

variable "access_subnet_cidr" {
  description = "The access host's subnet. Used with bastion_enabled."
  type        = string
  default     = "10.40.18.64/28"
}

variable "kubernetes_api_server" {
  description = "The address Terraform's Helm provider and the destroy check use for the cluster's API, such as https://127.0.0.1:8443 through the access host's port forward. Null: the API's private name, from inside the network."
  type        = string
  default     = null

  validation {
    condition     = var.kubernetes_api_server == null || can(regex("^https://[^ ]+$", var.kubernetes_api_server))
    error_message = "kubernetes_api_server must be an https:// URL."
  }
}

# --- Images ----------------------------------------------------------------------------------------------------------

variable "container_registry_id" {
  description = "The Premium Azure Container Registry that scripts/push-images-azure.sh copied the images into, by resource ID. It gets a private endpoint, and the nodes get AcrPull on it; nothing else about it changes."
  type        = string

  validation {
    condition     = can(regex("^/subscriptions/[^/]+/resourceGroups/[^/]+/providers/Microsoft.ContainerRegistry/registries/[A-Za-z0-9]{5,50}$", var.container_registry_id))
    error_message = "container_registry_id must be a container registry's resource ID."
  }
}

variable "image_digests" {
  description = "Digests for images that images.yaml does not pin yet, such as philter-batch before it is published: name => sha256:..."
  type        = map(string)
  default     = {}
}

# --- Software --------------------------------------------------------------------------------------------------------

variable "install_software" {
  description = "Install Argo Workflows and the Philter Batch chart. False: the cluster only, which needs no access to the API."
  type        = bool
  default     = true
}

variable "argo_workflows_chart_version" {
  description = "The argo-workflows chart's version. 2.0.18 (Argo Workflows v4.1.6) is the one tested with Philter Batch."
  type        = string
  default     = "2.0.18"
}

variable "namespace" {
  description = "Philter Batch's namespace."
  type        = string
  default     = "philter-batch"
}

variable "argo_namespace" {
  description = "Argo Workflows' namespace."
  type        = string
  default     = "argo"
}

variable "workers" {
  description = "The chart's worker pool: pods, CPUs and memory per pod, and threads per pod."
  type = object({
    count   = optional(number, 4)
    cpu     = optional(number, 4)
    memory  = optional(string, "6Gi")
    threads = optional(number, 1)
  })
  default = {}
}

variable "extra_chart_values" {
  description = "Further values for the Philter Batch chart, as YAML documents applied after the stack's own."
  type        = list(string)
  default     = []
}

variable "allow_destroy_while_running" {
  description = "Skip the check that refuses a destroy while a workflow is running."
  type        = bool
  default     = false
}
