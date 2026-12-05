locals {
  # --- Images, from the file push-images-gcp.sh copies by -------------------------------------------------------------
  images_file = "${path.module}/../../helm/philter-batch/images.yaml"
  # Fluent Bit is only for the AWS stack: GKE ships container logs to Cloud Logging itself.
  images = { for k, v in yamldecode(file(local.images_file)).images : k => v if k != "fluent-bit" }
  digests = {
    for name, image in local.images : name => (
      try(image.digest, "") != "" ? image.digest : lookup(var.image_digests, name, "")
    )
  }
  digest_mismatches = [
    for name, digest in var.image_digests : name
    if try(local.images[name].digest, "") != "" && local.images[name].digest != digest
  ]
  unknown_images  = [for name in keys(var.image_digests) : name if !contains(keys(local.images), name)]
  missing_digests = [for name, digest in local.digests : name if digest == ""]
  registry        = "${var.region}-docker.pkg.dev/${var.project}/${var.artifact_repository}"
  image_ref       = { for name, image in local.images : name => { registry = local.registry, repository = image.repository } }
  argo_tag        = { for name in ["workflow-controller", "argoexec", "argo-workflows-crdinstaller"] : name => "${local.images[name].tag}@${local.digests[name]}" }

  # --- Placement: one label and one taint, shared by the node pools and the chart values -----------------------------
  node_pool_label  = "philterd.ai/node-pool"
  system_selector  = { (local.node_pool_label) = "system" }
  workers_selector = { (local.node_pool_label) = "workers" }
  workers_tolerations = [{
    key      = local.node_pool_label
    operator = "Equal"
    value    = "workers"
    effect   = "NoSchedule"
  }]

  # --- The chart's Kubernetes service accounts, bound to Google service accounts through Workload Identity -----------
  release_name            = "philter-batch"
  workers_service_account = "philter-batch"
  console_service_account = "philter-batch-console"

  # --- The pseudonymization secret ------------------------------------------------------------------------------------
  pseudonymization_enabled = var.create_pseudonymization_secret || var.pseudonymization_secret != null
  # Its resource name, projects/<number>/secrets/<id> as Secret Manager gives it, or as given.
  pseudonymization_secret = (var.create_pseudonymization_secret ? google_secret_manager_secret.pseudonymization[0].name
    : var.pseudonymization_secret == null ? null
    : startswith(var.pseudonymization_secret, "projects/") ? var.pseudonymization_secret
  : "projects/${var.project}/secrets/${var.pseudonymization_secret}")

  # --- Private Google Access: Google's APIs at private.googleapis.com, routable only from inside Google Cloud ---------
  private_googleapis     = "199.36.153.8/30"
  private_googleapis_ips = [for i in range(4) : cidrhost(local.private_googleapis, i)]

  dns_endpoint          = google_container_cluster.this.control_plane_endpoints_config[0].dns_endpoint_config[0].endpoint
  kubernetes_service_ip = cidrhost(var.services_cidr, 1)

  # --- Chart values ---------------------------------------------------------------------------------------------------
  argo_values = {
    server = { enabled = false } # the console replaces it; nothing listens outside the cluster
    crds = {
      upgradeJob = {
        image        = merge(local.image_ref["argo-workflows-crdinstaller"], { tag = local.argo_tag["argo-workflows-crdinstaller"] })
        nodeSelector = local.system_selector
      }
    }
    controller = {
      image        = merge(local.image_ref["workflow-controller"], { tag = local.argo_tag["workflow-controller"] })
      nodeSelector = local.system_selector
      # Only workflows that reference a WorkflowTemplate run, as the console's submit does, so the console's
      # permission to create workflows cannot run an arbitrary pod as the workers' service account.
      workflowRestrictions = { templateReferencing = "Strict" }
    }
    executor = {
      image = merge(local.image_ref["argoexec"], { tag = local.argo_tag["argoexec"] })
    }
  }

  philter_batch_values = {
    image = merge(
      { registry = local.registry },
      try(local.images["philter-batch"].digest, "") == "" ? { digest = local.digests["philter-batch"] } : {}
    )
    store            = { type = "gcs" }
    pseudonymization = local.pseudonymization_enabled ? { gcpSecret = local.pseudonymization_secret } : {}
    output           = { bucket = var.output_bucket, prefix = var.output_prefix }
    serviceAccount = {
      create      = true
      name        = local.workers_service_account
      annotations = { "iam.gke.io/gcp-service-account" = google_service_account.workers.email }
    }
    console = {
      serviceAccount = {
        create      = true
        name        = local.console_service_account
        annotations = { "iam.gke.io/gcp-service-account" = google_service_account.console.email }
      }
      nodeSelector = local.system_selector
    }
    workers = {
      count        = var.workers.count
      cpu          = var.workers.cpu
      memory       = var.workers.memory
      threads      = var.workers.threads
      nodeSelector = local.workers_selector
      tolerations  = local.workers_tolerations
    }
    steps = { nodeSelector = local.system_selector }
    networkPolicy = {
      enabled = true
      # The control plane's private endpoint is in the nodes' subnet. The kubernetes Service's ClusterIP is listed
      # too, for a dataplane that matches the address before it is translated.
      kubernetesApi = { to = [
        { ipBlock = { cidr = var.subnet_cidr } },
        { ipBlock = { cidr = "${local.kubernetes_service_ip}/32" } },
      ] }
      # Cloud Storage and Secret Manager, at private.googleapis.com, which the private DNS zones resolve them to.
      objectStore    = { to = [{ ipBlock = { cidr = local.private_googleapis } }] }
      secretsManager = { to = local.pseudonymization_enabled ? [{ ipBlock = { cidr = local.private_googleapis } }] : [] }
      # GKE's metadata server, with Dataplane V2: Workload Identity's credentials come from it.
      metadataServer = {
        to    = [{ ipBlock = { cidr = "169.254.169.254/32" } }]
        ports = [{ port = 80, protocol = "TCP" }, { port = 8080, protocol = "TCP" }]
      }
    }
  }
}

