provider "azurerm" {
  subscription_id = var.subscription_id
  features {}
}

data "azurerm_client_config" "current" {}

locals {
  # Microsoft Entra ID's application for AKS's API server: the audience of an operator's token for the cluster.
  aks_server_id = "6dae42f8-4368-4678-94ff-3960e28e3630"
}

# The Helm provider authenticates as the operator (kubelogin, from the Azure CLI's sign-in) and reaches the private
# API at kubernetes_api_server (the Bastion tunnel) with the API's private name for TLS, or at the private name itself
# from inside the network.
provider "helm" {
  kubernetes = {
    host                   = local.api_server
    tls_server_name        = var.kubernetes_api_server == null ? null : azurerm_kubernetes_cluster.this.private_fqdn
    cluster_ca_certificate = base64decode(azurerm_kubernetes_cluster.this.kube_config[0].cluster_ca_certificate)
    exec = {
      api_version = "client.authentication.k8s.io/v1beta1"
      command     = "kubelogin"
      args        = ["get-token", "--login", "azurecli", "--server-id", local.aks_server_id]
    }
  }
}
