# A regional GKE Standard cluster with private nodes and Dataplane V2, which enforces the chart's NetworkPolicy. The
# control plane is reached only at its DNS endpoint, by IAM; its IP endpoints are off, so no address is open to the
# internet. Workload Identity gives the pods their Google service accounts.

# Master authorized networks restrict the IP endpoints, which are off: the DNS endpoint is controlled by IAM.
#trivy:ignore:GCP-0061
resource "google_container_cluster" "this" {
  name            = var.name
  location        = var.region
  resource_labels = merge(var.labels, { "philterd-ai-stack" = var.name })

  network         = google_compute_network.this.id
  subnetwork      = google_compute_subnetwork.nodes.id
  networking_mode = "VPC_NATIVE"
  ip_allocation_policy {
    cluster_secondary_range_name  = "pods"
    services_secondary_range_name = "services"
  }
  datapath_provider = "ADVANCED_DATAPATH"

  private_cluster_config {
    enable_private_nodes = true
  }
  control_plane_endpoints_config {
    dns_endpoint_config {
      allow_external_traffic = true
    }
    ip_endpoints_config {
      enabled = false
    }
  }

  workload_identity_config {
    workload_pool = "${var.project}.svc.id.goog"
  }

  release_channel {
    channel = var.release_channel
  }

  dynamic "database_encryption" {
    for_each = var.secrets_kms_key == null ? [] : [var.secrets_kms_key]
    content {
      state    = "ENCRYPTED"
      key_name = database_encryption.value
    }
  }

  # The node pools are managed below. The provider deprecates this only for GKE 1.36.4 and later.
  remove_default_node_pool = true
  initial_node_count       = 1
  node_config {
    service_account = google_service_account.nodes.email
    oauth_scopes    = ["https://www.googleapis.com/auth/cloud-platform"]
    shielded_instance_config {
      enable_secure_boot = true
    }
  }

  deletion_protection = var.deletion_protection

  depends_on = [
    google_project_iam_member.nodes,
    google_compute_route.private_googleapis,
    google_dns_record_set.apex,
    google_dns_record_set.wildcard,
  ]
}

locals {
  node_config = {
    image_type = "COS_CONTAINERD"
    scopes     = ["https://www.googleapis.com/auth/cloud-platform"]
  }
}

resource "google_container_node_pool" "system" {
  name           = "system"
  cluster        = google_container_cluster.this.id
  node_locations = length(var.node_zones) > 0 ? var.node_zones : null

  autoscaling {
    min_node_count = var.system_nodes.min_per_zone
    max_node_count = var.system_nodes.max_per_zone
  }
  management {
    auto_repair  = true
    auto_upgrade = true
  }

  node_config {
    machine_type    = var.system_nodes.machine_type
    disk_size_gb    = var.system_nodes.disk_size_gib
    image_type      = local.node_config.image_type
    service_account = google_service_account.nodes.email
    oauth_scopes    = local.node_config.scopes
    labels          = local.system_selector
    workload_metadata_config {
      mode = "GKE_METADATA"
    }
    shielded_instance_config {
      enable_secure_boot          = true
      enable_integrity_monitoring = true
    }
  }
}

# Spot VMs by default. Workers only: the taint keeps everything else off, and a worker that loses its node is
# rescheduled and resumes from its last checkpoint.
resource "google_container_node_pool" "workers" {
  name           = "workers"
  cluster        = google_container_cluster.this.id
  node_locations = length(var.node_zones) > 0 ? var.node_zones : null

  autoscaling {
    total_min_node_count = var.worker_nodes.min_total
    total_max_node_count = var.worker_nodes.max_total
    location_policy      = "ANY"
  }
  management {
    auto_repair  = true
    auto_upgrade = true
  }

  node_config {
    machine_type    = var.worker_nodes.machine_type
    spot            = var.worker_nodes.spot
    disk_size_gb    = var.worker_nodes.disk_size_gib
    image_type      = local.node_config.image_type
    service_account = google_service_account.nodes.email
    oauth_scopes    = local.node_config.scopes
    labels          = local.workers_selector
    taint {
      key    = local.node_pool_label
      value  = "workers"
      effect = "NO_SCHEDULE"
    }
    workload_metadata_config {
      mode = "GKE_METADATA"
    }
    shielded_instance_config {
      enable_secure_boot          = true
      enable_integrity_monitoring = true
    }
  }
}
