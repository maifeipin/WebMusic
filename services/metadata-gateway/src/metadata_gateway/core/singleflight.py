from __future__ import annotations

import asyncio
from collections.abc import Awaitable, Callable
from typing import Any, TypeVar

T = TypeVar("T")


class SingleFlight:
    """Coalesces concurrent async requests sharing the same logical cache key into a single upstream call."""

    def __init__(self) -> None:
        self._inflight: dict[str, asyncio.Future[Any]] = {}
        self.coalesced_count: int = 0

    @property
    def inflight_count(self) -> int:
        return len(self._inflight)

    async def do(self, key: str, fn: Callable[[], Awaitable[T]]) -> tuple[T, bool]:
        """Execute `fn` once per active `key`.

        Returns `(result, was_coalesced)` where `was_coalesced=True` indicates this caller awaited
        another caller's in-flight request rather than launching a duplicate upstream request.
        """
        existing = self._inflight.get(key)
        if existing is not None:
            self.coalesced_count += 1
            result = await asyncio.shield(existing)
            return result, True

        loop = asyncio.get_running_loop()
        fut: asyncio.Future[Any] = loop.create_future()
        self._inflight[key] = fut
        try:
            result = await fn()
        except BaseException as exc:
            if not fut.done():
                fut.set_exception(exc)
                # Retrieve exception once if no waiters exist to avoid 'Future exception was never retrieved'
                fut.exception()
            raise
        else:
            if not fut.done():
                fut.set_result(result)
            return result, False
        finally:
            if self._inflight.get(key) is fut:
                del self._inflight[key]
