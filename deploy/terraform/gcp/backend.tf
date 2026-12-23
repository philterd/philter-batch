# State is kept in a GCS bucket in the customer's project, created once by hand (docs/docs/gcp.md), never by this stack.
# The bucket and prefix are given at init: terraform init -backend-config=backend.hcl.
terraform {
  backend "gcs" {}
}
