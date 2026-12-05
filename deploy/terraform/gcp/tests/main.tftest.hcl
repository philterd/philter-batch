# Plans the whole stack against mocked Google and Helm providers: no project, credentials, or cluster. Invented names
# throughout. Run from deploy/terraform/gcp: terraform init -backend=false && terraform test

mock_provider "google" {
  mock_data "google_client_config" {
    defaults = { access_token = "invented-token" }
  }
  mock_data "google_storage_bucket" {
    defaults = { uniform_bucket_level_access = true }
  }
  mock_resource "google_container_cluster" {
    override_during = plan
    defaults = {
      control_plane_endpoints_config = {
        dns_endpoint_config = { endpoint = "gke-0123456789abcdef.us-central1.gke.goog", allow_external_traffic = true }
        ip_endpoints_config = { enabled = false }
      }
    }
  }
  mock_resource "google_service_account" {
    override_during = plan
    defaults = {
      email  = "philter-batch-sa@example-project.iam.gserviceaccount.com"
      member = "serviceAccount:philter-batch-sa@example-project.iam.gserviceaccount.com"
      name   = "projects/example-project/serviceAccounts/philter-batch-sa@example-project.iam.gserviceaccount.com"
    }
  }
  mock_resource "google_secret_manager_secret" {
    override_during = plan
    defaults        = { name = "projects/123456789012/secrets/philter-batch-pseudonymization" }
  }
}

mock_provider "helm" {}

variables {
  project       = "example-project"
  region        = "us-central1"
  input_bucket  = "example-input-bucket"
  input_prefix  = "documents/"
  output_bucket = "example-output-bucket"
  output_prefix = "philter-batch/"
  image_digests = {
    "philter-batch" = "sha256:1111111111111111111111111111111111111111111111111111111111111111"
  }
}

run "private_network" {
  command = plan

  assert {
    condition     = google_compute_network.this.delete_default_routes_on_create
    error_message = "The network must not have a default route to the internet."
  }
  assert {
    condition     = google_compute_route.private_googleapis.dest_range == "199.36.153.8/30"
    error_message = "The only route out must be to private.googleapis.com."
  }
  assert {
    condition     = google_compute_subnetwork.nodes.private_ip_google_access
    error_message = "The nodes' subnet needs Private Google Access."
  }
  assert {
    condition     = google_compute_firewall.deny_egress.destination_ranges == toset(["0.0.0.0/0"])
    error_message = "Egress must be denied by default."
  }
  assert {
    condition     = toset(keys(google_dns_managed_zone.private)) == toset(["googleapis", "pkg-dev", "gcr-io"])
    error_message = "Unexpected private DNS zones."
  }
  assert {
    condition     = google_dns_record_set.wildcard["googleapis"].rrdatas == tolist(["private.googleapis.com."])
    error_message = "*.googleapis.com must resolve to private.googleapis.com."
  }
}

run "cluster" {
  command = plan

  assert {
    condition     = google_container_cluster.this.private_cluster_config[0].enable_private_nodes
    error_message = "Nodes must be private."
  }
  assert {
    condition     = !google_container_cluster.this.control_plane_endpoints_config[0].ip_endpoints_config[0].enabled
    error_message = "The control plane's IP endpoints must be off."
  }
  assert {
    condition     = google_container_cluster.this.datapath_provider == "ADVANCED_DATAPATH"
    error_message = "Dataplane V2 enforces the chart's NetworkPolicy."
  }
  assert {
    condition     = google_container_node_pool.workers.node_config[0].spot
    error_message = "Workers run on Spot VMs by default."
  }
  assert {
    condition     = google_container_node_pool.workers.node_config[0].taint[0].effect == "NO_SCHEDULE"
    error_message = "The workers' pool must be tainted."
  }
  assert {
    condition     = google_container_node_pool.workers.node_config[0].workload_metadata_config[0].mode == "GKE_METADATA"
    error_message = "Workload Identity needs GKE's metadata server on the nodes."
  }
}

run "least_access" {
  command = plan

  assert {
    condition     = google_storage_bucket_iam_member.grants["workers-input"].role == "roles/storage.objectViewer"
    error_message = "The workers only read the input."
  }
  assert {
    condition     = strcontains(google_storage_bucket_iam_member.grants["workers-input"].condition[0].expression, "objects/documents/")
    error_message = "The workers' input access must be limited to the input prefix."
  }
  assert {
    condition     = strcontains(google_storage_bucket_iam_member.grants["console-output"].condition[0].expression, "objects/philter-batch/")
    error_message = "The console's access must be limited to the output prefix."
  }
  assert {
    condition     = !contains(keys(google_storage_bucket_iam_member.grants), "console-input")
    error_message = "The console has nothing on the input."
  }
  assert {
    condition     = google_service_account_iam_member.workers_workload_identity.member == "serviceAccount:example-project.svc.id.goog[philter-batch/philter-batch]"
    error_message = "Only the workers' Kubernetes service account may use the workers' Google service account."
  }
  assert {
    condition     = length(google_secret_manager_secret_iam_member.workers) == 0
    error_message = "No secret access without a pseudonymization secret."
  }
}

run "existing_secret" {
  command = plan
  variables {
    pseudonymization_secret = "philter-batch-pseudonymization"
  }

  assert {
    condition     = google_secret_manager_secret_iam_member.workers[0].secret_id == "projects/example-project/secrets/philter-batch-pseudonymization"
    error_message = "The workers get access to the given secret only."
  }
  assert {
    condition     = output.pseudonymization_secret == "projects/example-project/secrets/philter-batch-pseudonymization"
    error_message = "Unexpected secret: ${output.pseudonymization_secret}"
  }
}

run "created_secret" {
  command = plan
  variables {
    create_pseudonymization_secret = true
  }

  assert {
    condition     = google_secret_manager_secret_version.pseudonymization[0].secret_data_wo_version == "1"
    error_message = "The value is written once."
  }
  assert {
    condition     = output.pseudonymization_secret == "projects/123456789012/secrets/philter-batch-pseudonymization"
    error_message = "Unexpected secret: ${output.pseudonymization_secret}"
  }
}

run "both_secrets_refused" {
  command = plan
  variables {
    pseudonymization_secret        = "philter-batch-pseudonymization"
    create_pseudonymization_secret = true
  }
  expect_failures = [terraform_data.input_checks]
}

run "secret_in_another_project_refused" {
  command = plan
  variables {
    pseudonymization_secret = "projects/other-project/secrets/philter-batch-pseudonymization"
  }
  expect_failures = [terraform_data.input_checks]
}

run "overlapping_output_refused" {
  command = plan
  variables {
    output_bucket = "example-input-bucket"
    output_prefix = "documents/out/"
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

run "buckets_without_uniform_access_refused" {
  command = plan

  override_data {
    target = data.google_storage_bucket.output
    values = { uniform_bucket_level_access = false }
  }
  expect_failures = [terraform_data.input_checks]
}
