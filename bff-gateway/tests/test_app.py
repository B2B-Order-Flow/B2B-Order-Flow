import json
from json import loads
from pathlib import Path
from urllib.parse import parse_qsl

import httpx
import pytest
import yaml
from httpx import ASGITransport

from app.config import Settings
from app.core_client import CoreClient
from app.main import app, get_core_client


def test_external_request_status_matches_core_contract():
    root = Path(__file__).parents[2]
    external = yaml.safe_load((root / "bff-gateway/openapi/external-api.yaml").read_text(encoding="utf-8"))
    core = yaml.safe_load((root / "core-service/src/main/resources/openapi/core-api.yaml").read_text(encoding="utf-8"))
    external_status = external["components"]["schemas"]["RequestStatus"]["enum"]
    core_status = core["components"]["schemas"]["RequestStatus"]["enum"]
    assert external_status == core_status

    archive = external["paths"]["/api/v1/archive/requests"]["get"]
    status = next(parameter for parameter in archive["parameters"] if parameter.get("name") == "status")
    assert status["style"] == "form"
    assert status["explode"] is True
    assert status["schema"]["type"] == "array"
    assert status["schema"]["items"]["$ref"] == "#/components/schemas/RequestStatus"


@pytest.fixture
def client():
    def handler(request: httpx.Request) -> httpx.Response:
        assert request.url.path == "/internal/v1/requests"
        assert request.headers["x-correlation-id"] == "client-correlation"
        assert request.headers["x-internal-token"] == "test-token"
        assert request.headers["x-active-role"] == "CLIENT_OWNER"
        assert request.headers["authorization"] == "Bearer test-jwt"
        assert request.headers["idempotency-key"] == "idem-1"
        assert loads(request.content) == {"companyId": "company-1"}
        return httpx.Response(201, json={"id": "request-1"})

    transport = httpx.MockTransport(handler)

    async def override() -> CoreClient:
        return CoreClient(Settings(core_url="http://core.test", internal_token="test-token"), transport=transport)

    app.dependency_overrides[get_core_client] = override
    yield ASGITransport(app=app)
    app.dependency_overrides.clear()


@pytest.mark.asyncio
async def test_create_request_proxies_headers_and_body(client):
    async with httpx.AsyncClient(transport=client, base_url="http://test") as api:
        response = await api.post(
            "/api/v1/requests",
            headers={
                "X-Correlation-Id": "client-correlation",
                "X-Active-Role": "CLIENT_OWNER",
                "Authorization": "Bearer test-jwt",
                "Idempotency-Key": "idem-1",
            },
            json={"companyId": "company-1"},
        )

    assert response.status_code == 201
    assert response.json() == {"id": "request-1"}
    assert response.headers["x-correlation-id"] == "client-correlation"


@pytest.mark.asyncio
async def test_empty_body_returns_problem(client):
    async with httpx.AsyncClient(transport=client, base_url="http://test") as api:
        response = await api.post("/api/v1/companies")

    assert response.status_code == 400
    assert response.headers["content-type"].startswith("application/problem+json")
    assert response.json()["code"] == "MALFORMED_REQUEST"
    assert response.headers["x-correlation-id"]


@pytest.mark.asyncio
async def test_malformed_json_returns_problem(client):
    async with httpx.AsyncClient(transport=client, base_url="http://test") as api:
        response = await api.post("/api/v1/companies", content=b"{broken")

    assert response.status_code == 400
    assert response.json()["code"] == "MALFORMED_REQUEST"


@pytest.mark.asyncio
async def test_core_5xx_becomes_internal_error():
    async def override() -> CoreClient:
        return CoreClient(
            Settings(core_url="http://core.test", internal_token="test-token"),
            transport=httpx.MockTransport(lambda _: httpx.Response(500, text="proxy error")),
        )

    app.dependency_overrides[get_core_client] = override
    try:
        transport = httpx.ASGITransport(app=app)
        async with httpx.AsyncClient(transport=transport, base_url="http://test") as api:
            response = await api.get("/api/v1/me", headers={"X-Correlation-Id": "error-correlation"})
    finally:
        app.dependency_overrides.clear()

    assert response.status_code == 500
    assert response.json()["code"] == "INTERNAL_ERROR"
    assert response.headers["x-correlation-id"] == "error-correlation"


