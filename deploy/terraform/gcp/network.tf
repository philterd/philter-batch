# A VPC with no route to the internet: its only route out is to private.googleapis.com, through which the nodes reach
# Cloud Storage, Secret Manager, Artifact Registry, Cloud Logging, and GKE's APIs. There is no Cloud NAT, and nodes
# have no external addresses.

resource "google_compute_network" "this" {
  name                            = var.name
  auto_create_subnetworks         = false
  delete_default_routes_on_create = true
}

resource "google_compute_subnetwork" "nodes" {
  name                     = "${var.name}-nodes"
  network                  = google_compute_network.this.id
  region                   = var.region
  ip_cidr_range            = var.subnet_cidr
  private_ip_google_access = true

  secondary_ip_range {
    range_name    = "pods"
    ip_cidr_range = var.pods_cidr
  }
  secondary_ip_range {
    range_name    = "services"
    ip_cidr_range = var.services_cidr
  }

  log_config {
    aggregation_interval = "INTERVAL_5_MIN"
    flow_sampling        = 0.5
    metadata             = "INCLUDE_ALL_METADATA"
  }
}

# Private Google Access needs a route to the default internet gateway; packets to these addresses stay in Google's
# network (https://cloud.google.com/vpc/docs/configure-private-google-access).
resource "google_compute_route" "private_googleapis" {
  name             = "${var.name}-private-googleapis"
  network          = google_compute_network.this.id
  dest_range       = local.private_googleapis
  next_hop_gateway = "default-internet-gateway"
}

# Egress: denied except to the network itself and private.googleapis.com. GKE adds its own rules for the control
# plane's traffic to the nodes. The metadata server is not subject to firewall rules.
resource "google_compute_firewall" "deny_egress" {
  name               = "${var.name}-deny-egress"
  network            = google_compute_network.this.id
  direction          = "EGRESS"
  priority           = 65000
  destination_ranges = ["0.0.0.0/0"]
  deny {
    protocol = "all"
  }
}

resource "google_compute_firewall" "allow_internal_egress" {
  name               = "${var.name}-allow-internal-egress"
  network            = google_compute_network.this.id
  direction          = "EGRESS"
  priority           = 1000
  destination_ranges = [var.subnet_cidr, var.pods_cidr, var.services_cidr]
  allow {
    protocol = "all"
  }
}

resource "google_compute_firewall" "allow_googleapis_egress" {
  name               = "${var.name}-allow-googleapis-egress"
  network            = google_compute_network.this.id
  direction          = "EGRESS"
  priority           = 1000
  destination_ranges = [local.private_googleapis]
  allow {
    protocol = "tcp"
    ports    = ["443"]
  }
}

# Private DNS: googleapis.com, pkg.dev (Artifact Registry), and gcr.io resolve to private.googleapis.com in this
# network only.
locals {
  private_zones = {
    googleapis = "googleapis.com."
    pkg-dev    = "pkg.dev."
    gcr-io     = "gcr.io."
  }
}

resource "google_dns_managed_zone" "private" {
  for_each   = local.private_zones
  name       = "${var.name}-${each.key}"
  dns_name   = each.value
  visibility = "private"
  private_visibility_config {
    networks {
      network_url = google_compute_network.this.id
    }
  }
}

resource "google_dns_record_set" "apex" {
  for_each     = local.private_zones
  managed_zone = google_dns_managed_zone.private[each.key].name
  name         = each.key == "googleapis" ? "private.googleapis.com." : each.value
  type         = "A"
  ttl          = 300
  rrdatas      = local.private_googleapis_ips
}

resource "google_dns_record_set" "wildcard" {
  for_each     = local.private_zones
  managed_zone = google_dns_managed_zone.private[each.key].name
  name         = "*.${each.value}"
  type         = "CNAME"
  ttl          = 300
  rrdatas      = [each.key == "googleapis" ? "private.googleapis.com." : each.value]
}
