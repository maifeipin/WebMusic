from __future__ import annotations

from metadata_gateway.config import Settings
from metadata_gateway.providers.douban.base import DoubanProvider
from metadata_gateway.providers.douban.direct import DirectDoubanProvider
from metadata_gateway.providers.douban.disabled import DisabledDoubanProvider
from metadata_gateway.providers.douban.ptgen import PtGenDoubanProvider


def create_douban_provider(settings: Settings) -> DoubanProvider:
    mode = settings.douban_provider
    if mode == "disabled":
        return DisabledDoubanProvider()
    if mode == "ptgen":
        return PtGenDoubanProvider(settings)
    return DirectDoubanProvider(settings)
