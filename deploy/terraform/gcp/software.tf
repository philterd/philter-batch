# Each image, looked up in Artifact Registry at plan time.
data "google_artifact_registry_docker_image" "images" {
  for_each      = var.check_images ? { for k, v in local.images : k => v if local.digests[k] != "" } : {}
  location      = var.region
  repository_id = var.artifact_repository
  image_name    = "${each.value.repository}@${local.digests[each.key]}"
}

# Argo Workflows (without its server) and Philter Batch. Neither creates Google Cloud resources: no LoadBalancer
# services, no ingress, and no persistent volumes. Runs are started from the console, never by an apply.
resource "terraform_data" "ready" {
  count = var.install_software ? 1 : 0
  input = {
    system_pool  = google_container_node_pool.system.id
    workers_pool = google_container_node_pool.workers.id
    identity     = [google_service_account_iam_member.workers_workload_identity.id, google_service_account_iam_member.console_workload_identity.id]
    grants       = [for g in google_storage_bucket_iam_member.grants : g.id]
    secret       = [for s in google_secret_manager_secret_iam_member.workers : s.id]
    images       = [for i in data.google_artifact_registry_docker_image.images : i.self_link]
    pulls        = google_artifact_registry_repository_iam_member.nodes.id
  }
}

resource "helm_release" "argo_workflows" {
  count            = var.install_software ? 1 : 0
  name             = "argo-workflows"
  repository       = "https://argoproj.github.io/argo-helm"
  chart            = "argo-workflows"
  version          = var.argo_workflows_chart_version
  namespace        = var.argo_namespace
  create_namespace = true
  values           = [yamlencode(local.argo_values)]
  wait             = true
  timeout          = 900

  depends_on = [terraform_data.ready]
}

resource "helm_release" "philter_batch" {
  count            = var.install_software ? 1 : 0
  name             = local.release_name
  chart            = "${path.module}/../../helm/philter-batch"
  namespace        = var.namespace
  create_namespace = true
  values           = concat([yamlencode(local.philter_batch_values)], var.extra_chart_values)
  wait             = true
  timeout          = 900

  depends_on = [helm_release.argo_workflows, terraform_data.input_checks]
}

# Destroyed first, before the releases: refuses the destroy while a workflow in the namespace is running (or waiting
# at a gate). The check is scripts/check-no-running-workflows.sh, which the operator can also run by hand.
resource "terraform_data" "workflow_guard" {
  count = var.install_software ? 1 : 0
  input = {
    script    = "${path.root}/scripts/check-no-running-workflows.sh"
    server    = "https://${local.dns_endpoint}"
    namespace = var.namespace
    skip      = var.allow_destroy_while_running
  }

  provisioner "local-exec" {
    when    = destroy
    command = self.input.skip ? "echo 'Skipping the check for running workflows (allow_destroy_while_running).'" : "${self.input.script} --server ${self.input.server} --namespace ${self.input.namespace}"
  }

  depends_on = [helm_release.philter_batch]
}
