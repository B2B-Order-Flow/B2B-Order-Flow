import json

import httpx
import pytest

from app.config import Settings
from app.core_client import CoreClient
from app.main import app, get_core_client

COMPANY = "11111111-1111-4111-8111-111111111111"
USER = "22222222-2222-4222-8222-222222222222"
MEMBERS = f"/api/v1/companies/{COMPANY}/members"
MEMBER = f"{MEMBERS}/{USER}"
HEADERS = {
    "Authorization": "Bearer test-jwt",
    "X-Active-Role": "CLIENT_ADMIN",
    "X-Correlation-Id": "member-correlation",
}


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
    ("method", "path", "body", "status"),
    [
        ("GET", MEMBERS, None, 200),
        ("POST", MEMBERS, {"login": "Demo.User", "roles": ["CLIENT_REQUESTER"]}, 201),
        ("PUT", f"{MEMBER}/roles", {"roles": ["CLIENT_ADMIN", "CLIENT_REQUESTER"]}, 200),
        ("DELETE", MEMBER, None, 204),
    ],
)
async def test_member_operations_forward_user_context(mock_core, method, path, body, status):
    member = {
        "userId": USER,
        "login": "Demo.User",
        "fullName": "Демо сотрудник",
        "roles": ["CLIENT_REQUESTER"],
        "addedAt": "2026-12-01T10:00:00Z",
    }
    if method == "PUT":
        member["roles"] = body["roles"]
    response_body = {"content": [member]} if method == "GET" else member

    def handler(request):
        assert request.method == method
        assert request.url.path == path.replace("/api/v1", "/internal/v1", 1)
        for name, value in HEADERS.items():
            assert request.headers[name] == value
        assert request.headers["X-Internal-Token"] == "test-token"
        if body is None:
            assert not request.content
        else:
            assert json.loads(request.content) == body
        if status == 204:
            return httpx.Response(204)
        headers = {"Location": MEMBER.replace("/api/v1", "/internal/v1", 1)} if status == 201 else {}
        return httpx.Response(status, json=response_body, headers=headers)

    mock_core(handler)
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://test") as api:
        response = await api.request(method, path, headers=HEADERS, json=body)
    assert response.status_code == status
    assert response.headers["X-Correlation-Id"] == HEADERS["X-Correlation-Id"]
    if status == 204:
        assert not response.content
    else:
        assert response.json() == response_body
    if status == 201:
        assert response.headers["Location"] == MEMBER


@pytest.mark.asyncio
@pytest.mark.parametrize(
    ("method", "path", "body", "status", "code", "violations"),
    [
        ("GET", MEMBERS, None, 422, "ACTIVE_ROLE_REQUIRED", []),
        ("GET", MEMBERS, None, 403, "MEMBERSHIP_REVOKED", []),
        ("DELETE", MEMBER, None, 404, "NOT_FOUND", []),
        ("DELETE", MEMBER, None, 409, "LAST_OWNER_REQUIRED", []),
        (
            "POST",
            MEMBERS,
            {"login": "unknown", "roles": ["CLIENT_REQUESTER"]},
            422,
            "USER_NOT_FOUND",
            [{"field": "login", "code": "NOT_FOUND", "message": "Сотрудник не найден"}],
        ),
        (
            "PUT",
            f"{MEMBER}/roles",
            {"roles": ["CLIENT_REQUESTER", "CLIENT_REQUESTER"]},
            422,
            "VALIDATION_FAILED",
            [{"field": "roles", "code": "DUPLICATE", "message": "Роль повторяется"}],
        ),
    ],
)
async def test_member_operations_preserve_core_errors(mock_core, method, path, body, status, code, violations):
    problem = {
        "status": status,
        "code": code,
        "retryable": False,
        "correlationId": HEADERS["X-Correlation-Id"],
        "violations": violations,
    }

    def handler(request):
        assert "X-Active-Role" not in request.headers
        if body is not None:
            assert json.loads(request.content) == body
        return httpx.Response(status, json=problem, headers={"Content-Type": "application/problem+json"})

    mock_core(handler)
    headers = {"Authorization": HEADERS["Authorization"], "X-Correlation-Id": HEADERS["X-Correlation-Id"]}
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://test") as api:
        response = await api.request(method, path, headers=headers, json=body)
    assert response.status_code == status
    assert response.headers["Content-Type"] == "application/problem+json"
    assert response.json() == problem


@pytest.mark.asyncio
@pytest.mark.parametrize(
    ("method", "path"),
    [("GET", "/api/v1/companies/invalid/members"), ("DELETE", f"{MEMBERS}/invalid")],
)
async def test_invalid_member_ids_return_bad_request_without_calling_core(mock_core, method, path):
    def handler(_):
        pytest.fail("Запрос с неверным идентификатором ушёл в ядро")

    mock_core(handler)
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://test") as api:
        response = await api.request(method, path, headers=HEADERS)
    assert response.status_code == 400
    assert response.json()["code"] == "MALFORMED_REQUEST"
