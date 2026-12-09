variable "region" { type = string }
variable "name" {
  type    = string
  default = "intellitransfer"
  validation {
    condition     = can(regex("^[a-z][a-z0-9-]{2,18}$", var.name))
    error_message = "Use a lowercase service name of 3 to 19 characters."
  }
}
variable "vpc_id" { type = string }
variable "load_balancer_subnets" { type = list(string) }
variable "private_subnets" { type = list(string) }
variable "ingress_cidrs" { type = list(string) }
variable "sftp_egress_cidrs" {
  type    = list(string)
  default = []
}
variable "internal_load_balancer" {
  type    = bool
  default = true
}
variable "certificate_arn" { type = string }
variable "app_image" { type = string }
variable "scanner_image" {
  type    = string
  default = "clamav/clamav:1.4"
}
variable "database_security_group" { type = string }
variable "database_jdbc_url" {
  type      = string
  sensitive = true
  validation {
    condition     = can(regex("(?i)^jdbc:postgresql://.+sslmode=verify-full(&|$)", var.database_jdbc_url))
    error_message = "Use a PostgreSQL JDBC URL with sslmode=verify-full."
  }
}
variable "oidc_issuer" { type = string }
variable "oidc_client_id" { type = string }
variable "oidc_audience" { type = string }
variable "oidc_roles_claim" {
  type    = string
  default = "roles"
}
variable "connector_hosts" {
  type    = list(string)
  default = []
}
variable "connector_bucket_arns" {
  type    = list(string)
  default = []
}
variable "connector_kms_key_arns" {
  type    = list(string)
  default = []
}
variable "connector_secret_prefix" {
  type    = string
  default = "intellitransfer/"
}
variable "secrets" {
  description = "Map ECS environment variable names to complete Secrets Manager ARNs storing individual string values."
  type        = map(string)
  validation {
    condition = alltrue([for key in [
      "INTELLITRANSFER_DB_USER",
      "INTELLITRANSFER_DB_PASSWORD",
      "INTELLITRANSFER_OIDC_CLIENT_SECRET"
    ] : contains(keys(var.secrets), key)])
    error_message = "Provide the database username/password and OIDC client secret ARNs."
  }
}