@pytest.mark.asyncio
async def test_openapi_requires_bearer_header():
    transport = httpx.ASGITransport(app=app)
    async with httpx.AsyncClient(transport=transport, base_url="http://test") as api:
        unauthorized = await api.get("/api/v1/openapi.json")
        authorized = await api.get("/api/v1/openapi.json", headers={"Authorization": "Bearer test-jwt"})

    assert unauthorized.status_code == 401
    assert authorized.status_code == 200
    assert "/api/v1/requests" in authorized.json()["paths"]


@pytest.mark.asyncio
async def test_week_two_command_validation_returns_problem():
    async def override() -> CoreClient:
        return CoreClient(
            Settings(core_url="http://core.test", internal_token="test-token"),
            transport=httpx.MockTransport(lambda _: httpx.Response(200, json={"ok": True})),
        )

    app.dependency_overrides[get_core_client] = override
    try:
        transport = httpx.ASGITransport(app=app)
        async with httpx.AsyncClient(transport=transport, base_url="http://test") as api:
            response = await api.post("/api/v1/stages/stage-1/tech-result", json={"version": -1, "result": "UNKNOWN"})
    finally:
        app.dependency_overrides.clear()

    assert response.status_code == 422
    assert response.json()["code"] == "VALIDATION_FAILED"


@pytest.mark.asyncio
async def test_commercial_terms_accepts_camel_case_fields():
    captured = {}

    def handler(request: httpx.Request) -> httpx.Response:
        captured["path"] = request.url.path
        captured["body"] = request.content
        return httpx.Response(200, json={"version": 2})

    transport = httpx.MockTransport(handler)

    async def override() -> CoreClient:
        return CoreClient(Settings(core_url="http://core.test", internal_token="test-token"), transport=transport)

    app.dependency_overrides[get_core_client] = override
    try:
        api_transport = httpx.ASGITransport(app=app)
        async with httpx.AsyncClient(transport=api_transport, base_url="http://test") as api:
            response = await api.post(
                "/api/v1/requests/request-1/commercial-terms",
                json={"tariffType": "STANDARD", "contractType": "OFFER", "version": 1},
            )
    finally:
        app.dependency_overrides.clear()

    assert response.status_code == 200
    assert captured["path"] == "/internal/v1/requests/request-1/commercial-terms"
    assert b'"tariffType":"STANDARD"' in captured["body"]


@pytest.mark.asyncio
async def test_notifications_commands_forward_without_body():
    captured = []

    def handler(request: httpx.Request) -> httpx.Response:
        captured.append((request.url.path, request.content))
        return httpx.Response(204)

    async def override() -> CoreClient:
        return CoreClient(
            Settings(core_url="http://core.test", internal_token="test-token"),
            transport=httpx.MockTransport(handler),
        )

    app.dependency_overrides[get_core_client] = override
    try:
        transport = httpx.ASGITransport(app=app)
        async with httpx.AsyncClient(transport=transport, base_url="http://test") as api:
            read = await api.post("/api/v1/notifications/notification-1/read")
            read_all = await api.post("/api/v1/notifications/read-all")
    finally:
        app.dependency_overrides.clear()

    assert read.status_code == 204
    assert read_all.status_code == 204
    assert captured == [
        ("/internal/v1/notifications/notification-1/read", b""),
        ("/internal/v1/notifications/read-all", b""),
    ]


