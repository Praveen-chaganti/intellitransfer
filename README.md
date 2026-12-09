# IntelliTransfer AI

IntelliTransfer validates files against an approved contract and follows each delivery to its registered destination. A contract ties one source participant to one or more receiving teams. Partners and internal applications use the same onboarding and operations workflow.

## Run locally

Create two unique local passwords and start the Docker Compose stack.

```sh
export INTELLITRANSFER_DB_PASSWORD='replace-with-a-local-database-password'
export INTELLITRANSFER_LOCAL_PASSWORD='replace-with-a-local-admin-password'
docker compose up --build --wait
```

Open [IntelliTransfer](http://127.0.0.1:8080) and sign in as `admin`. Compose binds the app to loopback and persists records and payloads in project volumes. For local ClamAV, set `INTELLITRANSFER_CLAMAV_HOST=scanner` and run `docker compose --profile scan up --build --wait`. Wait for ClamAV to become healthy before submitting files. Use synthetic data in local mode.

For development, run PostgreSQL and create the `intellitransfer` role and database. From the backend directory, run Java 21 and Maven. The default database is `jdbc:postgresql://127.0.0.1:5432/intellitransfer`.

```sh
export JAVA_HOME="$(/usr/libexec/java_home -v 21)"   # macOS
export INTELLITRANSFER_LOCAL=true
export INTELLITRANSFER_SECURE_COOKIE=false
export INTELLITRANSFER_DB_PASSWORD='your-local-database-password'
export INTELLITRANSFER_LOCAL_PASSWORD='your-local-admin-password'
MAVEN_SKIP_RC=true mvn spring-boot:run
```

In a second terminal, run `npm ci` and `npm run dev` in the frontend directory. Open [the development workspace](http://127.0.0.1:5173). Flyway upgrades existing PostgreSQL data. An admin can assign an OIDC subject to participants created by the starter using `POST /api/participants/{id}/ownership` with `ownerSubject`, `intakeSubject`, and optional `contactEmail`.

## Create file schemas

Open **Schema Studio** to define a schema independently of a transfer registration. Set the file format, add one or more record layouts, and describe fields with their types, required status, and separate PII and PCI flags. Fixed-width definitions can include 1-based field positions. Use **Unknown** and **Review** when the reference leaves a field's metadata open.

You can start manually or load the **Nacha ACH template** for forward PPD and CCD batches. Compare it with the partner bank's implementation guide before approving it for your use. [Nacha ACH File Details](https://achdevguide.nacha.org/index.php/ach-file-details)

If a model is configured, you can generate a proposal from a sanitized text specification or synthetic sample. Review it before saving. Schema Studio stores the definition and its source reference, while the supplied sample text is used for generation. Each save creates a new version that you can view and export as JSON.

## Onboard and test

1. In **File setup → Connections → Participants**, register the partner or application and its file owner. An admin binds the partner or workload's OIDC subject if it will push files or acknowledge receipt.
2. In **Connections → Endpoints**, register each team's production and isolated test addresses. Local endpoints use names like `local://ledger/live` and `local://ledger/test`. In production, register HTTPS, SFTP, or S3 endpoints. Configure connector trust and credential references as described in the [deployment guide](infra/aws/README.md).
3. In **File setup → Files → New file**, choose **Inbound** for an external source and internal destination, or **Outbound** for an internal source and external destination. Choose the **From** and **To** partners and the destination endpoint. Add destinations as needed for the selected direction. Provide a sanitized CSV, JSON, XML or fixed-width sample. Give the widths for fixed-width files. JSON and XML support flat records with scalar fields. The sample is processed in memory. The optional Spring AI classifier receives field names and inferred types when selected. The parser keeps working if AI is unavailable.
4. In **Files**, open **Transfer setup**. **Inbound** shows the HTTPS push URL and, when selected, the source endpoint, exact remote filename and pull schedule. **Outbound** shows each destination's production and test addresses and its filename pattern. Review the schema, business purpose and retention period. External sources and destinations require OpenPGP. Each receiving owner approves their route when required. Save a new version to change a contract.
5. Run an isolated test. The platform generates synthetic data and sends it to the test addresses. For encrypted intake, issue a challenge. The source encrypts it with the published enterprise certificate, signs it if configured, then submits it through **Tests & approvals** using the challenge ID. Receiving partners confirm the SHA-256 digest of the decrypted synthetic file. The platform checks the recorded test and any required key activation before it accepts live files.
6. Activate the approved version, then submit a file in **Transfers**, use **Pull now**, or push through the HTTPS API. Pausing stops new intake. Queued deliveries continue under the version that accepted the file. A newer draft leaves the active contract in service until activation.

Set a different filename pattern for each destination. For example, `ACH_{date}_{id}.ach` uses the UTC intake date and the delivery ID. The supported tokens are `{filename}` for the original name, `{basename}` for the name before its final extension, `{date}` for the UTC date, `{timestamp}` for the UTC timestamp, and `{id}` for the delivery UUID. Leave the field blank for `{id}-{filename}`. Encryption appends `.pgp`. The platform stores the rendered name with the delivery so retries, reconciliation, and receipts use the same name. Use a unique name when a destination retains earlier files.

Once a contract is active, open **Files → Sender instructions → Notify sender**. IntelliTransfer emails the source participant's contact the approved HTTPS intake URL, bearer-token requirements, upload headers, and the public OpenPGP certificate when encryption is required. Partner service accounts use the bearer-token APIs. The browser workspace uses staff roles.

Set `INTELLITRANSFER_PARTNER_API_ORIGIN` to the partner-facing HTTPS origin, `INTELLITRANSFER_SENDER_EMAIL_FROM` to the relay-approved sender, and configure `SPRING_MAIL_HOST` and `SPRING_MAIL_PORT`. Supply relay credentials through the deployment secret store if required. SMTP uses STARTTLS by default. Local mode sends to `INTELLITRANSFER_SENDER_EMAIL_TEST_RECIPIENT` instead of the participant's contact.

## API and operations

Machine clients use an OIDC bearer token with the appropriate role and a bound participant subject. For HTTPS pushes, use `POST /api/ingest/{registrationId}` with a raw `application/octet-stream` body and an `X-Filename` header. Use an `Idempotency-Key` for retries. Reusing a key with different contents returns HTTP 409. An accepted response identifies the run, and **Transfers** shows each destination's status. Partners who have only the intake role receive a run ID and intake result.

The transfer worker checks malware and the approved schema, applies the contract's external data policy, stores one validated canonical file, and queues a delivery per destination. An invalid file is quarantined without being sent. Retries use a stable object name and checksum. If a receiver may have accepted a file without confirming it, use **Reconcile**. Failed routes can be replayed independently while the payload is retained. Remote systems must honor conditional writes or idempotency for safe replay. Expiry removes managed payloads and keeps the audit metadata. Notification and audit pages show delivery failures, missing scheduled pulls, quarantines, approvals, and key expiry.

The HTTPS delivery protocol uses `PUT {base}/{objectName}` with `If-None-Match: *`, `Idempotency-Key`, and `X-Content-SHA256`. A successful receipt echoes the digest. `HEAD` must return the stored digest or 404 for a missing object. HTTPS pulls retrieve `GET {base}/{filename}`. SFTP uses a pinned host key and same-directory rename. S3 uses conditional puts and AWS workload credentials. The local connector maps `local://team/path` to `{storage-root}/endpoints/team/path`.

## Verify and deploy

Run `mvn -f backend/pom.xml verify`, `npm --prefix frontend run build`, and `python3 qa/smoke.py` against the running local stack. The smoke test writes synthetic records and defaults to port 8080. Set `QA_BASE_URL` and `INTELLITRANSFER_LOCAL_PASSWORD` for a different local test instance.

The [AWS deployment guide](infra/aws/README.md) covers the production OIDC, PostgreSQL, encrypted storage, ClamAV, and ECS settings. The GitHub workflows verify builds and provide a manual, environment-gated ECS release.
