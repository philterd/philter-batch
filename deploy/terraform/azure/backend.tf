# State is kept in a blob container in the customer's subscription, created once by hand (docs/docs/azure.md), never by this
# stack. The account, container, and key are given at init: terraform init -backend-config=backend.hcl.
terraform {
  backend "azurerm" {}
}
