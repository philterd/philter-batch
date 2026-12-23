locals {
  console = "${local.release_name}-console-0"
}

output "resource_group" {
  description = "The stack's resource group."
  value       = azurerm_resource_group.this.name
}

output "cluster_name" {
  description = "The AKS cluster."
  value       = azurerm_kubernetes_cluster.this.name
}

output "cluster_private_fqdn" {
  description = "The API's private name, resolvable only inside the virtual network. A tunnel's TLS server name."
  value       = azurerm_kubernetes_cluster.this.private_fqdn
}

output "image_registry" {
  description = "The registry the images are pulled from, through its private endpoint."
  value       = local.registry
}

output "workers_identity_client_id" {
  description = "The workers' managed identity (read on the input, write under the output prefix, the pseudonymization secret)."
  value       = azurerm_user_assigned_identity.workers.client_id
}

output "console_identity_client_id" {
  description = "The console's managed identity (the output prefix only)."
  value       = azurerm_user_assigned_identity.console.client_id
}

output "pseudonymization_secret" {
  description = "The pseudonymization secret's identifier, or null."
  value       = local.pseudonymization_secret
}

output "firewall_public_ip" {
  description = "The address the pods' requests to Entra ID come from."
  value       = azurerm_public_ip.firewall["data"].ip_address
}

output "tunnel_command" {
  description = "Forwards local port 8443 to the API's private endpoint through Bastion and the access host (needs the Azure CLI's bastion extension and the SSH private key). Then use kubernetes_api_server = \"https://127.0.0.1:8443\"."
  value       = var.bastion_enabled ? "scripts/api-tunnel.sh ${azurerm_resource_group.this.name} ${azurerm_kubernetes_cluster.this.name} 8443 ~/.ssh/id_ed25519" : null
}

output "kubeconfig_command" {
  description = "Writes a kubeconfig entry for the cluster that uses the Azure CLI's sign-in (needs kubelogin). Through the tunnel, also set the server and TLS name as docs/docs/azure.md shows."
  value       = "az aks get-credentials --resource-group ${azurerm_resource_group.this.name} --name ${azurerm_kubernetes_cluster.this.name} && kubelogin convert-kubeconfig -l azurecli"
}

output "console_command" {
  description = "Opens a shell in the console."
  value       = "kubectl exec -it -n ${var.namespace} ${local.console} -- bash"
}
