"""Synthetic acceptance checks against a running local IntelliTransfer instance."""
import hashlib
import http.cookiejar
import json
import os
import secrets
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from datetime import datetime, timezone

ROOT = os.getenv("QA_BASE_URL", "http://127.0.0.1:8080")
PASSWORD = os.getenv("INTELLITRANSFER_LOCAL_PASSWORD", "isolated-admin-test-key")
HTTP = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))
SUFFIX = secrets.token_hex(4)
CSRF = None


def request(path, body=None, status=200, raw=None, headers=None):
    header = dict(headers or {})
    if body is not None:
        raw = json.dumps(body).encode()
        header["Content-Type"] = "application/json"
    if raw is not None and CSRF:
        header["X-CSRF-TOKEN"] = CSRF
    try:
        with HTTP.open(urllib.request.Request(ROOT + path, data=raw, headers=header), timeout=30) as response:
            actual, payload = response.status, response.read()
    except urllib.error.HTTPError as error:
        actual, payload = error.code, error.read()
    assert actual == status, (path, status, actual, payload[:600])
    return json.loads(payload) if payload else None


def api(path, body=None, status=200, **options):
    return request("/api/" + path, body, status, **options)


def login():
    global CSRF
    anonymous = api("session")
    assert anonymous["subject"] is None
    api("drafts", status=401)
    api("participants", {"name": "Unauthenticated"}, status=403)
    body = urllib.parse.urlencode({
        "username": "admin", "password": PASSWORD, "_csrf": anonymous["csrfToken"],
    }).encode()
    try:
        HTTP.open(urllib.request.Request(ROOT + "/login", data=body), timeout=10).close()
    except urllib.error.HTTPError as error:
        if error.code != 404:
            raise
    identity = api("session")
    assert identity["subject"] == "admin", identity
    CSRF = identity["csrfToken"]


def wait_for(need, timeout=30):
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        result = need()
        if result:
            return result
        time.sleep(0.4)
    raise AssertionError("Timed out waiting for delivery.")


def get_run(run_id, test):
    return next((run for run in api("transfers?test=" + str(test).lower()) if run["id"] == run_id), None)


def delivered(run_id, test):
    run = get_run(run_id, test)
    if run and run["deliveries"] and all(item["state"] == "DELIVERED" for item in run["deliveries"]):
        return run
    return None


def check_schema_studio():
    template = api("schemas/templates/nacha-ppd-ccd")
    assert len(template["layouts"]) == 7
    assert all(layout["recordLength"] == 94 for layout in template["layouts"])
    assert template["sourceReference"].startswith("https://achdevguide.nacha.org/")

    definition = {
        "name": "Custom vendor schema " + SUFFIX,
        "format": "Vendor settlement v3",
        "description": "Reference metadata",
        "sourceReference": "Synthetic vendor specification",
        "layouts": [
            {"name": "Detail", "description": "One record per customer", "fields": [
                {"name": "customer.id", "type": "STRING", "description": "Customer identifier",
                 "required": "REQUIRED", "pii": "YES", "pci": "NO", "valueFormat": "Preserve leading zeros"},
                {"name": "card_number", "type": "STRING", "description": "Card number when applicable",
                 "required": "CONDITIONAL", "pii": "REVIEW", "pci": "YES"},
            ]}
        ],
    }
    initial = api("schemas", definition)
    assert initial["version"] == 1
    assert initial["definition"]["layouts"][0]["fields"][1]["pci"] == "YES"
    path = "schemas/" + initial["id"] + "/versions"
    definition["layouts"][0]["fields"][1]["required"] = "OPTIONAL"
    revised = api(path, {"baseVersion": 1, "definition": definition})
    assert revised["version"] == 2
    api(path, {"baseVersion": 1, "definition": definition}, status=409)
    assert [item["version"] for item in api(path)] == [2, 1]
    assert api(path + "/1/export")["definition"]["layouts"][0]["fields"][1]["required"] == "CONDITIONAL"
    assert api(path + "/2/export")["definition"]["layouts"][0]["fields"][1]["required"] == "OPTIONAL"
    assert any(item["id"] == initial["id"] and item["version"] == 2 for item in api("schemas"))

    fields = definition["layouts"][0]["fields"]
    fields[0].update(start=1, end=8)
    fields[1].update(start=6, end=12)
    api("schemas", definition, status=400)


