# The log group Fluent Bit ships the pods' and the kubelet's logs to, and the identity it ships them with. Fluent Bit
# creates the log streams, never the group, so its role may write to this group only.

# Workers log IDs, counts, and reason codes, never document text, so a customer key is optional: CloudWatch Logs
# encrypts the group at rest either way.
resource "aws_cloudwatch_log_group" "pods" {
  name              = var.log_group_name
  retention_in_days = var.retention_days
  kms_key_id        = var.kms_key_arn
  skip_destroy      = var.keep_on_destroy
  tags              = var.tags
}

# The trust policy AWS documents for EKS Pod Identity, limited by the session tags EKS sets to one namespace and
# service account (https://docs.aws.amazon.com/eks/latest/userguide/pod-id-role.html).
resource "aws_iam_role" "shipper" {
  name = "${var.name}-pod-logs"
  assume_role_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect    = "Allow"
      Principal = { Service = "pods.eks.amazonaws.com" }
      Action    = ["sts:AssumeRole", "sts:TagSession"]
      Condition = {
        StringEquals = {
          "aws:RequestTag/kubernetes-namespace"       = [var.namespace]
          "aws:RequestTag/kubernetes-service-account" = [var.service_account]
        }
      }
    }]
  })
  tags = var.tags
}

# The only calls Fluent Bit's cloudwatch_logs output makes when it neither creates the group nor sets its retention
# (plugins/out_cloudwatch_logs/cloudwatch_api.c, v5.1.5).
resource "aws_iam_role_policy" "shipper" {
  name = "philter-batch-pod-logs"
  role = aws_iam_role.shipper.id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Sid    = "WritePodLogs"
      Effect = "Allow"
      Action = ["logs:CreateLogStream", "logs:PutLogEvents"]
      # The group, and (":*") its streams. Nothing outside the group.
      Resource = [aws_cloudwatch_log_group.pods.arn, "${aws_cloudwatch_log_group.pods.arn}:*"]
    }]
  })
}

resource "aws_eks_pod_identity_association" "shipper" {
  cluster_name    = var.cluster_name
  namespace       = var.namespace
  service_account = var.service_account
  role_arn        = aws_iam_role.shipper.arn
  tags            = var.tags
}
