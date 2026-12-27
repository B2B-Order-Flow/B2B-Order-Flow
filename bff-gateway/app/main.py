import json
import logging
import time
from contextlib import asynccontextmanager
from typing import Any
from uuid import UUID

from fastapi import Depends, FastAPI, Header, Query, Request, WebSocket, WebSocketDisconnect
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from pydantic import ValidationError

from .config import Settings, get_settings
from .core_client import CoreClient
from .errors import CoreClientError, core_client_error_handler, internal_error_handler, validation_error_handler
from .headers import correlation_id_context, correlation_middleware
from .models import (
    AssignStageCommand,
    CancelCommand,
    CancellationCostsCommand,
    CancellationRequestCommand,
    Command,
    CommentCommand,
    CommercialTerms,
    ConfirmCancellationCostsCommand,
    ContractConcludedCommand,
    DecisionCommand,
    DefectClaimCommand,
    ExportCommand,
    ExtendPauseCommand,
    PauseCommand,
    StageProblemCommand,
    StageReturnCommand,
    TechResultCommand,
    UpdateRequestDataCommand,
)
from .proxy import proxy, public_location
from .websocket import WebSocketHub, websocket_session

logger = logging.getLogger("bff-gateway")
logging.basicConfig(
    level=logging.INFO,
    format="%(message)s",
)


@asynccontextmanager
async def lifespan(_: FastAPI):
    hub = WebSocketHub(get_settings())
    app.state.websocket_hub = hub
    await hub.start()
    try:
        yield
    finally:
        await hub.stop()


app = FastAPI(
    title="B2B Order Flow BFF",
    version="0.1.0",
    lifespan=lifespan,
    docs_url=None,
    redoc_url=None,
    openapi_url=None,
)
app.middleware("http")(correlation_middleware)
app.add_exception_handler(CoreClientError, core_client_error_handler)
app.add_exception_handler(RequestValidationError, validation_error_handler)
app.add_exception_handler(Exception, internal_error_handler)


@app.websocket("/ws")
async def websocket_endpoint(websocket: WebSocket):
    await websocket.accept()
    ticket = websocket.query_params.get("ticket")
    if not ticket:
        await websocket.close(code=1008, reason="ticket is required")
        return
    client = CoreClient(get_settings())
    try:
        response = await client.request(
            "POST", "/internal/v1/ws/ticket/redeem", correlation_id_context.get(), json={"ticket": ticket}
        )
    except CoreClientError:
        await websocket.close(code=1013, reason="core unavailable")
        return
    if response.status_code >= 400:
        await websocket.close(code=1008, reason="invalid ticket")
        return
    try:
        user_id = response.json()["userId"]
        hub: WebSocketHub = getattr(app.state, "websocket_hub", WebSocketHub(get_settings()))
        await websocket_session(websocket, hub, user_id)
    except (KeyError, ValueError, json.JSONDecodeError, WebSocketDisconnect):
        await websocket.close(code=1011, reason="invalid ticket response")


@app.middleware("http")
async def access_log_middleware(request: Request, call_next):
    started = time.perf_counter()
    response = await call_next(request)
    logger.info(
        json.dumps(
            {
                "timestamp": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
                "level": "INFO",
                "service": "bff-gateway",
                "message": "request completed",
                "method": request.method,
                "path": request.url.path,
                "status": response.status_code,
                "durationMs": round((time.perf_counter() - started) * 1000),
                "correlationId": response.headers.get("X-Correlation-Id", ""),
            },
            ensure_ascii=False,
        )
    )
    return response


@app.get("/api/v1/openapi.json", include_in_schema=False)
async def openapi_json(authorization: str | None = Header(default=None)):
    if not authorization or not authorization.lower().startswith("bearer "):
        return JSONResponse(
            status_code=401,
            content={"code": "UNAUTHORIZED", "detail": "Требуется Bearer-токен", "retryable": False},
            media_type="application/problem+json",
            headers={"X-Correlation-Id": correlation_id_context.get()},
        )
    return JSONResponse(app.openapi())


def get_core_client(settings: Settings = Depends(get_settings)) -> CoreClient:
    return CoreClient(settings)


@app.get("/api/v1/ws/ticket", operation_id="issue_websocket_ticket")
async def issue_websocket_ticket(request: Request, client: CoreClient = Depends(get_core_client)):
    return await proxy(request, client, "GET", "/api/v1/ws/ticket")


