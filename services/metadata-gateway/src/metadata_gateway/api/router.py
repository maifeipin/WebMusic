from __future__ import annotations

from fastapi import APIRouter

from metadata_gateway.api import admin, health, images, videos

api_router = APIRouter()
api_router.include_router(health.router)
api_router.include_router(videos.router)
api_router.include_router(images.router)
api_router.include_router(admin.router)
