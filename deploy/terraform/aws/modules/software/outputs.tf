output "philter_batch_values" {
  description = "The Philter Batch chart's values as passed."
  value       = var.chart_values
}

output "argo_values" {
  description = "The argo-workflows chart's values as passed."
  value       = var.argo_values
}

output "fluent_bit_values" {
  description = "The fluent-bit chart's values as passed, or null when pod_logs is off."
  value       = var.fluent_bit.enabled ? var.fluent_bit.values : null
}