@pytest.mark.asyncio
async def test_extend_pause_validates_contract_body():
    captured = {}

    def handler(request: httpx.Request) -> httpx.Response:
        captured["body"] = request.content
        return httpx.Response(200, json={"ok": True})

    async def override() -> CoreClient:
        return CoreClient(
            Settings(core_url="http://core.test", internal_token="test-token"),
            transport=httpx.MockTransport(handler),
        )

    app.dependency_overrides[get_core_client] = override
    try:
        transport = httpx.ASGITransport(app=app)
        async with httpx.AsyncClient(transport=transport, base_url="http://test") as api:
            valid = await api.post(
                "/api/v1/stages/stage-1/sla/extend-pause",
                json={"comment": "need more time", "version": 1},
            )
            invalid = await api.post(
                "/api/v1/stages/stage-1/sla/extend-pause",
                json={"reasonCode": "OTHER", "comment": "need more time", "version": 1},
            )
    finally:
        app.dependency_overrides.clear()

    assert valid.status_code == 200
    assert b'"comment":"need more time"' in captured["body"]
    assert invalid.status_code == 422


@pytest.mark.asyncio
async def test_week_three_stage_decision_is_proxied():
    captured: dict[str, object] = {}

    def handler(request: httpx.Request) -> httpx.Response:
        captured["path"] = request.url.path
        captured["body"] = request.content
        return httpx.Response(200, json={"ok": True})

    async def override() -> CoreClient:
        return CoreClient(
            Settings(core_url="http://core.test", internal_token="test-token"),
            transport=httpx.MockTransport(handler),
        )

    app.dependency_overrides[get_core_client] = override
    try:
        transport = httpx.ASGITransport(app=app)
        async with httpx.AsyncClient(transport=transport, base_url="http://test") as api:
            response = await api.post(
                "/api/v1/stages/stage-1/decision",
                json={"decision": "APPROVE", "version": 1},
            )
    finally:
        app.dependency_overrides.clear()

    assert response.status_code == 200
    assert captured["path"] == "/internal/v1/stages/stage-1/decision"
    assert b'"decision":"APPROVE"' in captured["body"]


@pytest.mark.asyncio
async def test_week_three_patch_and_payloads_match_core_contract():
    captured: list[tuple[str, str, bytes]] = []

    def handler(request: httpx.Request) -> httpx.Response:
        captured.append((request.method, request.url.path, request.content))
        return httpx.Response(200, json={"ok": True})

    async def override() -> CoreClient:
        return CoreClient(
            Settings(core_url="http://core.test", internal_token="test-token"),
            transport=httpx.MockTransport(handler),
        )

    app.dependency_overrides[get_core_client] = override
    try:
        transport = httpx.ASGITransport(app=app)
        async with httpx.AsyncClient(transport=transport, base_url="http://test") as api:
            data = await api.patch(
                "/api/v1/requests/request-1/data",
                json={"discountPercent": None, "version": 2},
            )
            data_omitted = await api.patch(
                "/api/v1/requests/request-1/data",
                json={"contactName": "Updated", "version": 3},
            )
            problem = await api.post(
                "/api/v1/stages/stage-1/problem",
                json={"problem": "NO_ACCESS", "comment": "Access is unavailable", "version": 4},
            )
            claim = await api.post(
                "/api/v1/requests/request-1/defect-claim",
                json={"reason": "Service defect", "version": 5},
            )
    finally:
        app.dependency_overrides.clear()

    assert data.status_code == 200
    assert data_omitted.status_code == 200
    assert problem.status_code == 200
    assert claim.status_code == 200
    assert [method for method, _, _ in captured] == ["PATCH", "PATCH", "POST", "POST"]
    assert captured[0][1] == "/internal/v1/requests/request-1/data"
    assert json.loads(captured[0][2]) == {"discountPercent": None, "version": 2}
    assert json.loads(captured[1][2]) == {"contactName": "Updated", "version": 3}
    assert b'"discountPercent":null' in captured[0][2]
    assert b'"discountPercent"' not in captured[1][2]
    assert b'"problem":"NO_ACCESS"' in captured[2][2]
    assert b'"reason":"Service defect"' in captured[3][2]