@app.get("/health")
async def health(client: CoreClient = Depends(get_core_client)) -> dict[str, Any]:
    try:
        response = await client.request("GET", "/actuator/health", correlation_id_context.get())
        if response.status_code >= 400:
            return {"status": "degraded", "core": "unhealthy"}
        try:
            core = response.json()
        except (ValueError, json.JSONDecodeError):
            return {"status": "degraded", "core": "invalid_response"}
        return {"status": "ok", "core": core}
    except CoreClientError:
        return {"status": "degraded", "core": "unavailable"}


async def read_body(request: Request) -> Any:
    if not await request.body():
        raise CoreClientError(400, "MALFORMED_REQUEST", "Тело запроса обязательно", correlation_id_context.get(), False)
    try:
        return await request.json()
    except (ValueError, json.JSONDecodeError) as exc:
        raise CoreClientError(
            400, "MALFORMED_REQUEST", "Тело запроса содержит некорректный JSON", correlation_id_context.get(), False
        ) from exc


@app.api_route("/api/v1/auth/login", methods=["POST"])
async def login(request: Request, client: CoreClient = Depends(get_core_client)):
    return await proxy(request, client, "POST", "/api/v1/auth/login", body=await read_body(request))


@app.api_route("/api/v1/auth/register", methods=["POST"])
async def register(request: Request, client: CoreClient = Depends(get_core_client)):
    return await proxy(request, client, "POST", "/api/v1/auth/register", body=await read_body(request))


@app.api_route("/api/v1/me", methods=["GET"])
async def me(request: Request, client: CoreClient = Depends(get_core_client)):
    return await proxy(request, client, "GET", "/api/v1/me")


@app.api_route("/api/v1/companies", methods=["POST"])
async def register_company(request: Request, client: CoreClient = Depends(get_core_client)):
    return await proxy(request, client, "POST", "/api/v1/companies", body=await read_body(request))


