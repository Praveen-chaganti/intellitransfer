# AWS deployment

The Terraform module creates a Fargate service with an HTTPS load balancer, private KMS-encrypted payload storage, ClamAV, an execution role, a task role, and logs. It connects to an existing PostgreSQL database and enterprise OIDC tenant. The load balancer defaults to internal. Supply the approved ingress CIDRs, private Fargate subnets with AWS service egress, HTTPS certificate, and database security group. Create a DNS name matching the certificate and use it for the OIDC redirect.

## OIDC and workload identity

Set the tenant issuer, web client ID, and API audience. Register `https://<workspace>/login/oauth2/code/enterprise` as a redirect. The ID token for browser login and access token for automation must carry roles in the configured claim. The API checks issuer, signature, expiry, and audience on bearer tokens. Use immutable `sub` values for owner and intake assignments.

| Role | Access |
| --- | --- |
| `admin` | Register endpoints and participant identities, manage contracts, and provision references to private key material |
| `owner` | Manage their own registrations, approve their receiving routes, and test and rotate their keys |
| `operator` | View operations and recover failed routes |
| `viewer` | Read records linked to their subject |
| `partner` | Submit files and acknowledge tests for the participant bound to their subject |

Use short-lived tokens for machine clients and keep the task service's role separate from the release role. Browser sessions are stored in PostgreSQL across replicas. Send TLS traffic to the load balancer and keep the task port reachable only through the load balancer security group.

For partner email onboarding, route the partner-facing HTTPS origin to the bearer intake endpoints and keep the staff browser on the internal workspace origin. Set the approved origin and sender through `INTELLITRANSFER_PARTNER_API_ORIGIN` and `INTELLITRANSFER_SENDER_EMAIL_FROM`. Supply `SPRING_MAIL_HOST`, `SPRING_MAIL_PORT`, and any relay credentials in the task configuration, and allow egress to the approved SMTP relay. Bind the partner service identity and source contact email before using **Notify sender**.

## Database, storage, and credentials

Set a `jdbc:postgresql` URL with `sslmode=verify-full` and a trust store or CA accepted by the PostgreSQL driver. Supply the app user, password, and OIDC client secret as Secrets Manager ARNs in Terraform. Apply migrations using a separate database owner where available. Set `SPRING_FLYWAY_USER` and `SPRING_FLYWAY_PASSWORD` from separate secret ARNs and grant the app role DML on application and session tables. On `audit_event`, grant only SELECT and INSERT to the run-time role. Keep database backups and IAM administration separate from application access.

Use `aws:intellitransfer/<name>` references for connector and OpenPGP credentials. The task role reads only the configured prefix. For local testing, use `env:INTELLITRANSFER_SECRET_<NAME>`. Secrets hold JSON values.

| Usage | Secret fields |
| --- | --- |
| SFTP | `username`, `privateKey`, optional `passphrase` |
| HTTPS | Optional `bearer` token and optional base64 `pkcs12` client certificate with `passphrase` |
| OpenPGP decryption or signing | `armor` for the private key and optional `passphrase` |

Register matching armored public certificates in the UI, and verify fingerprints separately with the relevant file owner. A new key starts as a candidate and can be used in an isolated test. Successful cryptographic evidence and, for outbound keys, recipient acknowledgment allow the owner to activate it. The previous version then enters retiring state so a published contract can continue during the overlap. Activate a new contract version referencing the replacement, then revoke the retired key when the owner is ready. Expired and revoked keys stop affected routes. The application alerts owners before the expiry date. Private keys stay in the secret store.

Keep S3 connector buckets restricted to the partner for whom they were registered. Supply their ARNs and any required KMS key ARNs. Configure destination bucket encryption separately. HTTPS and SFTP destination hosts must be in `connector_hosts`. SFTP also needs outbound CIDRs and the registered host fingerprint. Test namespaces must be distinct from production and must be writable by the connector identity. The Terraform egress policy allows standard final ports 443 and 22. Adjust network egress when a partner uses an approved alternate port. Configure an optional model key by adding `INTELLITRANSFER_AI_KEY` to the Secrets Manager mapping.

## Provision and release

```sh
terraform -chdir=infra/aws init
terraform -chdir=infra/aws validate
terraform -chdir=infra/aws plan -var-file=environment.tfvars
```

Use a remote encrypted backend with state locking for shared deployments. Start with a tagged image or digest in `app_image` and a scanner image with current signatures. Apply a reviewed plan through your infrastructure workflow. The ECS service supports two replicas and rolls back failed healthy deployments. After infrastructure is available, configure the repository's `production` environment and release role with `AWS_RELEASE_ROLE`, `AWS_REGION`, `ECR_REPOSITORY`, `ECS_CLUSTER`, and `ECS_SERVICE`. The manual release workflow builds and pushes the selected revision and rolls out its image digest.

Before enabling partner traffic, validate real OIDC scopes, certificate and database trust, Secrets Manager permissions, receiving namespace isolation, authorized partner endpoints, acknowledgment, logging and alert ownership. Repeat the synthetic test for each published contract and each replacement key.