@pytest.mark.asyncio
async def test_week_three_cancellation_costs_and_pdf_export_contract():
    captured: list[tuple[str, str, bytes]] = []

    def handler(request: httpx.Request) -> httpx.Response:
        captured.append((request.method, request.url.path, request.content))
        return httpx.Response(200, json={"ok": True})

    async def override() -> CoreClient:
        return CoreClient(
            Settings(core_url="http://core.test", internal_token="test-token"),
            transport=httpx.MockTransport(handler),
        )

    app.dependency_overrides[get_core_client] = override
    try:
        transport = httpx.ASGITransport(app=app)
        async with httpx.AsyncClient(transport=transport, base_url="http://test") as api:
            cancellation = await api.post(
                "/api/v1/requests/request-1/cancellation-requests",
                json={"reasonCode": "CLIENT_OTHER", "comment": "Changed plans", "version": 1},
            )
            costs = await api.post(
                "/api/v1/cancellation-requests/cancel-1/costs",
                json={
                    "amount": "45000.00",
                    "breakdown": [{"description": "Works", "amount": "45000.00"}],
                    "comment": "Calculation",
                    "version": 2,
                },
            )
            returned = await api.post(
                "/api/v1/cancellation-requests/cancel-1/confirm-costs",
                json={"confirmed": False, "comment": "Please recalculate", "version": 3},
            )
            export = await api.post(
                "/api/v1/exports/requests",
                json={"format": "PDF", "requestId": "00000000-0000-0000-0000-000000000001"},
            )
    finally:
        app.dependency_overrides.clear()

    assert cancellation.status_code == 200
    assert costs.status_code == 200
    assert returned.status_code == 200
    assert export.status_code == 200
    assert b'"comment":"Changed plans"' in captured[0][2]
    assert b'"breakdown":[{"description":"Works","amount":"45000.00"}]' in captured[1][2]
    assert b'"confirmed":false' in captured[2][2]
    assert b'"requestId":"00000000-0000-0000-0000-000000000001"' in captured[3][2]


@pytest.mark.asyncio
async def test_pdf_export_requires_request_id():
    async def override() -> CoreClient:
        return CoreClient(
            Settings(core_url="http://core.test", internal_token="test-token"),
            transport=httpx.MockTransport(lambda _: httpx.Response(200, json={"ok": True})),
        )

    app.dependency_overrides[get_core_client] = override
    try:
        transport = httpx.ASGITransport(app=app)
        async with httpx.AsyncClient(transport=transport, base_url="http://test") as api:
            response = await api.post("/api/v1/exports/requests", json={"format": "PDF"})
    finally:
        app.dependency_overrides.clear()

    assert response.status_code == 422


@pytest.mark.asyncio
async def test_csv_export_rejects_request_id():
    async def override() -> CoreClient:
        return CoreClient(
            Settings(core_url="http://core.test", internal_token="test-token"),
            transport=httpx.MockTransport(lambda _: httpx.Response(200, json={"ok": True})),
        )

    app.dependency_overrides[get_core_client] = override
    try:
        transport = httpx.ASGITransport(app=app)
        async with httpx.AsyncClient(transport=transport, base_url="http://test") as api:
            response = await api.post(
                "/api/v1/exports/requests",
                json={"format": "CSV", "requestId": "00000000-0000-0000-0000-000000000001"},
            )
    finally:
        app.dependency_overrides.clear()

    assert response.status_code == 422


