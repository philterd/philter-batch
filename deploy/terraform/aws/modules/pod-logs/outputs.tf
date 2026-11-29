output "log_group_name" {
  description = "The pods' log group."
  value       = aws_cloudwatch_log_group.pods.name
}

output "log_group_arn" {
  description = "The pods' log group's ARN."
  value       = aws_cloudwatch_log_group.pods.arn
}

output "role_arn" {
  description = "Fluent Bit's IAM role."
  value       = aws_iam_role.shipper.arn
}

output "policy" {
  description = "Fluent Bit's IAM policy, as JSON."
  value       = aws_iam_role_policy.shipper.policy
}

output "pod_identity_association_id" {
  description = "Fluent Bit's Pod Identity association, which its pods need before they start."
  value       = aws_eks_pod_identity_association.shipper.association_id
}

output "retention_days" {
  description = "The log group's retention."
  value       = aws_cloudwatch_log_group.pods.retention_in_days
}

output "kms_key_arn" {
  description = "The log group's customer KMS key, or null."
  value       = aws_cloudwatch_log_group.pods.kms_key_id
}

output "keep_on_destroy" {
  description = "Whether the log group is left in the account on destroy."
  value       = aws_cloudwatch_log_group.pods.skip_destroy
}

output "trust_policy" {
  description = "Fluent Bit's role's trust policy, as JSON."
  value       = aws_iam_role.shipper.assume_role_policy
}

output "association" {
  description = "The namespace and service account Fluent Bit's role is bound to."
  value = {
    namespace       = aws_eks_pod_identity_association.shipper.namespace
    service_account = aws_eks_pod_identity_association.shipper.service_account
  }
}
