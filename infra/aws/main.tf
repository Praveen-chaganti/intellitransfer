terraform {
  required_version = ">= 1.8"
  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "~> 6.0"
    }
  }
}

provider "aws" { region = var.region }

data "aws_caller_identity" "current" {}
data "aws_partition" "current" {}

locals {
  app_port = 8080
  db_port  = 5432
  base_arn = format("arn:%s", data.aws_partition.current.partition)
  secret_ns = format("%s:secretsmanager:%s:%s:secret:%s*", local.base_arn, var.region,
  data.aws_caller_identity.current.account_id, var.connector_secret_prefix)
  app_environment = {
    INTELLITRANSFER_DB_URL                     = var.database_jdbc_url
    INTELLITRANSFER_OIDC_ISSUER                = var.oidc_issuer
    INTELLITRANSFER_OIDC_CLIENT_ID             = var.oidc_client_id
    INTELLITRANSFER_OIDC_AUDIENCE              = var.oidc_audience
    INTELLITRANSFER_OIDC_ROLES_CLAIM           = var.oidc_roles_claim
    INTELLITRANSFER_STORAGE_BUCKET             = aws_s3_bucket.payloads.bucket
    INTELLITRANSFER_STORAGE_KMS_KEY            = aws_kms_key.payloads.arn
    INTELLITRANSFER_AWS_REGION                 = var.region
    INTELLITRANSFER_CLAMAV_HOST                = "127.0.0.1"
    INTELLITRANSFER_CONNECTOR_HOSTS            = join(",", var.connector_hosts)
    INTELLITRANSFER_SECRET_PREFIX              = var.connector_secret_prefix
    INTELLITRANSFER_SECURE_COOKIE              = "true"
    SERVER_ADDRESS                             = "0.0.0.0"
    SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE = "12"
  }
}

resource "aws_s3_bucket" "payloads" { bucket_prefix = format("%s-private-", var.name) }
resource "aws_s3_bucket_public_access_block" "payloads" {
  bucket                  = aws_s3_bucket.payloads.id
  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}
resource "aws_s3_bucket_ownership_controls" "payloads" {
  bucket = aws_s3_bucket.payloads.id
  rule { object_ownership = "BucketOwnerEnforced" }
}
resource "aws_kms_key" "payloads" {
  description         = "IntelliTransfer payload encryption"
  enable_key_rotation = true
}
resource "aws_s3_bucket_server_side_encryption_configuration" "payloads" {
  bucket = aws_s3_bucket.payloads.id
  rule {
    bucket_key_enabled = true
    apply_server_side_encryption_by_default {
      sse_algorithm     = "aws:kms"
      kms_master_key_id = aws_kms_key.payloads.arn
    }
  }
}
resource "aws_s3_bucket_policy" "payloads" {
  bucket = aws_s3_bucket.payloads.id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Sid       = "RequireTLS", Effect = "Deny", Principal = "*", Action = "s3:*"
      Resource  = [aws_s3_bucket.payloads.arn, format("%s/*", aws_s3_bucket.payloads.arn)]
      Condition = { Bool = { "aws:SecureTransport" = "false" } }
    }]
  })
}
resource "aws_s3_bucket_lifecycle_configuration" "orphan_expiration" {
  bucket = aws_s3_bucket.payloads.id
  rule {
    id     = "maximum-retention-safety-net"
    status = "Enabled"
    filter { prefix = "blobs/" }
    expiration { days = 3651 }
    abort_incomplete_multipart_upload { days_after_initiation = 1 }
  }
}