# The buckets' settings, read only to check them. Never managed by this stack.
data "google_storage_bucket" "input" {
  name = var.input_bucket
}

data "google_storage_bucket" "output" {
  name = var.output_bucket
}

# Checks across variables, so a bad combination fails the plan.
resource "terraform_data" "input_checks" {
  lifecycle {
    precondition {
      condition = var.input_bucket != var.output_bucket || (
        var.input_prefix != "" && var.output_prefix != "" &&
        !startswith(var.output_prefix, var.input_prefix) && !startswith(var.input_prefix, var.output_prefix)
      )
      error_message = "The output (output_bucket and output_prefix) must not overlap the input (input_bucket and input_prefix)."
    }
    precondition {
      condition     = length(local.digest_mismatches) == 0
      error_message = "image_digests differs from deploy/helm/philter-batch/images.yaml for: ${join(", ", local.digest_mismatches)}."
    }
    precondition {
      condition     = length(local.unknown_images) == 0
      error_message = "image_digests names images not in deploy/helm/philter-batch/images.yaml: ${join(", ", local.unknown_images)}."
    }
    precondition {
      condition     = length(local.missing_digests) == 0
      error_message = "No digest for: ${join(", ", local.missing_digests)}. images.yaml does not pin it; set it in image_digests."
    }
    precondition {
      condition     = !(var.create_pseudonymization_secret && var.pseudonymization_secret != null)
      error_message = "Set pseudonymization_secret (an existing secret) or create_pseudonymization_secret, not both."
    }
    precondition {
      condition = var.pseudonymization_secret == null || can(regex(
        "^(projects/(${var.project}|[0-9]+)/secrets/)?[A-Za-z0-9_-]{1,255}$", coalesce(var.pseudonymization_secret, "x")
      ))
      error_message = "pseudonymization_secret must be a secret in this project, by its ID or resource name (projects/PROJECT/secrets/ID)."
    }
    # Access is limited to the prefixes with IAM conditions, which need uniform bucket-level access.
    precondition {
      condition     = data.google_storage_bucket.input.uniform_bucket_level_access && data.google_storage_bucket.output.uniform_bucket_level_access
      error_message = "The input and output buckets need uniform bucket-level access, so access can be limited to the prefixes with IAM conditions."
    }
  }
}
