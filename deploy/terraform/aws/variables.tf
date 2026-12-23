# --- Where ---------------------------------------------------------------------------------------------------------

variable "region" {
  description = "The AWS region of the cluster, the buckets, and the ECR registry."
  type        = string
}

variable "name" {
  description = "The cluster's name and the prefix of every resource."
  type        = string
  default     = "philter-batch"

  validation {
    condition     = can(regex("^[a-z][a-z0-9-]{1,30}$", var.name))
    error_message = "name must be 2 to 31 lowercase letters, digits, and hyphens, starting with a letter."
  }
}

variable "tags" {
  description = "Tags for every AWS resource."
  type        = map(string)
  default     = {}
}

# --- The data ------------------------------------------------------------------------------------------------------

variable "input_bucket" {
  description = "The bucket holding the documents. Only referenced: the stack never creates, changes, or deletes it."
  type        = string
}

variable "input_prefix" {
  description = "The prefix under which the documents are. Empty for the whole bucket."
  type        = string
  default     = ""
}

variable "input_kms_key_arns" {
  description = "KMS keys the input is encrypted with (SSE-KMS). The workers may decrypt with them, through S3 only."
  type        = list(string)
  default     = []
}

variable "output_bucket" {
  description = "The bucket runs write to. Referenced unless create_output_bucket is true."
  type        = string
}

variable "output_prefix" {
  description = "The prefix under which runs write (<prefix>runs/<run_id>/). Empty, or ending with /."
  type        = string
  default     = "philter-batch/"

  validation {
    condition     = var.output_prefix == "" || endswith(var.output_prefix, "/")
    error_message = "output_prefix must be empty or end with /."
  }
}

variable "output_kms_key_arns" {
  description = "KMS keys the output bucket encrypts with (SSE-KMS). The workers and the console may use them, through S3 only. When the stack creates the bucket, the first is its default key."
  type        = list(string)
  default     = []
}

variable "create_output_bucket" {
  description = "Create the output bucket. It is kept on destroy (prevent_destroy); see docs/docs/aws.md."
  type        = bool
  default     = false
}

# --- Pseudonymization secret ----------------------------------------------------------------------------------------

variable "pseudonymization_secret_arn" {
  description = "An existing Secrets Manager secret, in this account and region, that keys FPE_ENCRYPT_REPLACE, CRYPTO_REPLACE, HMAC_SHA256_REPLACE, and a date filter's shiftKey: one random value of at least 32 bytes (docs/docs/configuration.md). The workers may read it (secretsmanager:GetSecretValue on this ARN only, and kms:Decrypt on its customer managed key through Secrets Manager, if it has one). Terraform never reads or changes its value and never deletes it. Null, with create_pseudonymization_secret false: policies using those strategies are refused."
  type        = string
  default     = null
  validation {
    condition     = var.pseudonymization_secret_arn == null || can(regex("^arn:aws[a-z-]*:secretsmanager:[a-z]{2}(-[a-z]+)+-[0-9]:[0-9]{12}:secret:[A-Za-z0-9/_+=.@-]+-[A-Za-z0-9]{6}$", var.pseudonymization_secret_arn))
    error_message = "pseudonymization_secret_arn must be a secret's full ARN, ending in the six characters Secrets Manager adds to its name."
  }
}

variable "create_pseudonymization_secret" {
  description = "Create the pseudonymization secret, with a random value that is in neither the plan nor the state (written through secret_string_wo). It is kept on destroy (prevent_destroy); see docs/docs/aws.md. Cannot be combined with pseudonymization_secret_arn."
  type        = bool
  default     = false
}

variable "pseudonymization_secret_kms_key_arn" {
  description = "A customer managed KMS key to encrypt a created pseudonymization secret with. Null: Secrets Manager's AWS managed key. For an existing secret, its own key is used, as Secrets Manager reports it."
  type        = string
  default     = null
}

variable "console_reads_pseudonymization_secret" {
  description = "Let the console read the pseudonymization secret too, so an operator can run fpe-key in it. Anyone who can run commands in the console can then reverse the runs' FPE values. False: only the workflow's pods read it, and fpe-key runs elsewhere with the operator's own credentials."
  type        = bool
  default     = false
}

# --- Network -------------------------------------------------------------------------------------------------------

variable "registry_layer_buckets" {
  description = "With internet_access: the S3 buckets public registries redirect image layer downloads to, which the S3 gateway endpoint must allow (s3:GetObject only) when they are in the stack's region. Docker Hub's, in us-east-1, is docker-images-prod."
  type        = list(string)
  default     = ["docker-images-prod"]

  validation {
    condition     = alltrue([for b in var.registry_layer_buckets : can(regex("^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$", b))])
    error_message = "Each registry layer bucket must be an S3 bucket name."
  }
}

