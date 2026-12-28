"""Typed error hierarchy for Cathode accessibility inspection."""

from __future__ import annotations


class InspectionError(Exception):
    """Base error for all inspection failures."""

    error_code: str = "inspection_error"
    http_status: int = 500

    def __init__(self, detail: str, *, error_code: str | None = None, http_status: int | None = None) -> None:
        super().__init__(detail)
        self.detail = detail
        if error_code is not None:
            self.error_code = error_code
        if http_status is not None:
            self.http_status = http_status

    def to_payload(self) -> dict[str, object]:
        return {"error": self.error_code, "detail": self.detail}


class InvalidRequestError(InspectionError):
    """Caller provided invalid parameters, headers, or body."""

    error_code = "invalid_request"
    http_status = 400


class InspectionUnavailableError(InspectionError):
    """Inspection backend is unconfigured, unreachable, unauthenticated, or disabled."""

    error_code = "inspection_unavailable"
    http_status = 503


class InspectionTimeoutError(InspectionError):
    """Inspection operation exceeded its timeout budget."""

    error_code = "inspection_timeout"
    http_status = 504


class ActionUnsupportedError(InspectionError):
    """Requested accessibility action is not supported by the active backend."""

    error_code = "action_unsupported"
    http_status = 501

    def to_payload(self) -> dict[str, object]:
        return {"error": self.error_code, "ok": False, "detail": self.detail}


class InspectionUpstreamError(InspectionError):
    """Upstream returned an unexpected or malformed response."""

    error_code = "inspection_upstream_error"
    http_status = 502
