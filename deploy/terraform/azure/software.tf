# Argo Workflows (without its server) and Philter Batch. Neither creates Azure resources: no LoadBalancer services, no
# ingress, and no persistent volumes. Runs are started from the console, never by an apply.
resource "terraform_data" "ready" {
  count = var.install_software ? 1 : 0
  input = {
    workers_pool = azurerm_kubernetes_cluster_node_pool.workers.id
    identity     = [for f in azurerm_federated_identity_credential.this : f.id]
    grants       = [for g in azurerm_role_assignment.containers : g.id]
    secret       = [for s in azurerm_role_assignment.workers_secret : s.id]
    pulls        = azurerm_role_assignment.nodes_acr_pull.id
    admins       = [for a in azurerm_role_assignment.cluster_admins : a.id]
    endpoints    = concat([azurerm_private_endpoint.blob.id, azurerm_private_endpoint.registry.id, azurerm_private_endpoint.bootstrap.id], [for v in azurerm_private_endpoint.vault : v.id])
    dns          = [for l in azurerm_private_dns_zone_virtual_network_link.this : l.id]
  }

  # The operator's tunnel to the API goes through these. Depending on them makes a destroy uninstall the releases
  # before it removes the tunnel's path.
  depends_on = [
    azurerm_bastion_host.this,
    azurerm_linux_virtual_machine.access,
    azurerm_network_interface_security_group_association.access,
  ]
}

resource "helm_release" "argo_workflows" {
  count            = var.install_software ? 1 : 0
  name             = "argo-workflows"
  repository       = "https://argoproj.github.io/argo-helm"
  chart            = "argo-workflows"
  version          = var.argo_workflows_chart_version
  namespace        = var.argo_namespace
  create_namespace = true
  values           = [yamlencode(local.argo_values)]
  wait             = true
  timeout          = 900

  depends_on = [terraform_data.ready]
}

resource "helm_release" "philter_batch" {
  count            = var.install_software ? 1 : 0
  name             = local.release_name
  chart            = "${path.module}/../../helm/philter-batch"
  namespace        = var.namespace
  create_namespace = true
  values           = concat([yamlencode(local.philter_batch_values)], var.extra_chart_values)
  wait             = true
  timeout          = 900

  depends_on = [helm_release.argo_workflows, terraform_data.input_checks]
}

# Destroyed first, before the releases: refuses the destroy while a workflow in the namespace is running (or waiting
# at a gate). The check is scripts/check-no-running-workflows.sh, which the operator can also run by hand.
resource "terraform_data" "workflow_guard" {
  count = var.install_software ? 1 : 0
  input = {
    script      = "${path.root}/scripts/check-no-running-workflows.sh"
    server      = local.api_server
    server_name = azurerm_kubernetes_cluster.this.private_fqdn
    ca_data     = azurerm_kubernetes_cluster.this.kube_config[0].cluster_ca_certificate
    namespace   = var.namespace
    skip        = var.allow_destroy_while_running
  }

  provisioner "local-exec" {
    when    = destroy
    command = self.input.skip ? "echo 'Skipping the check for running workflows (allow_destroy_while_running).'" : "${self.input.script} --server ${self.input.server} --ca-data ${self.input.ca_data} --tls-server-name ${self.input.server_name} --namespace ${self.input.namespace}"
  }

  depends_on = [helm_release.philter_batch]
}
