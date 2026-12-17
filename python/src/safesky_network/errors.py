"""Errors raised by the client."""

from __future__ import annotations

from typing import Optional

from .models import Refusal


class SafeSkyNetworkError(Exception):
    """Base class of every error of this library."""


class RefusedError(SafeSkyNetworkError):
    """The API refused the request. ``refusal.reason`` is a stable key you can test in code."""

    def __init__(self, refusal: Refusal):
        super().__init__(f"{refusal.status} {refusal.reason}: {refusal.message}")
        self.refusal = refusal

    @property
    def reason(self) -> str:
        return self.refusal.reason

    @property
    def status(self) -> int:
        return self.refusal.status


class RateLimitedError(RefusedError):
    """The API still answered 429 after the library waited as asked. ``retry_after`` is in seconds."""

    def __init__(self, refusal: Refusal, retry_after: Optional[float]):
        super().__init__(refusal)
        self.retry_after = retry_after


class TransportError(SafeSkyNetworkError):
    """The API could not be reached, after the retries."""
