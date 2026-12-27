import json
from pathlib import Path

import httpx
import pytest
import yaml

from app.config import Settings
from app.core_client import CoreClient
from app.main import app, get_core_client

REQUEST_ID = "11111111-1111-4111-8111-111111111111"
INVITATION_ID = "22222222-2222-4222-8222-222222222222"
REQUEST_INVITATIONS = f"/api/v1/requests/{REQUEST_ID}/invitations"
INVITATION = f"/api/v1/invitations/{INVITATION_ID}"


@pytest.fixture
def mock_core(monkeypatch):
    def install(handler):
        async def override():
            return CoreClient(
                Settings(core_url="http://core.test", internal_token="test-token"),
                transport=httpx.MockTransport(handler),
            )

        monkeypatch.setitem(app.dependency_overrides, get_core_client, override)

    return install


@pytest.mark.asyncio
@pytest.mark.parametrize(
    ("method", "path", "role", "body", "status", "state"),
    [
        ("GET", REQUEST_INVITATIONS, "CLIENT_OWNER", None, 200, "PENDING"),
        ("POST", REQUEST_INVITATIONS, "CLIENT_REQUESTER", {"login": " Demo.Observer "}, 201, "PENDING"),
        ("GET", INVITATION, None, None, 200, "PENDING"),
        ("POST", f"{INVITATION}/accept", None, None, 200, "ACCEPTED"),
        ("POST", f"{INVITATION}/reject", None, None, 200, "REJECTED"),
        ("POST", f"{INVITATION}/revoke", "CLIENT_OWNER", None, 200, "REVOKED"),
    ],
)
async def test_invitation_operations_proxy_path_body_and_user_context(
    mock_core, method, path, role, body, status, state
):
    headers = {"Authorization": "Bearer user-jwt", "X-Correlation-Id": "invite-trace"}
    if role:
        headers["X-Active-Role"] = role
    invitation = {"id": INVITATION_ID, "requestId": REQUEST_ID, "state": state, "accessRole": "VIEWER"}
    payload = {"content": [invitation]} if method == "GET" and path == REQUEST_INVITATIONS else invitation

    def handler(request):
        assert request.method == method
        assert request.url.path == path.replace("/api/v1", "/internal/v1", 1)
        assert request.headers["Authorization"] == headers["Authorization"]
        assert request.headers["X-Correlation-Id"] == headers["X-Correlation-Id"]
        assert request.headers["X-Internal-Token"] == "test-token"
        assert request.headers.get("X-Active-Role") == role
        if body is None:
            assert not request.content
        else:
            assert json.loads(request.content) == body
        location = {"Location": f"/internal/v1/invitations/{INVITATION_ID}"} if status == 201 else {}
        return httpx.Response(status, json=payload, headers=location)

    mock_core(handler)
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://test") as api:
        response = await api.request(method, path, headers=headers, json=body)
    assert response.status_code == status
    assert response.json() == payload
    assert response.headers["X-Correlation-Id"] == "invite-trace"
    if status == 201:
        assert response.headers["Location"] == INVITATION


@pytest.mark.asyncio
@pytest.mark.parametrize(
    ("method", "path", "body", "status", "code", "violations"),
    [
        ("GET", INVITATION, None, 401, "UNAUTHORIZED", []),
        ("POST", f"{INVITATION}/revoke", None, 403, "ACCESS_DENIED", []),
        ("GET", INVITATION, None, 404, "NOT_FOUND", []),
        ("POST", REQUEST_INVITATIONS, {"login": "observer"}, 409, "INVITATION_ALREADY_EXISTS", []),
        ("POST", f"{INVITATION}/accept", None, 409, "INVITATION_NOT_PENDING", []),
        ("POST", f"{INVITATION}/revoke", None, 409, "INVITATION_NOT_ACTIVE", []),
        (
            "POST",
            REQUEST_INVITATIONS,
            {"login": "unknown"},
            422,
            "USER_NOT_FOUND",
            [{"field": "login", "code": "NOT_FOUND", "message": "Пользователь не найден"}],
        ),
    ],
)
async def test_invitation_operations_preserve_core_errors(mock_core, method, path, body, status, code, violations):
    problem = {
        "status": status,
        "code": code,
        "correlationId": "invite-trace",
        "retryable": False,
        "violations": violations,
    }

    def handler(_):
        return httpx.Response(status, json=problem, headers={"Content-Type": "application/problem+json"})

    mock_core(handler)
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://test") as api:
        response = await api.request(method, path, json=body)
    assert response.status_code == status
    assert response.headers["Content-Type"] == "application/problem+json"
    assert response.json() == problem


