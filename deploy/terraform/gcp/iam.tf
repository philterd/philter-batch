# Three Google service accounts: the nodes' (logs, metrics, and image pulls), the workers' (read the input, write under
# the output prefix, read the pseudonymization secret), and the console's (the output prefix only). The workflow's
# pods and the console use theirs through Workload Identity: each Kubernetes service account may impersonate only its
# own. Bucket access is limited to the prefixes with IAM conditions.

resource "google_service_account" "nodes" {
  account_id   = "${var.name}-nodes"
  display_name = "Philter Batch GKE nodes (${var.name})"
}

resource "google_project_iam_member" "nodes" {
  project = var.project
  role    = "roles/container.defaultNodeServiceAccount"
  member  = google_service_account.nodes.member
}

resource "google_artifact_registry_repository_iam_member" "nodes" {
  project    = var.project
  location   = var.region
  repository = var.artifact_repository
  role       = "roles/artifactregistry.reader"
  member     = google_service_account.nodes.member
}

resource "google_service_account" "workers" {
  account_id   = "${var.name}-workers"
  display_name = "Philter Batch workers (${var.name})"
}

resource "google_service_account" "console" {
  account_id   = "${var.name}-console"
  display_name = "Philter Batch console (${var.name})"
}

resource "google_service_account_iam_member" "workers_workload_identity" {
  service_account_id = google_service_account.workers.name
  role               = "roles/iam.workloadIdentityUser"
  member             = "serviceAccount:${var.project}.svc.id.goog[${var.namespace}/${local.workers_service_account}]"

  # The pool PROJECT.svc.id.goog exists once the project's first cluster with Workload Identity does.
  depends_on = [google_container_cluster.this]
}

resource "google_service_account_iam_member" "console_workload_identity" {
  service_account_id = google_service_account.console.name
  role               = "roles/iam.workloadIdentityUser"
  member             = "serviceAccount:${var.project}.svc.id.goog[${var.namespace}/${local.console_service_account}]"

  # The pool PROJECT.svc.id.goog exists once the project's first cluster with Workload Identity does.
  depends_on = [google_container_cluster.this]
}

locals {
  # An IAM condition that matches the bucket itself (for listing, which names the bucket) and its objects under the
  # prefix. Listing is not limited by prefix: the condition sees the bucket, not the prefix asked for.
  input_condition = var.input_prefix == "" ? null : {
    title      = "input-prefix"
    expression = "resource.name == \"projects/_/buckets/${var.input_bucket}\" || resource.name.startsWith(\"projects/_/buckets/${var.input_bucket}/objects/${var.input_prefix}\")"
  }
  output_condition = var.output_prefix == "" ? null : {
    title      = "output-prefix"
    expression = "resource.name == \"projects/_/buckets/${var.output_bucket}\" || resource.name.startsWith(\"projects/_/buckets/${var.output_bucket}/objects/${var.output_prefix}\")"
  }
  bucket_grants = {
    workers-input  = { bucket = var.input_bucket, role = "roles/storage.objectViewer", member = google_service_account.workers.member, condition = local.input_condition }
    workers-output = { bucket = var.output_bucket, role = "roles/storage.objectUser", member = google_service_account.workers.member, condition = local.output_condition }
    console-output = { bucket = var.output_bucket, role = "roles/storage.objectUser", member = google_service_account.console.member, condition = local.output_condition }
  }
}

resource "google_storage_bucket_iam_member" "grants" {
  for_each = local.bucket_grants
  bucket   = each.value.bucket
  role     = each.value.role
  member   = each.value.member

  dynamic "condition" {
    for_each = each.value.condition == null ? [] : [each.value.condition]
    content {
      title      = condition.value.title
      expression = condition.value.expression
    }
  }
}

resource "google_secret_manager_secret_iam_member" "workers" {
  count     = local.pseudonymization_enabled ? 1 : 0
  secret_id = local.pseudonymization_secret
  role      = "roles/secretmanager.secretAccessor"
  member    = google_service_account.workers.member
}