@app.api_route("/api/v1/companies/{company_id}", methods=["GET"])
async def get_company(company_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    return await proxy(request, client, "GET", f"/api/v1/companies/{company_id}")


def company_members_path(company_id: str, user_id: str | None = None) -> str:
    try:
        path = f"/api/v1/companies/{UUID(company_id)}/members"
        return path if user_id is None else f"{path}/{UUID(user_id)}"
    except ValueError as exc:
        raise CoreClientError(
            400,
            "MALFORMED_REQUEST",
            "Идентификаторы компании и сотрудника должны быть UUID",
            correlation_id_context.get(),
            False,
        ) from exc


@app.get("/api/v1/companies/{company_id}/members", operation_id="listCompanyMembers")
async def list_company_members(company_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    return await proxy(request, client, "GET", company_members_path(company_id))


@app.post("/api/v1/companies/{company_id}/members", operation_id="addCompanyMember")
async def add_company_member(company_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    return await proxy(request, client, "POST", company_members_path(company_id), body=await read_body(request))


@app.put("/api/v1/companies/{company_id}/members/{user_id}/roles", operation_id="updateCompanyMemberRoles")
async def update_company_member_roles(
    company_id: str, user_id: str, request: Request, client: CoreClient = Depends(get_core_client)
):
    return await proxy(
        request, client, "PUT", f"{company_members_path(company_id, user_id)}/roles", body=await read_body(request)
    )


@app.delete("/api/v1/companies/{company_id}/members/{user_id}", operation_id="removeCompanyMember")
async def remove_company_member(
    company_id: str, user_id: str, request: Request, client: CoreClient = Depends(get_core_client)
):
    return await proxy(request, client, "DELETE", company_members_path(company_id, user_id))


@app.api_route("/api/v1/admin/companies", methods=["GET"])
async def admin_companies(request: Request, client: CoreClient = Depends(get_core_client)):
    return await proxy(request, client, "GET", "/api/v1/admin/companies")


@app.api_route("/api/v1/admin/companies/{company_id}/confirm", methods=["POST"])
async def confirm_company(company_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    return await proxy(
        request, client, "POST", f"/api/v1/admin/companies/{company_id}/confirm", body=await read_body(request)
    )


@app.api_route("/api/v1/admin/companies/{company_id}/reject", methods=["POST"])
async def reject_company(company_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    return await proxy(
        request, client, "POST", f"/api/v1/admin/companies/{company_id}/reject", body=await read_body(request)
    )


@app.get("/api/v1/requests", operation_id="list_requests")
async def list_requests(request: Request, client: CoreClient = Depends(get_core_client)):
    return await proxy(request, client, "GET", "/api/v1/requests")


@app.post("/api/v1/requests", operation_id="create_request")
async def create_request(request: Request, client: CoreClient = Depends(get_core_client)):
    return await proxy(request, client, "POST", "/api/v1/requests", body=await read_body(request))


@app.api_route("/api/v1/requests/{request_id}", methods=["GET"])
async def get_request(request_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    return await proxy(request, client, "GET", f"/api/v1/requests/{request_id}")


@app.patch("/api/v1/requests/{request_id}", operation_id="update_request")
async def update_request(request_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    return await proxy(request, client, "PATCH", f"/api/v1/requests/{request_id}", body=await read_body(request))


@app.delete("/api/v1/requests/{request_id}", operation_id="delete_request")
async def delete_request(request_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    return await proxy(request, client, "DELETE", f"/api/v1/requests/{request_id}")


@app.patch("/api/v1/requests/{request_id}/data", operation_id="update_request_data")
async def update_request_data(request_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    body = await validated_body(request, UpdateRequestDataCommand, keep_none=True)
    return await proxy(request, client, "PATCH", f"/api/v1/requests/{request_id}/data", body=body)


@app.post("/api/v1/requests/{request_id}/resubmit", operation_id="resubmit_request")
async def resubmit_request(request_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    return await request_command(request, client, f"/api/v1/requests/{request_id}/resubmit")


@app.get("/api/v1/requests/{request_id}/revisions", operation_id="request_revisions")
async def request_revisions(request_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    return await proxy(request, client, "GET", f"/api/v1/requests/{request_id}/revisions")


@app.get("/api/v1/requests/{request_id}/route", operation_id="request_route")
async def request_route(request_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    return await proxy(request, client, "GET", f"/api/v1/requests/{request_id}/route")


@app.post("/api/v1/requests/{request_id}/from-rejected", operation_id="create_request_from_rejected")
async def create_request_from_rejected(
    request_id: str, request: Request, client: CoreClient = Depends(get_core_client)
):
    return await request_command(request, client, f"/api/v1/requests/{request_id}/from-rejected", Command)


@app.api_route("/api/v1/requests/{request_id}/recheck-data", methods=["POST"])
async def recheck_data(request_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    return await proxy(
        request, client, "POST", f"/api/v1/requests/{request_id}/recheck-data", body=await read_body(request)
    )


@app.api_route("/api/v1/requests/{request_id}/history", methods=["GET"])
async def request_history(request_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    return await proxy(request, client, "GET", f"/api/v1/requests/{request_id}/history")


def invitation_uuid(value: str, field: str) -> UUID:
    try:
        return UUID(value)
    except ValueError as exc:
        raise CoreClientError(
            400, "MALFORMED_REQUEST", f"{field} должен быть UUID", correlation_id_context.get(), False
        ) from exc


@app.get("/api/v1/requests/{request_id}/invitations", operation_id="listRequestInvitations")
async def list_request_invitations(request_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    path = f"/api/v1/requests/{invitation_uuid(request_id, 'requestId')}/invitations"
    return await proxy(request, client, "GET", path)


@app.post("/api/v1/requests/{request_id}/invitations", operation_id="createRequestInvitation")
async def create_request_invitation(request_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    path = f"/api/v1/requests/{invitation_uuid(request_id, 'requestId')}/invitations"
    return await proxy(request, client, "POST", path, body=await read_body(request))


@app.get("/api/v1/invitations/{invitation_id}", operation_id="getRequestInvitation")
async def get_request_invitation(invitation_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    path = f"/api/v1/invitations/{invitation_uuid(invitation_id, 'invitationId')}"
    return await proxy(request, client, "GET", path)


@app.post("/api/v1/invitations/{invitation_id}/accept", operation_id="acceptRequestInvitation")
async def accept_request_invitation(
    invitation_id: str, request: Request, client: CoreClient = Depends(get_core_client)
):
    path = f"/api/v1/invitations/{invitation_uuid(invitation_id, 'invitationId')}/accept"
    return await proxy(request, client, "POST", path)


@app.post("/api/v1/invitations/{invitation_id}/reject", operation_id="rejectRequestInvitation")
async def reject_request_invitation(
    invitation_id: str, request: Request, client: CoreClient = Depends(get_core_client)
):
    path = f"/api/v1/invitations/{invitation_uuid(invitation_id, 'invitationId')}/reject"
    return await proxy(request, client, "POST", path)


@app.post("/api/v1/invitations/{invitation_id}/revoke", operation_id="revokeRequestInvitation")
async def revoke_request_invitation(
    invitation_id: str, request: Request, client: CoreClient = Depends(get_core_client)
):
    path = f"/api/v1/invitations/{invitation_uuid(invitation_id, 'invitationId')}/revoke"
    return await proxy(request, client, "POST", path)


@app.api_route("/api/v1/requests/{request_id}/submit", methods=["POST"])
async def submit_request(request_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    return await proxy(request, client, "POST", f"/api/v1/requests/{request_id}/submit", body=await read_body(request))


@app.api_route("/api/v1/requests/{request_id}/claim", methods=["POST"])
async def claim_request(request_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    return await proxy(request, client, "POST", f"/api/v1/requests/{request_id}/claim", body=await read_body(request))


@app.api_route("/api/v1/requests/{request_id}/assign-manager", methods=["POST"])
async def assign_manager(request_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    return await proxy(
        request, client, "POST", f"/api/v1/requests/{request_id}/assign-manager", body=await read_body(request)
    )


async def validated_body(request: Request, model: type[Command], *, keep_none: bool = False):
    try:
        return model.model_validate(await read_body(request)).model_dump(
            mode="json", exclude_none=not keep_none, exclude_unset=keep_none
        )
    except ValidationError as exc:
        raise RequestValidationError(exc.errors()) from exc


@app.post("/api/v1/requests/{request_id}/commercial-terms", operation_id="set_commercial_terms")
async def commercial_terms(request_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    return await proxy(
        request,
        client,
        "POST",
        f"/api/v1/requests/{request_id}/commercial-terms",
        body=await validated_body(request, CommercialTerms),
    )


@app.get("/api/v1/stages", operation_id="list_stages")
async def list_stages(request: Request, client: CoreClient = Depends(get_core_client)):
    return await proxy(request, client, "GET", "/api/v1/stages")


@app.get("/api/v1/stages/my", operation_id="my_stages")
async def my_stages(request: Request, client: CoreClient = Depends(get_core_client)):
    return await proxy(request, client, "GET", "/api/v1/stages/my")


@app.post("/api/v1/stages/{stage_id}/claim", operation_id="claim_stage")
async def claim_stage(stage_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    return await proxy(
        request, client, "POST", f"/api/v1/stages/{stage_id}/claim", body=await validated_body(request, Command)
    )


@app.post("/api/v1/stages/{stage_id}/assign", operation_id="assign_stage")
async def assign_stage(stage_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    return await proxy(
        request,
        client,
        "POST",
        f"/api/v1/stages/{stage_id}/assign",
        body=await validated_body(request, AssignStageCommand),
    )


@app.post("/api/v1/stages/{stage_id}/tech-result", operation_id="set_tech_result")
async def tech_result(stage_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    return await proxy(
        request,
        client,
        "POST",
        f"/api/v1/stages/{stage_id}/tech-result",
        body=await validated_body(request, TechResultCommand),
    )


@app.post("/api/v1/stages/{stage_id}/decision", operation_id="decide_stage")
async def decide_stage(stage_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    return await request_command(request, client, f"/api/v1/stages/{stage_id}/decision", DecisionCommand)


@app.post("/api/v1/stages/{stage_id}/return", operation_id="return_stage")
async def return_stage(stage_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    return await request_command(request, client, f"/api/v1/stages/{stage_id}/return", StageReturnCommand)


@app.post("/api/v1/stages/{stage_id}/problem", operation_id="stage_problem")
async def stage_problem(stage_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    return await request_command(request, client, f"/api/v1/stages/{stage_id}/problem", StageProblemCommand)


@app.post("/api/v1/stages/{stage_id}/complete", operation_id="complete_stage")
async def complete_stage(stage_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    return await proxy(
        request, client, "POST", f"/api/v1/stages/{stage_id}/complete", body=await validated_body(request, Command)
    )


@app.post("/api/v1/stages/{stage_id}/activate", operation_id="activate_stage")
async def activate_stage(stage_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    return await proxy(
        request, client, "POST", f"/api/v1/stages/{stage_id}/activate", body=await validated_body(request, Command)
    )


async def request_command(
    request: Request,
    client: CoreClient,
    path: str,
    model: type[Command] = Command,
    method: str = "POST",
):
    return await proxy(request, client, method, path, body=await validated_body(request, model))


@app.post("/api/v1/requests/{request_id}/contract/sent", operation_id="contract_sent")
async def contract_sent(request_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    return await request_command(request, client, f"/api/v1/requests/{request_id}/contract/sent")


@app.post("/api/v1/requests/{request_id}/contract/concluded", operation_id="contract_concluded")
async def contract_concluded(request_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    return await request_command(
        request, client, f"/api/v1/requests/{request_id}/contract/concluded", ContractConcludedCommand
    )


@app.post("/api/v1/requests/{request_id}/contract/accept-offer", operation_id="accept_offer")
async def accept_offer(request_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    return await request_command(request, client, f"/api/v1/requests/{request_id}/contract/accept-offer")


@app.post("/api/v1/requests/{request_id}/act/sent", operation_id="act_sent")
async def act_sent(request_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    return await request_command(request, client, f"/api/v1/requests/{request_id}/act/sent")


@app.post("/api/v1/requests/{request_id}/act/signed", operation_id="act_signed")
async def act_signed(request_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    return await request_command(request, client, f"/api/v1/requests/{request_id}/act/signed")


@app.post("/api/v1/requests/{request_id}/close-by-default", operation_id="close_by_default")
async def close_by_default(request_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    return await request_command(request, client, f"/api/v1/requests/{request_id}/close-by-default")


@app.post("/api/v1/requests/{request_id}/contract/change-request", operation_id="contract_change_request")
async def contract_change_request(request_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    return await request_command(
        request, client, f"/api/v1/requests/{request_id}/contract/change-request", CommentCommand
    )


@app.post("/api/v1/requests/{request_id}/defect-claim", operation_id="defect_claim")
async def defect_claim(request_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    return await request_command(request, client, f"/api/v1/requests/{request_id}/defect-claim", DefectClaimCommand)


@app.post("/api/v1/requests/{request_id}/cancel", operation_id="cancel_request")
async def cancel_request(request_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    return await request_command(request, client, f"/api/v1/requests/{request_id}/cancel", CancelCommand)


@app.post("/api/v1/requests/{request_id}/cancellation-requests", operation_id="create_cancellation_request")
async def create_cancellation_request(request_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    return await request_command(
        request, client, f"/api/v1/requests/{request_id}/cancellation-requests", CancellationRequestCommand
    )


@app.get("/api/v1/requests/{request_id}/cancellation-requests", operation_id="list_cancellation_requests")
async def list_cancellation_requests(request_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    return await proxy(request, client, "GET", f"/api/v1/requests/{request_id}/cancellation-requests")


async def cancellation_command(
    cancellation_id: str, request: Request, client: CoreClient, action: str, model: type[Command] = Command
):
    return await request_command(request, client, f"/api/v1/cancellation-requests/{cancellation_id}/{action}", model)


@app.post("/api/v1/cancellation-requests/{cancellation_id}/costs", operation_id="set_cancellation_costs")
async def set_cancellation_costs(cancellation_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    return await cancellation_command(cancellation_id, request, client, "costs", CancellationCostsCommand)


@app.post("/api/v1/cancellation-requests/{cancellation_id}/confirm-costs", operation_id="confirm_cancellation_costs")
async def confirm_cancellation_costs(
    cancellation_id: str, request: Request, client: CoreClient = Depends(get_core_client)
):
    return await cancellation_command(
        cancellation_id, request, client, "confirm-costs", ConfirmCancellationCostsCommand
    )


@app.post("/api/v1/cancellation-requests/{cancellation_id}/approve", operation_id="approve_cancellation")
async def approve_cancellation(cancellation_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    return await cancellation_command(cancellation_id, request, client, "approve")


@app.post("/api/v1/cancellation-requests/{cancellation_id}/accept", operation_id="accept_cancellation")
async def accept_cancellation(cancellation_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    return await cancellation_command(cancellation_id, request, client, "accept")


@app.post("/api/v1/cancellation-requests/{cancellation_id}/reject", operation_id="reject_cancellation")
async def reject_cancellation(cancellation_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    return await cancellation_command(cancellation_id, request, client, "reject", CommentCommand)


@app.post("/api/v1/cancellation-requests/{cancellation_id}/withdraw", operation_id="withdraw_cancellation")
async def withdraw_cancellation(cancellation_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    return await cancellation_command(cancellation_id, request, client, "withdraw")


@app.get("/api/v1/dictionaries/{name}", operation_id="get_dictionary")
async def get_dictionary(name: str, request: Request, client: CoreClient = Depends(get_core_client)):
    return await proxy(request, client, "GET", f"/api/v1/dictionaries/{name}")


@app.get("/api/v1/archive/requests", operation_id="list_archived_requests")
async def list_archived_requests(request: Request, client: CoreClient = Depends(get_core_client)):
    return await proxy(request, client, "GET", "/api/v1/archive/requests")


@app.post("/api/v1/exports/requests", operation_id="create_requests_export")
async def create_requests_export(request: Request, client: CoreClient = Depends(get_core_client)):
    return await request_command(request, client, "/api/v1/exports/requests", ExportCommand)


@app.get("/api/v1/exports/{export_id}", operation_id="get_requests_export")
async def get_requests_export(export_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    response = await proxy(request, client, "GET", f"/api/v1/exports/{export_id}")
    if response.status_code != 200:
        return response
    try:
        payload = json.loads(response.body)
    except (TypeError, ValueError):
        return response
    if isinstance(payload, dict) and isinstance(payload.get("downloadUrl"), str):
        # Ядро отдаёт внутреннюю ссылку; наружу публикуем маршрут шлюза.
        payload["downloadUrl"] = public_location(payload["downloadUrl"])
    headers = {
        key: value for key, value in response.headers.items() if key.lower() not in {"content-length", "content-type"}
    }
    return JSONResponse(payload, status_code=response.status_code, headers=headers)


@app.get("/api/v1/exports/{export_id}/download", operation_id="download_requests_export")
async def download_requests_export(export_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    return await proxy(request, client, "GET", f"/api/v1/exports/{export_id}/download")


@app.get("/api/v1/requests/{request_id}/sla", operation_id="request_sla")
async def request_sla(request_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    return await proxy(request, client, "GET", f"/api/v1/requests/{request_id}/sla")


@app.post("/api/v1/stages/{stage_id}/sla/pause", operation_id="pause_stage_sla")
async def pause_stage_sla(stage_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    return await request_command(request, client, f"/api/v1/stages/{stage_id}/sla/pause", PauseCommand)


@app.post("/api/v1/stages/{stage_id}/sla/resume", operation_id="resume_stage_sla")
async def resume_stage_sla(stage_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    return await request_command(request, client, f"/api/v1/stages/{stage_id}/sla/resume")


@app.post("/api/v1/stages/{stage_id}/sla/extend-pause", operation_id="extend_stage_sla_pause")
async def extend_stage_sla_pause(stage_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    return await request_command(request, client, f"/api/v1/stages/{stage_id}/sla/extend-pause", ExtendPauseCommand)


@app.get("/api/v1/notifications", operation_id="list_notifications")
async def list_notifications(request: Request, client: CoreClient = Depends(get_core_client)):
    return await proxy(request, client, "GET", "/api/v1/notifications")


@app.post("/api/v1/notifications/{notification_id}/read", operation_id="read_notification")
async def read_notification(notification_id: str, request: Request, client: CoreClient = Depends(get_core_client)):
    return await proxy(request, client, "POST", f"/api/v1/notifications/{notification_id}/read")


@app.post("/api/v1/notifications/read-all", operation_id="read_all_notifications")
async def read_all_notifications(request: Request, client: CoreClient = Depends(get_core_client)):
    return await proxy(request, client, "POST", "/api/v1/notifications/read-all")


@app.get("/api/v1/users", operation_id="list_users")
async def list_users(request: Request, role: str = Query(...), client: CoreClient = Depends(get_core_client)):
    return await proxy(request, client, "GET", "/api/v1/users")