@pytest.mark.asyncio
async def test_archive_repeated_filters_are_forwarded_to_core():
    captured: list[httpx.Request] = []

    def handler(request: httpx.Request) -> httpx.Response:
        captured.append(request)
        return httpx.Response(200, json={"content": []})

    async def override() -> CoreClient:
        return CoreClient(
            Settings(core_url="http://core.test", internal_token="test-token"),
            transport=httpx.MockTransport(handler),
        )

    app.dependency_overrides[get_core_client] = override
    try:
        transport = httpx.ASGITransport(app=app)
        async with httpx.AsyncClient(transport=transport, base_url="http://test") as api:
            response = await api.get("/api/v1/archive/requests?status=CLOSED&status=REJECTED&segment=SMB&segment=LARGE")
    finally:
        app.dependency_overrides.clear()

    assert response.status_code == 200
    assert len(captured) == 1
    assert captured[0].url.path == "/internal/v1/archive/requests"
    assert sorted(parse_qsl(captured[0].url.query.decode())) == sorted(
        [("status", "CLOSED"), ("status", "REJECTED"), ("segment", "SMB"), ("segment", "LARGE")]
    )


@pytest.mark.asyncio
async def test_export_status_rewrites_download_url_to_public_route():
    export_id = "00000000-0000-0000-0000-000000000111"
    token = "11111111-1111-1111-1111-111111111111"

    def handler(request: httpx.Request) -> httpx.Response:
        assert request.url.path == f"/internal/v1/exports/{export_id}"
        return httpx.Response(
            200,
            json={
                "id": export_id,
                "format": "CSV",
                "status": "READY",
                "downloadUrl": f"/internal/v1/exports/{export_id}/download?token={token}",
            },
        )

    async def override() -> CoreClient:
        return CoreClient(
            Settings(core_url="http://core.test", internal_token="test-token"),
            transport=httpx.MockTransport(handler),
        )

    app.dependency_overrides[get_core_client] = override
    try:
        transport = httpx.ASGITransport(app=app)
        async with httpx.AsyncClient(transport=transport, base_url="http://test") as api:
            response = await api.get(f"/api/v1/exports/{export_id}")
    finally:
        app.dependency_overrides.clear()

    assert response.status_code == 200
    assert response.json()["downloadUrl"] == f"/api/v1/exports/{export_id}/download?token={token}"


@pytest.mark.asyncio
@pytest.mark.parametrize(
    ("content_type", "filename", "body"),
    [
        ("text/csv; charset=UTF-8", "export.csv", "\ufeffnumber;status\nREQ-1;CLOSED\n".encode()),
        ("application/pdf", "export.pdf", b"%PDF-1.4\nfake-pdf"),
    ],
)
async def test_export_download_proxies_file_and_headers(content_type, filename, body):
    export_id = "00000000-0000-0000-0000-000000000222"
    token = "22222222-2222-2222-2222-222222222222"

    def handler(request: httpx.Request) -> httpx.Response:
        assert request.method == "GET"
        assert request.url.path == f"/internal/v1/exports/{export_id}/download"
        assert request.url.params["token"] == token
        assert request.headers["x-internal-token"] == "test-token"
        assert request.headers["authorization"] == "Bearer test-jwt"
        assert request.headers["x-active-role"] == "CLIENT_OWNER"
        return httpx.Response(
            200,
            content=body,
            headers={
                "content-type": content_type,
                "content-disposition": f'attachment; filename="{filename}"',
                "cache-control": "no-store",
            },
        )

    async def override() -> CoreClient:
        return CoreClient(
            Settings(core_url="http://core.test", internal_token="test-token"),
            transport=httpx.MockTransport(handler),
        )

    app.dependency_overrides[get_core_client] = override
    try:
        transport = httpx.ASGITransport(app=app)
        async with httpx.AsyncClient(transport=transport, base_url="http://test") as api:
            response = await api.get(
                f"/api/v1/exports/{export_id}/download?token={token}",
                headers={
                    "Authorization": "Bearer test-jwt",
                    "X-Active-Role": "CLIENT_OWNER",
                },
            )
    finally:
        app.dependency_overrides.clear()

    assert response.status_code == 200
    assert response.content == body
    assert response.headers["content-disposition"] == f'attachment; filename="{filename}"'
    assert response.headers["cache-control"] == "no-store"
    if filename.endswith(".csv"):
        assert response.headers["content-type"].startswith("text/csv")
    else:
        assert response.headers["content-type"].startswith("application/pdf")
