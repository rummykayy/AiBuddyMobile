"""Loader for hyphenated backend service directories (e.g. device-registry)."""

from __future__ import annotations

import importlib
import importlib.util
import sys
import types
from pathlib import Path

BACKEND_ROOT = Path(__file__).resolve().parents[1]

HYPHEN_PACKAGES = {
    "device-registry": "buddy_modules.device_registry",
    "memory-service": "buddy_modules.memory_service",
    "model-catalogue": "buddy_modules.model_catalogue",
    "usage-metering": "buddy_modules.usage_metering",
}


def ensure_hyphen_modules_loaded() -> None:
    if "buddy_modules" not in sys.modules:
        pkg = types.ModuleType("buddy_modules")
        pkg.__path__ = [str(BACKEND_ROOT)]
        sys.modules["buddy_modules"] = pkg

    for dir_name, module_name in HYPHEN_PACKAGES.items():
        if module_name in sys.modules:
            continue
        dir_path = BACKEND_ROOT / dir_name
        init_file = dir_path / "__init__.py"
        spec = importlib.util.spec_from_file_location(
            module_name,
            str(init_file),
            submodule_search_locations=[str(dir_path)],
        )
        if spec is None or spec.loader is None:
            raise ImportError(f"Cannot load module package {module_name} from {dir_path}")
        module = importlib.util.module_from_spec(spec)
        sys.modules[module_name] = module
        spec.loader.exec_module(module)


def load_hyphen_submodule(dir_name: str, submodule: str):
    ensure_hyphen_modules_loaded()
    pkg_name = HYPHEN_PACKAGES[dir_name]
    return importlib.import_module(f"{pkg_name}.{submodule}")
