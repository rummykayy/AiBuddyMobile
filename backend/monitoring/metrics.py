"""Prometheus metrics definitions and HTTP instrumentation middleware."""

from __future__ import annotations

import time

from fastapi import Request, Response
from prometheus_client import Counter, Histogram
from starlette.middleware.base import BaseHTTPMiddleware

HTTP_REQUESTS_TOTAL = Counter(
    "buddy_http_requests_total",
    "Total HTTP requests handled by Buddy Cloud API",
    ["method", "path", "status_code"],
)

HTTP_REQUEST_DURATION_SECONDS = Histogram(
    "buddy_http_request_duration_seconds",
    "HTTP request latency in seconds",
    ["method", "path"],
)

AUTH_EVENTS_TOTAL = Counter(
    "buddy_auth_events_total",
    "Authentication and authorization events",
    ["event", "outcome"],
)

MEMORY_SYNC_OPERATIONS_TOTAL = Counter(
    "buddy_memory_sync_operations_total",
    "Memory sync batch item outcomes",
    ["outcome"],
)

CLOUD_AI_TOKENS_ISSUED_TOTAL = Counter(
    "buddy_cloud_ai_tokens_issued_total",
    "Gemini Live cloud AI session token issuance counts",
    ["tier", "outcome"],
)

GEMINI_USAGE_SECONDS_TOTAL = Counter(
    "buddy_gemini_usage_seconds_total",
    "Total metered Gemini Live session seconds",
)

RATE_LIMIT_REJECTIONS_TOTAL = Counter(
    "buddy_rate_limit_rejections_total",
    "Requests rejected by rate limiting middleware",
)


def _route_label(request: Request) -> str:
    route = request.scope.get("route")
    if route is not None and getattr(route, "path", None):
        return route.path
    return request.url.path


class PrometheusMetricsMiddleware(BaseHTTPMiddleware):
    async def dispatch(self, request: Request, call_next) -> Response:
        start = time.perf_counter()
        response = await call_next(request)
        elapsed = time.perf_counter() - start
        path = _route_label(request)
        HTTP_REQUESTS_TOTAL.labels(
            method=request.method,
            path=path,
            status_code=str(response.status_code),
        ).inc()
        HTTP_REQUEST_DURATION_SECONDS.labels(
            method=request.method,
            path=path,
        ).observe(elapsed)
        return response