resource "aws_security_group" "ingress" {
  name_prefix = format("%s-alb-", var.name)
  vpc_id      = var.vpc_id
}
resource "aws_security_group" "tasks" {
  name_prefix = format("%s-tasks-", var.name)
  vpc_id      = var.vpc_id
}
resource "aws_vpc_security_group_ingress_rule" "https" {
  for_each          = toset(var.ingress_cidrs)
  security_group_id = aws_security_group.ingress.id
  cidr_ipv4         = each.value
  ip_protocol       = "tcp"
  from_port         = 443
  to_port           = 443
}
resource "aws_vpc_security_group_egress_rule" "load_balancer_to_service" {
  security_group_id            = aws_security_group.ingress.id
  referenced_security_group_id = aws_security_group.tasks.id
  ip_protocol                  = "tcp"
  from_port                    = local.app_port
  to_port                      = local.app_port
}
resource "aws_vpc_security_group_ingress_rule" "service_from_load_balancer" {
  security_group_id            = aws_security_group.tasks.id
  referenced_security_group_id = aws_security_group.ingress.id
  ip_protocol                  = "tcp"
  from_port                    = local.app_port
  to_port                      = local.app_port
}
resource "aws_vpc_security_group_egress_rule" "service_to_postgres" {
  security_group_id            = aws_security_group.tasks.id
  referenced_security_group_id = var.database_security_group
  ip_protocol                  = "tcp"
  from_port                    = local.db_port
  to_port                      = local.db_port
}
resource "aws_vpc_security_group_ingress_rule" "postgres_from_service" {
  security_group_id            = var.database_security_group
  referenced_security_group_id = aws_security_group.tasks.id
  ip_protocol                  = "tcp"
  from_port                    = local.db_port
  to_port                      = local.db_port
}
resource "aws_vpc_security_group_egress_rule" "service_to_https" {
  security_group_id = aws_security_group.tasks.id
  cidr_ipv4         = "0.0.0.0/0"
  ip_protocol       = "tcp"
  from_port         = 443
  to_port           = 443
}
resource "aws_vpc_security_group_egress_rule" "service_to_sftp" {
  for_each          = toset(var.sftp_egress_cidrs)
  security_group_id = aws_security_group.tasks.id
  cidr_ipv4         = each.value
  ip_protocol       = "tcp"
  from_port         = 22
  to_port           = 22
}

resource "aws_lb" "app" {
  name                       = var.name
  internal                   = var.internal_load_balancer
  load_balancer_type         = "application"
  security_groups            = [aws_security_group.ingress.id]
  subnets                    = var.load_balancer_subnets
  idle_timeout               = 180
  drop_invalid_header_fields = true
}
resource "aws_lb_target_group" "app" {
  name        = var.name
  port        = local.app_port
  protocol    = "HTTP"
  target_type = "ip"
  vpc_id      = var.vpc_id
  health_check {
    path    = "/actuator/health"
    matcher = "200"
  }
}
resource "aws_lb_listener" "https" {
  load_balancer_arn = aws_lb.app.arn
  port              = 443
  protocol          = "HTTPS"
  certificate_arn   = var.certificate_arn
  ssl_policy        = "ELBSecurityPolicy-TLS13-1-2-2021-06"
  default_action {
    type             = "forward"
    target_group_arn = aws_lb_target_group.app.arn
  }
}