@pytest.mark.asyncio
@pytest.mark.parametrize("path", ["/api/v1/requests/invalid/invitations", "/api/v1/invitations/invalid"])
async def test_invitation_routes_reject_invalid_uuids_without_calling_core(mock_core, path):
    def handler(_):
        pytest.fail("Запрос с неверным идентификатором ушёл в ядро")

    mock_core(handler)
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://test") as api:
        response = await api.get(path)
    assert response.status_code == 400
    assert response.json()["code"] == "MALFORMED_REQUEST"


@pytest.mark.asyncio
async def test_observer_reads_follow_core_invitation_state_without_active_role(mock_core):
    headers = {"Authorization": "Bearer observer-jwt"}
    state = "PENDING"
    reads = [f"/api/v1/requests/{REQUEST_ID}{suffix}" for suffix in ("", "/route", "/history")]
    internal_reads = {path.replace("/api/v1", "/internal/v1", 1) for path in reads}

    def handler(request):
        nonlocal state
        path = request.url.path
        assert request.headers.get("X-Active-Role") is None
        if path == "/internal/v1/notifications":
            assert request.headers["Authorization"] == headers["Authorization"]
            return httpx.Response(
                200,
                json={
                    "content": [{"eventType": "REQUEST_INVITED", "payload": {"invitationId": INVITATION_ID}}],
                },
            )
        if path.endswith("/accept"):
            assert request.headers["Authorization"] == headers["Authorization"]
            state = "ACCEPTED"
        elif path.endswith("/revoke"):
            assert request.headers["Authorization"] == "Bearer owner-jwt"
            state = "REVOKED"
        else:
            assert path in internal_reads
            assert request.headers["Authorization"] == headers["Authorization"]
            if state != "ACCEPTED":
                return httpx.Response(
                    404, json={"code": "NOT_FOUND"}, headers={"Content-Type": "application/problem+json"}
                )
            return httpx.Response(200, json={"requestId": REQUEST_ID})
        return httpx.Response(200, json={"id": INVITATION_ID, "state": state})

    mock_core(handler)
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://test") as api:
        notifications = await api.get("/api/v1/notifications?unread=true", headers=headers)
        assert notifications.json()["content"][0]["payload"]["invitationId"] == INVITATION_ID
        for path in reads:
            assert (await api.get(path, headers=headers)).status_code == 404
        accepted = await api.post(f"{INVITATION}/accept", headers=headers)
        assert accepted.json()["state"] == "ACCEPTED"
        for path in reads:
            assert (await api.get(path, headers=headers)).json() == {"requestId": REQUEST_ID}
        revoked = await api.post(f"{INVITATION}/revoke", headers={"Authorization": "Bearer owner-jwt"})
        assert revoked.json()["state"] == "REVOKED"
        for path in reads:
            assert (await api.get(path, headers=headers)).status_code == 404


def test_invitation_public_schemas_match_core_and_expose_invitation_notification():
    root = Path(__file__).parents[2]
    external = yaml.safe_load((root / "bff-gateway/openapi/external-api.yaml").read_text(encoding="utf-8"))
    core = yaml.safe_load((root / "core-service/src/main/resources/openapi/core-api.yaml").read_text(encoding="utf-8"))
    external_schemas = external["components"]["schemas"]
    core_schemas = core["components"]["schemas"]
    for name in (
        "InvitationState",
        "InvitationAccessRole",
        "CreateRequestInvitationPayload",
        "RequestInvitationView",
        "RequestInvitationList",
        "NotificationEventType",
    ):
        assert external_schemas[name] == core_schemas[name]
    notification = external_schemas["NotificationView"]
    invitation = next(
        variant
        for variant in notification["oneOf"]
        if variant["properties"]["eventType"].get("enum") == ["REQUEST_INVITED"]
    )
    assert invitation["required"] == ["payload"]
    assert invitation["properties"]["payload"]["$ref"] == "#/components/schemas/RequestInvitedPayload"
    payload = external_schemas["RequestInvitedPayload"]
    assert "invitationId" in payload["required"]
    assert payload["properties"]["invitationId"] == {"type": "string", "format": "uuid"}
