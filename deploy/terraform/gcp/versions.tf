terraform {
  # Tested with 1.16.1. Mocked tests (terraform test) need 1.7 or later.
  required_version = ">= 1.16.0, < 1.17.0"

  required_providers {
    google = {
      source  = "hashicorp/google"
      version = "8.12.0"
    }
    random = {
      source  = "hashicorp/random"
      version = "3.7.2"
    }
    helm = {
      source  = "hashicorp/helm"
      version = "3.3.0"
    }
  }
}