variable "internet_access" {
  description = "Give the nodes a route to the internet and pull the images from their public registries (Docker Hub and quay.io), by digest. False (the default): no route to the internet, and the images come from the account's ECR, copied there by scripts/push-images.sh. With create_vpc, true adds an internet gateway, a public subnet, and one NAT gateway; with an existing VPC, its subnets must already route to the internet."
  type        = bool
  default     = false
}

variable "create_vpc" {
  description = "Create a VPC with private subnets (and, with internet_access, a NAT gateway). When false, give vpc_id, subnet_ids, and route_table_ids."
  type        = bool
  default     = true
}

variable "vpc_cidr" {
  description = "The new VPC's CIDR block. Each private subnet is a /20 of it."
  type        = string
  default     = "10.80.0.0/16"
}

variable "availability_zone_count" {
  description = "How many availability zones the new VPC's private subnets span."
  type        = number
  default     = 2

  validation {
    condition     = var.availability_zone_count >= 2 && var.availability_zone_count <= 6
    error_message = "availability_zone_count must be between 2 and 6: EKS needs subnets in at least two zones."
  }
}

variable "vpc_id" {
  description = "An existing VPC, when create_vpc is false. It needs DNS support and DNS hostnames turned on."
  type        = string
  default     = null
}

variable "subnet_ids" {
  description = "Existing private subnets in at least two availability zones, when create_vpc is false."
  type        = list(string)
  default     = []
}

variable "route_table_ids" {
  description = "The existing subnets' route tables, for the S3 gateway endpoint, when create_vpc is false."
  type        = list(string)
  default     = []
}

variable "create_vpc_endpoints" {
  description = "Create the S3 gateway endpoint and the interface endpoints. Turn off only for an existing VPC that already has all of them, with an S3 endpoint policy that allows the same buckets."
  type        = bool
  default     = true
}

# --- Cluster -------------------------------------------------------------------------------------------------------

variable "kubernetes_version" {
  description = "The cluster's Kubernetes version. EKS's default since late 2026, with standard support to 2027-11-30."
  type        = string
  default     = "1.37"
}

variable "service_cidr" {
  description = "The cluster's Kubernetes Service CIDR. Must not overlap the VPC or any network the pods reach."
  type        = string
  default     = "172.20.0.0/16"

  validation {
    condition     = can(cidrhost(var.service_cidr, 1))
    error_message = "service_cidr must be a CIDR block."
  }
}

variable "addon_versions" {
  description = "EKS add-on versions by name (vpc-cni, kube-proxy, eks-pod-identity-agent, coredns). Unlisted add-ons get EKS's default for the Kubernetes version."
  type        = map(string)
  default     = {}
}

variable "cluster_public_access_cidrs" {
  description = "CIDRs allowed to reach a public cluster endpoint. Empty (the default): the endpoint is private only."
  type        = list(string)
  default     = []

  validation {
    condition     = alltrue([for c in var.cluster_public_access_cidrs : can(cidrhost(c, 0)) && c != "0.0.0.0/0"])
    error_message = "cluster_public_access_cidrs must be CIDR blocks, and not 0.0.0.0/0."
  }
}

variable "access_host_enabled" {
  description = "Create an SSM access host with no inbound access, through which the operator forwards a local port to the private cluster endpoint. Turn off when the operator reaches the VPC another way, or uses cluster_public_access_cidrs."
  type        = bool
  default     = true
}

variable "access_host_instance_type" {
  description = "The access host's instance type."
  type        = string
  default     = "t3.micro"
}

variable "kubernetes_api_server" {
  description = "The address Terraform's Helm provider and the destroy check use for the cluster's API, such as https://127.0.0.1:8443 through the access host's port forward. Null: the cluster's own endpoint."
  type        = string
  default     = null

  validation {
    condition     = var.kubernetes_api_server == null || can(regex("^https://[^ ]+$", var.kubernetes_api_server))
    error_message = "kubernetes_api_server must be an https:// URL."
  }
}

variable "operator_principal_arn" {
  description = "The IAM role or user given cluster admin through an EKS access entry. Null: the role or user running Terraform."
  type        = string
  default     = null
}

variable "secrets_kms_key_arn" {
  description = "A KMS key for envelope encryption of Kubernetes secrets. Null: EKS's default encryption with an AWS owned key."
  type        = string
  default     = null
}

