"""Create demo requests through the public BFF API.

The script deliberately uses the API instead of writing request rows directly:
the core then creates revisions, audit entries, integrations and the initial SLA.
"""

import json
import os
import sys
import uuid
from datetime import date, timedelta
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen


BASE_URL = os.getenv("BFF_URL", "http://localhost").rstrip("/")
PASSWORD = os.getenv("DEMO_PASSWORD")

SCENARIOS = (
    {
        "code": "SC-01",
        "login": "a.sokolov",
        "company": "ИП Соколов А. В.",
        "speed": 100,
        "preference": "OFFER",
        "comment": "Демо-заявка SC-01",
    },
    {
        "code": "SC-02",
        "login": "n.fedorova",
        "company": "ООО «Логистик Плюс»",
        "speed": 500,
        "preference": "CLIENT_FORM",
        "comment": "Демо-заявка SC-02: склад, индивидуальная цена и скидка 15%",
        "managerTerms": {"tariffType": "INDIVIDUAL", "contractType": "CLIENT_FORM", "discountPercent": "15.00"},
    },
    {
        "code": "SC-03",
        "login": "i.pavlova",
        "company": "АО «Агрохолдинг Заря»",
        "speed": 1000,
        "preference": "CLIENT_FORM",
        "comment": "Демо-заявка SC-03: логистический центр, требуется стройка",
        "managerTerms": {"tariffType": "INDIVIDUAL", "contractType": "CLIENT_FORM", "discountPercent": "10.00"},
        "claimManager": True,
    },
    {
        "code": "EC-07",
        "login": "owner.slow",
        "company": "ООО «Медленный»",
        "speed": 100,
        "preference": "OFFER",
        "comment": "Демо-заявка EC-07: заявка для проверки нарушения SLA",
    },
    {
        "code": "EC-20",
        "login": "i.pavlova",
        "company": "АО «Агрохолдинг Заря»",
        "speed": 1000,
        "preference": "CLIENT_FORM",
        "comment": "Демо-заявка EC-20: отмена после начала работ с компенсацией затрат",
        "managerTerms": {"tariffType": "INDIVIDUAL", "contractType": "CLIENT_FORM", "discountPercent": "10.00"},
        "claimManager": True,
    },
)


def call(method: str, path: str, token: str | None = None, body: dict | None = None, **headers: str) -> dict:
    request_headers = {"Accept": "application/json", **headers}
    if token:
        request_headers["Authorization"] = f"Bearer {token}"
    payload = None
    if body is not None:
        request_headers["Content-Type"] = "application/json"
        payload = json.dumps(body).encode()
    request = Request(f"{BASE_URL}{path}", data=payload, headers=request_headers, method=method)
    try:
        with urlopen(request, timeout=30) as response:
            raw = response.read()
            return json.loads(raw) if raw else {}
    except HTTPError as error:
        detail = error.read().decode("utf-8", errors="replace")
        raise RuntimeError(f"{method} {path} failed with {error.code}: {detail}") from error
    except URLError as error:
        raise RuntimeError(f"Cannot reach BFF at {BASE_URL}: {error.reason}") from error


def create_and_submit(scenario: dict[str, object]) -> dict[str, object]:
    login = str(scenario["login"])
    login_response = call(
        "POST", "/api/v1/auth/login", body={"login": login, "password": PASSWORD}
    )
    token = login_response["accessToken"]
    user = call("GET", "/api/v1/me", token=token)
    companies = user.get("companies", [])
    company_name = str(scenario["company"])
    company = next((item for item in companies if item.get("name") == company_name), None)
    if company is None:
        raise RuntimeError(f"{login} не состоит в компании {company_name}")

    body = {
        "companyId": company["id"],
        "address": "г. Москва, ул. Демонстрационная, д. 1",
        "requestedSpeedMbps": scenario["speed"],
        "desiredDate": (date.today() + timedelta(days=30)).isoformat(),
        "contactName": "Демо-представитель",
        "contactPhone": "+79990000001",
        "contractPreference": scenario["preference"],
        "clientComment": scenario["comment"],
    }
    draft = call(
        "POST",
        "/api/v1/requests",
        token=token,
        body=body,
        **{"Idempotency-Key": str(uuid.uuid4())},
    )
    request_id = draft["id"]
    submitted = call(
        "POST",
        f"/api/v1/requests/{request_id}/submit",
        token=token,
        body={"version": draft.get("version", 0)},
    )
    result = {"code": scenario["code"], "requestId": request_id, "status": submitted.get("status")}
    terms = scenario.get("managerTerms")
    if terms:
        manager_login = "a.smirnova"
        manager_login_response = call(
            "POST", "/api/v1/auth/login", body={"login": manager_login, "password": PASSWORD}
        )
        manager_token = manager_login_response["accessToken"]
        current = call("GET", f"/api/v1/requests/{request_id}", token=manager_token)
        terms_version = current.get("version", 0)
        if scenario.get("claimManager"):
            claimed = call(
                "POST",
                f"/api/v1/requests/{request_id}/claim",
                token=manager_token,
                body={"version": terms_version},
            )
            terms_version = claimed.get("version", terms_version)
        terms_body = {**terms, "version": terms_version}
        updated = call(
            "POST",
            f"/api/v1/requests/{request_id}/commercial-terms",
            token=manager_token,
            body=terms_body,
        )
        result["status"] = updated.get("status", result["status"])
    return result


def main() -> int:
    try:
        if not PASSWORD:
            raise RuntimeError("Set DEMO_PASSWORD before running the demo request seed")
        results = [create_and_submit(scenario) for scenario in SCENARIOS]
        print(json.dumps(results, ensure_ascii=False, indent=2))
        return 0
    except (KeyError, RuntimeError, ValueError) as error:
        print(f"demo request seed failed: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
