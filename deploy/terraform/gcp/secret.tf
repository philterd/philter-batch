# The pseudonymization secret, created by the stack: one random value from which Philter Batch derives its keys
# (docs/docs/configuration.md). The value comes from an ephemeral resource and is written through secret_data_wo, so it is
# in neither the plan nor the state. The secret is kept on destroy: prevent_destroy makes a plan that would delete it
# fail, so `terraform destroy` refuses until it is removed from the state (docs/docs/gcp.md, Destroy). It has no rotation:
# a new version would give later runs other keys.

# 64 letters and digits, about 381 bits, generated locally by the random provider (with crypto/rand).
ephemeral "random_password" "pseudonymization" {
  count   = var.create_pseudonymization_secret ? 1 : 0
  length  = 64
  special = false
}

resource "google_secret_manager_secret" "pseudonymization" {
  count     = var.create_pseudonymization_secret ? 1 : 0
  secret_id = "${var.name}-pseudonymization"
  annotations = {
    purpose = "Philter Batch pseudonymization secret: the keys of FPE_ENCRYPT_REPLACE, CRYPTO_REPLACE, HMAC_SHA256_REPLACE, and date shiftKeys are derived from it. Deleting it makes FPE values irreversible. Do not rotate it."
  }

  replication {
    dynamic "auto" {
      for_each = length(var.pseudonymization_secret_locations) == 0 ? [1] : []
      content {}
    }
    dynamic "user_managed" {
      for_each = length(var.pseudonymization_secret_locations) == 0 ? [] : [1]
      content {
        dynamic "replicas" {
          for_each = var.pseudonymization_secret_locations
          content {
            location = replicas.value
          }
        }
      }
    }
  }

  lifecycle {
    prevent_destroy = true
  }
}

# Written once: secret_data_wo_version stays 1, so later applies do not write a new version.
resource "google_secret_manager_secret_version" "pseudonymization" {
  count                  = var.create_pseudonymization_secret ? 1 : 0
  secret                 = google_secret_manager_secret.pseudonymization[0].id
  secret_data_wo         = ephemeral.random_password.pseudonymization[0].result
  secret_data_wo_version = 1
  deletion_policy        = "ABANDON"
}