def main():
    login()
    check_schema_studio()
    source = api("participants", {"name": "QA producer " + SUFFIX, "owner": "QA", "type": "Internal"})
    team = api("participants", {"name": "QA destination " + SUFFIX, "owner": "QA", "type": "Internal"})
    endpoints = []
    for suffix in ("ops", "audit"):
        base = "local://" + SUFFIX + "-" + suffix
        endpoints.append(api("endpoints", {
            "name": suffix, "participantId": team["id"], "protocol": "LOCAL",
            "address": base + "/live", "testAddress": base + "/test",
        }))
    s3_bucket = os.getenv("QA_S3_BUCKET")
    if s3_bucket:
        base = "s3://" + s3_bucket + "/" + SUFFIX
        endpoints.append(api("endpoints", {"name": "s3", "participantId": team["id"], "protocol": "S3",
                                          "address": base + "/live", "testAddress": base + "/test"}))
    api("endpoints", {"name": "Overlap", "participantId": team["id"], "protocol": "LOCAL",
                      "address": "local://overlap/live", "testAddress": "local://overlap/live/test"}, status=400)

    for sample, override, widths, expected in (
        ("id,amount\n01,10.20\n", None, None, "CSV"),
        ('[{"id":"q","amount":10.2}]', None, None, "JSON"),
        ("<batch><row><id>01</id></row></batch>", None, None, "XML"),
        ("001AB\n", "FIXED", [3, 2], "FIXED"),
    ):
        suggestion = api("schema/infer", {"sample": sample, "format": override, "widths": widths})["schema"]
        assert suggestion["format"] == expected
    api("schema/infer", {"sample": "<!DOCTYPE r [<!ENTITY q SYSTEM 'file:///dev/null'>]><r><a>&q;</a></r>"}, status=400)

    payload = b"id,amount\nref-1,10.50\n"
    schema = api("schema/infer", {"sample": payload.decode()})["schema"]
    draft = api("drafts", {
        "name": "QA file " + SUFFIX, "participantId": source["id"], "destinations": ["Ops", "Audit"],
        "fields": ["id", "amount"], "candidateSchema": schema,
    })
    assert draft["candidateSchema"] == schema and draft["version"] == 1
    assert draft["destinationEndpointIds"] == []
    selected = list(reversed(endpoints))
    input_data = {
        "name": "Selectable endpoints " + SUFFIX, "participantId": source["id"], "fields": ["id", "amount"],
        "destinationEndpointIds": [endpoint["id"] for endpoint in selected], "candidateSchema": schema,
    }
    selected_draft = api("drafts", input_data)
    assert selected_draft["destinations"] == [endpoint["name"] for endpoint in selected]
    assert selected_draft["destinationEndpointIds"] == input_data["destinationEndpointIds"]
    api("drafts", {**input_data, "destinationEndpointIds": [str(uuid.uuid4())]}, status=400)
    api("drafts", {**input_data, "destinationEndpointIds": [selected[0]["id"]] * 2}, status=400)
    selected_path = "drafts/" + selected_draft["id"] + "/versions"
    changed = api(selected_path, {**input_data, "baseVersion": 1,
                                  "destinationEndpointIds": [selected[0]["id"]]})
    assert changed["destinationEndpointIds"] == [selected[0]["id"]]
    assert api(selected_path)[1]["destinationEndpointIds"] == input_data["destinationEndpointIds"]
    partner = api("participants", {"name": "QA external recipient " + SUFFIX, "owner": "QA", "type": "External"})
    external = api("endpoints", {
        "name": "Partner inbox", "participantId": partner["id"], "protocol": "S3",
        "address": "s3://qa-external-" + SUFFIX + "/live", "testAddress": "s3://qa-external-" + SUFFIX + "/test",
    })
    assert external["type"] == "External"
    inbound_input = {**input_data, "name": "Inbound " + SUFFIX, "direction": "INBOUND",
                     "participantId": partner["id"], "destinationEndpointIds": [endpoints[0]["id"]]}
    outbound_input = {**input_data, "name": "Outbound " + SUFFIX, "direction": "OUTBOUND",
                      "destinationEndpointIds": [external["id"]]}
    inbound = api("drafts", inbound_input)
    outbound = api("drafts", outbound_input)
    assert inbound["direction"] == "INBOUND" and inbound["participantId"] == partner["id"]
    assert outbound["direction"] == "OUTBOUND" and outbound["destinationEndpointIds"] == [external["id"]]
    wrong_source = api("drafts", {**inbound_input, "participantId": source["id"]}, status=400)
    assert "From partner" in wrong_source["detail"]
    wrong_target = api("drafts", {**outbound_input, "destinationEndpointIds": [endpoints[0]["id"]]}, status=400)
    assert "To partner" in wrong_target["detail"]
    revision_path = f'drafts/{outbound["id"]}/versions'
    api(revision_path, {**outbound_input, "baseVersion": 1, "destinationEndpointIds": [endpoints[0]["id"]]}, status=400)
    revised = api(revision_path, {**outbound_input, "baseVersion": 1})
    assert revised["direction"] == "OUTBOUND" and revised["version"] == 2
    wrong_route = api(revision_path + "/2/contract", {
        "schema": schema, "businessPurpose": "Check outbound restrictions", "retentionDays": 2,
        "routes": [{"endpointId": endpoints[0]["id"]}],
    }, status=400)
    assert "To partner" in wrong_route["detail"]
    mixed_ids = [selected[0]["id"], external["id"]]
    mixed = api("drafts", {**input_data, "name": "Mixed internal and external " + SUFFIX,
                          "destinationEndpointIds": mixed_ids})
    assert mixed["destinationEndpointIds"] == mixed_ids
    missing_key = api("drafts/" + mixed["id"] + "/versions/1/contract", {
        "schema": schema, "businessPurpose": "Synthetic route checks", "retentionDays": 2,
        "routes": [{"endpointId": endpoint_id} for endpoint_id in mixed_ids],
    }, status=400)
    assert "external destination requires" in missing_key["detail"]
    versions_path = "drafts/" + draft["id"] + "/versions"
    path = versions_path + "/1/"
    pattern = "ACH-{date}-{basename}-{id}.ach"
    setup = {"schema": schema, "businessPurpose": "Synthetic verification", "retentionDays": 2,
             "denySensitive": True, "routes": [{"endpointId": endpoints[0]["id"], "filenamePattern": pattern},
                                             *[{"endpointId": endpoint["id"]} for endpoint in endpoints[1:]]]}
    api(path + "contract", {**setup, "routes": [{"endpointId": endpoints[0]["id"], "filenamePattern": "../{filename}"}]}, 400)
    saved = api(path + "contract", setup)
    assert next(route for route in saved["routes"] if route["endpointId"] == endpoints[0]["id"])["filenamePattern"] == pattern
    assert endpoints[0]["address"].endswith("/live") and endpoints[0]["testAddress"].endswith("/test")
    assert set(api(versions_path)[0]["destinationEndpointIds"]) == {endpoint["id"] for endpoint in endpoints}
    api(path + "contract", setup, 409)
    api(path + "publish", {}, 409)
    result = api(path + "test", {})
    test = wait_for(lambda: delivered(result["id"], True))
    assert len(test["deliveries"]) == len(endpoints)
    custom = next(delivery for delivery in test["deliveries"] if delivery["endpointName"] == endpoints[0]["name"])
    day = datetime.fromisoformat(test["createdAt"]).astimezone(timezone.utc).strftime("%Y%m%d")
    assert custom["objectName"] == f'ACH-{day}-synthetic-{custom["id"]}.ach'
    receipt = next(item for item in api("test-receipts") if item["id"] == custom["id"])
    assert receipt["objectName"] == custom["objectName"]
    api("delivery/" + test["deliveries"][0]["id"] + "/acknowledge", {"sha256": "0" * 64}, 400)
    api("delivery/" + test["deliveries"][0]["id"] + "/acknowledge", {"sha256": test["sha256"]})
    api(path + "publish", {})

    work = "ingest/" + draft["id"]
    headers = {"Content-Type": "application/octet-stream", "X-Filename": "transactions.csv", "Idempotency-Key": SUFFIX}
    result = api(work, raw=payload, headers=headers)
    assert result == api(work, raw=payload, headers=headers)
    api(work, raw=b"id,amount\nref-2,11.00\n", headers=headers, status=409)
    live = wait_for(lambda: delivered(result["id"], False))
    assert len(live["deliveries"]) == len(endpoints) and live["sha256"] == hashlib.sha256(payload).hexdigest()
    day = datetime.fromisoformat(live["createdAt"]).astimezone(timezone.utc).strftime("%Y%m%d")
    for delivery in live["deliveries"]:
        expected = (f'ACH-{day}-transactions-{delivery["id"]}.ach' if delivery["endpointName"] == endpoints[0]["name"]
                    else f'{delivery["id"]}-transactions.csv')
        assert delivery["objectName"] == expected

    headers["Idempotency-Key"] += "-bad"
    bad = api(work, raw=b"id,amount\nref-1,invalid\n", headers=headers)
    assert bad["state"] == "QUARANTINED"
    assert not get_run(bad["id"], False)["deliveries"]
    assert any("quarantined" in alert["message"].lower() for alert in api("notifications"))
    assert any(entry["action"] == "CONTRACT_PUBLISHED" for entry in api("audit"))
    if os.getenv("QA_SCAN"):
        assert api("settings")["malwareScanning"]
        signature = b"X5O!P%@AP[4\\PZX54(P^)7CC)7}$EICAR-STANDARD-ANTIVIRUS-TEST-FILE!$H+H*"
        sample = api(work, raw=signature, headers={**headers, "Idempotency-Key": SUFFIX + "-scanner"})
        assert get_run(sample["id"], False)["issue"] == "Malware was detected."
    api("drafts/" + draft["id"] + "/pause", {})
    api(work, raw=payload, headers=headers, status=409)
    api(path + "resume", {})
    assert api(work, raw=payload, headers={**headers, "Idempotency-Key": SUFFIX}) == result
    print("Passed schema authoring, ACH template, revisions, export, login, schema inference, file delivery, quarantine, and recovery controls.")
    if s3_bucket:
        print("Passed S3 delivery using isolated live and test prefixes.")
    if os.getenv("QA_SCAN"):
        print("Passed ClamAV detection and quarantine of the harmless standard test signature.")


if __name__ == "__main__":
    main()
