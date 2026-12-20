"""Sliding-window rate limiter supporting Redis or local in-memory fallback."""

from __future__ import annotations

import asyncio
import time
from collections import defaultdict, deque
from typing import Optional

from fastapi import Request, Response
from fastapi.responses import JSONResponse
from starlette.middleware.base import BaseHTTPMiddleware

from core.config import get_settings


class SlidingWindowLimiter:
    """Thread/async-safe sliding window rate limiter."""

    def __init__(self) -> None:
        self._buckets: dict[str, deque[float]] = defaultdict(deque)
        self._lock = asyncio.Lock()
        self._redis = None
        self._redis_checked = False

    async def _get_redis(self):
        if self._redis_checked:
            return self._redis
        self._redis_checked = True
        settings = get_settings()
        if settings.redis_url:
            try:
                import redis.asyncio as aioredis

                client = aioredis.from_url(settings.redis_url, decode_responses=True)
                await client.ping()
                self._redis = client
            except Exception:
                self._redis = None
        return self._redis

    async def check(self, key: str, limit: int, window_seconds: int = 60) -> tuple[bool, int, int]:
        """Returns (allowed, remaining, retry_after_seconds)."""
        now = time.time()
        redis_client = await self._get_redis()
        if redis_client is not None:
            try:
                redis_key = f"rl:{key}"
                cutoff = now - window_seconds
                member = f"{now}:{time.monotonic_ns()}"
                pipe = redis_client.pipeline()
                pipe.zremrangebyscore(redis_key, 0, cutoff)
                pipe.zcard(redis_key)
                _, current_count = await pipe.execute()
                if current_count >= limit:
                    return False, 0, window_seconds
                add_pipe = redis_client.pipeline()
                add_pipe.zadd(redis_key, {member: now})
                add_pipe.expire(redis_key, window_seconds + 1)
                await add_pipe.execute()
                return True, max(0, limit - current_count - 1), 0
            except Exception:
                pass

        async with self._lock:
            bucket = self._buckets[key]
            cutoff = now - window_seconds
            while bucket and bucket[0] <= cutoff:
                bucket.popleft()
            if len(bucket) >= limit:
                retry_after = max(1, int(bucket[0] + window_seconds - now) + 1)
                return False, 0, retry_after
            bucket.append(now)
            return True, max(0, limit - len(bucket)), 0

    def reset(self) -> None:
        self._buckets.clear()


rate_limiter = SlidingWindowLimiter()


class RateLimitMiddleware(BaseHTTPMiddleware):
    """Applies per-IP/route rate limits while exempting /health and /metrics."""

    async def dispatch(self, request: Request, call_next) -> Response:
        path = request.url.path
        if path in ("/health", "/ready", "/metrics"):
            return await call_next(request)

        settings = get_settings()
        client_ip = request.client.host if request.client else "unknown"
        is_auth = path.startswith("/api/v1/auth/")
        limit = settings.auth_rate_limit_requests_per_minute if is_auth else settings.rate_limit_requests_per_minute
        bucket_key = f"{'auth' if is_auth else 'api'}:{client_ip}"

        allowed, remaining, retry_after = await rate_limiter.check(bucket_key, limit=limit, window_seconds=60)
        if not allowed:
            try:
                from monitoring.metrics import RATE_LIMIT_REJECTIONS_TOTAL

                RATE_LIMIT_REJECTIONS_TOTAL.inc()
            except Exception:
                pass
            return JSONResponse(
                status_code=429,
                content={"detail": "Rate limit exceeded", "code": "RATE_LIMIT_EXCEEDED"},
                headers={
                    "Retry-After": str(retry_after),
                    "X-RateLimit-Limit": str(limit),
                    "X-RateLimit-Remaining": "0",
                },
            )

        response = await call_next(request)
        response.headers["X-RateLimit-Limit"] = str(limit)
        response.headers["X-RateLimit-Remaining"] = str(remaining)
        return response
