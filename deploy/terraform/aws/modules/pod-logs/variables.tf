variable "name" {
  description = "The stack's name, used in the log group's and role's names."
  type        = string
}

variable "log_group_name" {
  description = "The log group's name."
  type        = string
}

variable "cluster_name" {
  description = "The EKS cluster Fluent Bit runs in."
  type        = string
}

variable "namespace" {
  description = "Fluent Bit's namespace."
  type        = string
}

variable "service_account" {
  description = "Fluent Bit's service account."
  type        = string
}

variable "retention_days" {
  description = "How long CloudWatch Logs keeps the logs."
  type        = number
}

variable "kms_key_arn" {
  description = "A customer KMS key for the log group, or null for CloudWatch Logs' own encryption."
  type        = string
  default     = null
}

variable "keep_on_destroy" {
  description = "Leave the log group in the account when the stack is destroyed."
  type        = bool
}

variable "tags" {
  description = "Tags for the resources."
  type        = map(string)
  default     = {}
}
