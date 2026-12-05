provider "google" {
  project = var.project
  region  = var.region

  default_labels = merge(var.labels, { "philterd-ai-stack" = var.name })
}

data "google_client_config" "current" {}

# The Helm provider reaches the API at the cluster's DNS endpoint, as the operator (an OAuth access token from the
# Google provider's credentials). Access is by IAM: the operator needs container.clusters.connect and an RBAC
# binding, which roles/container.admin gives.
provider "helm" {
  kubernetes = {
    host  = "https://${local.dns_endpoint}"
    token = data.google_client_config.current.access_token
  }
}
