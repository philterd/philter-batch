# --- Where -----------------------------------------------------------------------------------------------------------

variable "project" {
  description = "The Google Cloud project to deploy into. The data buckets, the Artifact Registry repository, and the pseudonymization secret are in it too."
  type        = string
}

variable "region" {
  description = "The region of the cluster, its network, and the Artifact Registry repository."
  type        = string
}

variable "name" {
  description = "A name for the stack, used in its resources' names."
  type        = string
  default     = "philter-batch"

  validation {
    condition     = can(regex("^[a-z][a-z0-9-]{0,18}[a-z0-9]$", var.name))
    error_message = "name must be 2 to 20 lowercase letters, digits, and hyphens, starting with a letter: it prefixes service account IDs, which are at most 30 characters."
  }
}

variable "labels" {
  description = "Labels for every resource that takes them."
  type        = map(string)
  default     = {}
}

# --- Data ------------------------------------------------------------------------------------------------------------

variable "input_bucket" {
  description = "The bucket runs read. Never created, changed, or deleted by this stack."
  type        = string
}

variable "input_prefix" {
  description = "The prefix under which runs read. Empty: the whole bucket."
  type        = string
  default     = ""
}

variable "output_bucket" {
  description = "The bucket runs write to, under output_prefix. Never created, changed, or deleted by this stack."
  type        = string
}

variable "output_prefix" {
  description = "The prefix under which runs write (the chart's output.prefix)."
  type        = string
  default     = "philter-batch/"

  validation {
    condition     = var.output_prefix == "" || endswith(var.output_prefix, "/")
    error_message = "output_prefix must end in / (or be empty)."
  }
}

# --- The pseudonymization secret -------------------------------------------------------------------------------------

variable "pseudonymization_secret" {
  description = "An existing Secret Manager secret in this project that keys FPE_ENCRYPT_REPLACE, CRYPTO_REPLACE, HMAC_SHA256_REPLACE, and a date filter's shiftKey, by its ID (philter-batch-pseudonymization) or resource name. The workers' service account gets roles/secretmanager.secretAccessor on it only. Terraform never reads or changes the value and never deletes the secret."
  type        = string
  default     = null
}

variable "create_pseudonymization_secret" {
  description = "Create the pseudonymization secret, <name>-pseudonymization, with a random value that is in neither the plan nor the state. It is kept on destroy (docs/docs/gcp.md)."
  type        = bool
  default     = false
}

variable "pseudonymization_secret_locations" {
  description = "With create_pseudonymization_secret: the regions to replicate the secret to. Empty: Google chooses (automatic replication)."
  type        = list(string)
  default     = []
}

# --- Network and cluster ---------------------------------------------------------------------------------------------

variable "subnet_cidr" {
  description = "The nodes' subnet. The control plane's private endpoint is in it too."
  type        = string
  default     = "10.10.0.0/20"
}

variable "pods_cidr" {
  description = "The pods' secondary range."
  type        = string
  default     = "10.20.0.0/16"
}

variable "services_cidr" {
  description = "The services' secondary range."
  type        = string
  default     = "10.30.0.0/20"
}

variable "release_channel" {
  description = "The cluster's GKE release channel: RAPID, REGULAR, or STABLE."
  type        = string
  default     = "REGULAR"
}

variable "node_zones" {
  description = "The zones nodes run in. Empty: every zone in the region. Fewer zones mean fewer system nodes, since the system pool keeps its minimum in each."
  type        = list(string)
  default     = []
}

variable "secrets_kms_key" {
  description = "A Cloud KMS key to encrypt Kubernetes Secrets in etcd with (application-layer encryption), by resource name. Null: Google's default encryption."
  type        = string
  default     = null
}

variable "deletion_protection" {
  description = "GKE's deletion protection on the cluster. A destroy fails while it is on."
  type        = bool
  default     = false
}

variable "system_nodes" {
  description = "The on-demand node pool: Argo's controller, the console, kube-dns, and the workflow's small steps. Sizes are per zone."
  type = object({
    machine_type  = optional(string, "e2-standard-4")
    min_per_zone  = optional(number, 1)
    max_per_zone  = optional(number, 2)
    disk_size_gib = optional(number, 50)
  })
  default = {}
}

variable "worker_nodes" {
  description = "The worker node pool: one worker pod per node with the default sizes. spot false uses on-demand VMs. Sizes are totals across zones."
  type = object({
    machine_type  = optional(string, "n2-standard-8")
    spot          = optional(bool, true)
    min_total     = optional(number, 0)
    max_total     = optional(number, 20)
    disk_size_gib = optional(number, 50)
  })
  default = {}
}

# --- Images ----------------------------------------------------------------------------------------------------------

variable "artifact_repository" {
  description = "The Artifact Registry Docker repository in this project and region that scripts/push-images-gcp.sh copied the images into."
  type        = string
  default     = "philter-batch"
}

variable "image_digests" {
  description = "Digests for images that images.yaml does not pin yet, such as philter-batch before it is published: name => sha256:..."
  type        = map(string)
  default     = {}
}

variable "check_images" {
  description = "Look each image up in Artifact Registry at plan time, so a missing one fails the plan rather than a pod."
  type        = bool
  default     = true
}

# --- Software --------------------------------------------------------------------------------------------------------

variable "install_software" {
  description = "Install Argo Workflows and the Philter Batch chart. False: the cluster only."
  type        = bool
  default     = true
}

variable "argo_workflows_chart_version" {
  description = "The argo-workflows chart's version. 2.0.18 (Argo Workflows v4.1.6) is the one tested with Philter Batch."
  type        = string
  default     = "2.0.18"
}

variable "namespace" {
  description = "Philter Batch's namespace."
  type        = string
  default     = "philter-batch"
}

variable "argo_namespace" {
  description = "Argo Workflows' namespace."
  type        = string
  default     = "argo"
}

variable "workers" {
  description = "The chart's worker pool: pods, CPUs and memory per pod, and threads per pod."
  type = object({
    count   = optional(number, 4)
    cpu     = optional(number, 4)
    memory  = optional(string, "6Gi")
    threads = optional(number, 1)
  })
  default = {}
}

variable "extra_chart_values" {
  description = "Further values for the Philter Batch chart, as YAML documents applied after the stack's own."
  type        = list(string)
  default     = []
}

variable "allow_destroy_while_running" {
  description = "Skip the check that refuses a destroy while a workflow is running."
  type        = bool
  default     = false
}
