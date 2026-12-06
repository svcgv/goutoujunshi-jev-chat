#!/usr/bin/env python3
"""Write deterministic QA-only app preferences without contacting a model."""
from __future__ import annotations

import html
import json
import sys
from pathlib import Path


def main() -> None:
    destination = Path(sys.argv[1])
    config = {
        "version": 1,
        "services": [{
            "id": "qa-local",
            "name": "Local QA Stub",
            "kind": "compatible",
            "base_url": "http://10.0.2.2:8765/v1",
            "key": "qa-synthetic-key",
        }],
        "models": [{
            "id": "qa-chat-model",
            "service_id": "qa-local",
            "model_id": "qa-chat",
            "display_name": "QA deterministic chat",
            "protocol": "chat",
            "vision": False,
        }],
        "bindings": {
            "judge": "qa-chat-model",
            "reply": "qa-chat-model",
            "vision": "",
        },
        "overrides": {"open": "", "end": "", "consult": ""},
    }
    encoded = html.escape(
        json.dumps(config, ensure_ascii=False, separators=(",", ":")),
        quote=True,
    )
    destination.write_text(
        "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n"
        "<map>\n"
        "    <boolean name=\"enabled\" value=\"true\" />\n"
        "    <boolean name=\"prefs_migrated_v13\" value=\"true\" />\n"
        "    <boolean name=\"prefs_migrated_model_config_v1\" value=\"true\" />\n"
        "    <boolean name=\"auto_analyze\" value=\"false\" />\n"
        "    <boolean name=\"context_enabled\" value=\"false\" />\n"
        "    <boolean name=\"ocr_unknown_apps\" value=\"true\" />\n"
        "    <boolean name=\"ocr_fallback\" value=\"true\" />\n"
        "    <boolean name=\"ocr_auto_analyze\" value=\"false\" />\n"
        "    <string name=\"ocr_engine\">mlkit</string>\n"
        f"    <string name=\"model_config_v1\">{encoded}</string>\n"
        "</map>\n",
        encoding="utf-8",
    )


if __name__ == "__main__":
    main()