variable "cluster_log_types" {
  description = "Control plane logs sent to CloudWatch Logs."
  type        = list(string)
  default     = ["api", "audit", "authenticator", "controllerManager", "scheduler"]
}

variable "cluster_log_retention_days" {
  description = "Retention of the control plane log group, which is deleted with the stack."
  type        = number
  default     = 90
}

variable "pod_logs" {
  description = "Ships every container's logs (workers, console, Argo, and the cluster's own pods) and the kubelet's to a CloudWatch log group with Fluent Bit. On by default. keep_on_destroy leaves the log group, and its logs, in the account after a destroy; kms_key_arn encrypts it with a symmetric customer key, whose policy must allow CloudWatch Logs (docs/docs/aws.md)."
  type = object({
    enabled         = optional(bool, true)
    retention_days  = optional(number, 90)
    kms_key_arn     = optional(string)
    keep_on_destroy = optional(bool, true)
  })
  default = {}

  validation {
    condition     = contains([1, 3, 5, 7, 14, 30, 60, 90, 120, 150, 180, 365, 400, 545, 731, 1096, 1827, 2192, 2557, 2922, 3288, 3653], var.pod_logs.retention_days)
    error_message = "pod_logs.retention_days must be a retention CloudWatch Logs accepts, such as 30, 90, or 365."
  }
  validation {
    condition     = var.pod_logs.kms_key_arn == null || can(regex("^arn:[^:]+:kms:[^:]+:[0-9]{12}:key/", coalesce(var.pod_logs.kms_key_arn, "x")))
    error_message = "pod_logs.kms_key_arn must be a KMS key's ARN, not an alias."
  }
}

variable "fluent_bit_chart_version" {
  description = "The fluent-bit chart's version (https://fluent.github.io/helm-charts). Its image is pinned in images.yaml."
  type        = string
  default     = "0.58.3"
}

variable "system_nodes" {
  description = "The on-demand node group: Argo's controller, the console, CoreDNS, and the workflow's small steps (inventory and finalize need about 0.5 KB of memory per input file)."
  type = object({
    instance_types = optional(list(string), ["m7i.xlarge", "m6i.xlarge"])
    desired_size   = optional(number, 2)
    min_size       = optional(number, 1)
    max_size       = optional(number, 3)
    disk_size_gib  = optional(number, 50)
  })
  default = {}
}

variable "worker_nodes" {
  description = "The worker node group: one worker pod per node with the default sizes. capacity_type is SPOT or ON_DEMAND."
  type = object({
    instance_types = optional(list(string), ["c7i.2xlarge", "c6i.2xlarge", "m7i.2xlarge", "m6i.2xlarge"])
    capacity_type  = optional(string, "SPOT")
    desired_size   = optional(number, 4)
    min_size       = optional(number, 0)
    max_size       = optional(number, 20)
    disk_size_gib  = optional(number, 50)
  })
  default = {}

  validation {
    condition     = contains(["SPOT", "ON_DEMAND"], var.worker_nodes.capacity_type)
    error_message = "worker_nodes.capacity_type must be SPOT or ON_DEMAND."
  }
}

# --- Images --------------------------------------------------------------------------------------------------------

variable "ecr_registry" {
  description = "The registry scripts/push-images.sh copied the images to. Null: this account's ECR registry in the region. Not used with internet_access."
  type        = string
  default     = null
}

variable "image_digests" {
  description = "Image digests by name in deploy/helm/philter-batch/images.yaml. Required for an image images.yaml does not pin (philter-batch, until it is published); must equal the pinned digest otherwise."
  type        = map(string)
  default     = {}

  validation {
    condition     = alltrue([for d in values(var.image_digests) : can(regex("^sha256:[a-f0-9]{64}$", d))])
    error_message = "Each image digest must be sha256: followed by 64 lowercase hex characters."
  }
}

variable "check_images_in_ecr" {
  description = "Look up each image in ECR at plan time, so a missing image fails the plan rather than a pod. Not used with internet_access."
  type        = bool
  default     = true
}

# --- Software ------------------------------------------------------------------------------------------------------

variable "install_software" {
  description = "Install Argo Workflows and Philter Batch with Helm. False for the first apply when the API is reached through the access host, which does not exist yet."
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
  description = "Further values for the Philter Batch chart, as YAML documents, applied after the stack's own."
  type        = list(string)
  default     = []
}

variable "allow_destroy_while_running" {
  description = "Skip the destroy-time check for running workflows. Takes effect after an apply."
  type        = bool
  default     = false
}
