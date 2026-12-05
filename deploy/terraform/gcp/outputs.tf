locals {
  console = "${local.release_name}-console-0"
}

output "cluster_name" {
  description = "The GKE cluster."
  value       = google_container_cluster.this.name
}

output "cluster_dns_endpoint" {
  description = "The control plane's DNS endpoint, the only way to reach the API."
  value       = local.dns_endpoint
}

output "image_registry" {
  description = "The Artifact Registry repository the images are pulled from."
  value       = local.registry
}

output "workers_service_account" {
  description = "The workers' Google service account (read on the input, write under the output prefix, the pseudonymization secret)."
  value       = google_service_account.workers.email
}

output "console_service_account" {
  description = "The console's Google service account (the output prefix only)."
  value       = google_service_account.console.email
}

output "pseudonymization_secret" {
  description = "The pseudonymization secret's resource name, or null."
  value       = local.pseudonymization_secret
}

output "kubeconfig_command" {
  description = "Writes a kubeconfig entry for the cluster at its DNS endpoint (needs gke-gcloud-auth-plugin)."
  value       = "gcloud container clusters get-credentials ${google_container_cluster.this.name} --project ${var.project} --location ${var.region} --dns-endpoint"
}

output "console_command" {
  description = "Opens a shell in the console."
  value       = "kubectl exec -it -n ${var.namespace} ${local.console} -- bash"
}