data "aws_iam_policy_document" "assume_task" {
  statement {
    actions = ["sts:AssumeRole"]
    principals {
      type        = "Service"
      identifiers = ["ecs-tasks.amazonaws.com"]
    }
  }
}
resource "aws_iam_role" "execution" {
  name_prefix        = format("%s-execution-", var.name)
  assume_role_policy = data.aws_iam_policy_document.assume_task.json
}
resource "aws_iam_role_policy_attachment" "execution" {
  role       = aws_iam_role.execution.name
  policy_arn = format("%s:iam::aws:policy/service-role/AmazonECSTaskExecutionRolePolicy", local.base_arn)
}
resource "aws_iam_role_policy" "execution_secrets" {
  role = aws_iam_role.execution.id
  policy = jsonencode({
    Version   = "2012-10-17"
    Statement = [{ Effect = "Allow", Action = ["secretsmanager:GetSecretValue"], Resource = values(var.secrets) }]
  })
}
resource "aws_iam_role" "task" {
  name_prefix        = format("%s-task-", var.name)
  assume_role_policy = data.aws_iam_policy_document.assume_task.json
}
resource "aws_iam_role_policy" "app" {
  role = aws_iam_role.task.id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = concat(
      [
        { Effect = "Allow", Action = ["s3:GetObject", "s3:PutObject", "s3:DeleteObject"], Resource = format("%s/blobs/*", aws_s3_bucket.payloads.arn) },
        { Effect = "Allow", Action = ["kms:Decrypt", "kms:GenerateDataKey"], Resource = concat([aws_kms_key.payloads.arn], var.connector_kms_key_arns) },
        { Effect = "Allow", Action = ["secretsmanager:GetSecretValue"], Resource = local.secret_ns }
      ],
      length(var.connector_bucket_arns) == 0 ? [] : [
        { Effect = "Allow", Action = ["s3:ListBucket"], Resource = var.connector_bucket_arns },
        { Effect = "Allow", Action = ["s3:GetObject", "s3:PutObject"], Resource = [for bucket in var.connector_bucket_arns : format("%s/*", bucket)] }
      ]
    )
  })
}

resource "aws_cloudwatch_log_group" "app" {
  name              = format("/ecs/%s", var.name)
  retention_in_days = 30
}
resource "aws_ecs_cluster" "app" { name = var.name }
resource "aws_ecs_task_definition" "app" {
  family                   = var.name
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = "2048"
  memory                   = "4096"
  execution_role_arn       = aws_iam_role.execution.arn
  task_role_arn            = aws_iam_role.task.arn

  runtime_platform {
    cpu_architecture        = "X86_64"
    operating_system_family = "LINUX"
  }

  container_definitions = jsonencode([
    {
      name         = "app", image = var.app_image, essential = true, stopTimeout = 120
      portMappings = [{ containerPort = local.app_port, protocol = "tcp" }]
      dependsOn    = [{ containerName = "scanner", condition = "HEALTHY" }]
      environment  = [for name, value in local.app_environment : { name = name, value = value }]
      secrets      = [for name, arn in var.secrets : { name = name, valueFrom = arn }]
      logConfiguration = {
        logDriver = "awslogs"
        options = {
          awslogs-group         = aws_cloudwatch_log_group.app.name
          awslogs-region        = var.region
          awslogs-stream-prefix = "app"
        }
      }
    },
    {
      name        = "scanner", image = var.scanner_image, essential = true
      healthCheck = { command = ["CMD-SHELL", "clamdscan --ping 1 >/dev/null"], interval = 30, timeout = 10, retries = 4, startPeriod = 240 }
      logConfiguration = {
        logDriver = "awslogs"
        options = {
          awslogs-group         = aws_cloudwatch_log_group.app.name
          awslogs-region        = var.region
          awslogs-stream-prefix = "scanner"
        }
      }
    }
  ])
}
resource "aws_ecs_service" "app" {
  name                               = var.name
  cluster                            = aws_ecs_cluster.app.id
  task_definition                    = aws_ecs_task_definition.app.arn
  desired_count                      = 2
  launch_type                        = "FARGATE"
  health_check_grace_period_seconds  = 300
  deployment_minimum_healthy_percent = 100
  deployment_maximum_percent         = 200
  deployment_circuit_breaker {
    enable   = true
    rollback = true
  }
  network_configuration {
    subnets          = var.private_subnets
    security_groups  = [aws_security_group.tasks.id]
    assign_public_ip = false
  }
  load_balancer {
    target_group_arn = aws_lb_target_group.app.arn
    container_name   = "app"
    container_port   = local.app_port
  }
  depends_on = [aws_lb_listener.https]
  lifecycle { ignore_changes = [task_definition] }
}

output "load_balancer_dns" { value = aws_lb.app.dns_name }
output "payload_bucket" { value = aws_s3_bucket.payloads.bucket }
output "cluster" { value = aws_ecs_cluster.app.name }
output "service" { value = aws_ecs_service.app.name }
