#!/usr/bin/env python3
"""Small deterministic OpenAI-compatible service for emulator QA.

Run on the host, then configure the app with base URL http://10.0.2.2:<port>/v1.
It deliberately returns structured coach JSON when the request asks for it and
the connectivity-test word otherwise. No external network is used.
"""

from __future__ import annotations

import argparse
import json
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer


COACH_REPLY = {
    "consultation": "从可见消息看，对方给出了具体时间，仍属于可验证的普通邀约。先确认你的可用时间，再给一个明确回复；对方的持续兴趣还不能从单条消息推出。",
    "candidates": [
        {"text": "周六下午我可以，两点展馆门口见。", "label": "首选", "reason": "回应具体安排", "tradeoff": "需要你确认时间"},
        {"text": "周六下午可以，我先确认一下路程，晚点回你。", "label": "备选", "reason": "保留缓冲", "tradeoff": "回复略慢"},
    ],
    "timing": "在确认时间后回复，不必连续追发。",
    "positive": "对方提出了具体活动和时间。",
    "ambiguous": "尚不清楚是否还有其他安排。",
    "no_reply": "没有新的可执行信息时可以不补充。",
    "rejection": "如果你不想去，可以直接说明时间不合适。",
    "memory_updates": [],
    "ranking_notice": "确定性测试服务保留输入顺序。"
}


JUDGE_REPLY = {
    "strategy": "承接",
    "intent": "确认邀约时间",
    "confidence": 0.72,
    "facts": ["对方提出了具体活动和时间", "我表示需要确认时间"],
    "unknowns": ["我是否确定能到场"]
}

RANK_REPLY = {
    "scores": [
        {"id": 0, "score": 82},
        {"id": 1, "score": 18}
    ]
}


def coach_reply_for(body: str) -> dict:
    if "用户要暂时离开当前会话" in body:
        return {
            "consultation": "以真实、低压的方式说明先离开当前会话，保留以后再聊的空间。",
            "candidates": [
                {"text": "我先去忙一会儿，晚点再聊。", "label": "首选", "reason": "直接且保留恢复对话", "tradeoff": "没有解释具体事务"},
                {"text": "我先离开一下，回头再找你。", "label": "备选", "reason": "语气轻松", "tradeoff": "信息较少"}
            ],
            "timing": "现在发送即可。",
            "positive": "对方继续聊时可以自然接上。",
            "ambiguous": "对方追问时再说明安排。",
            "no_reply": "无需连续追发。",
            "rejection": "尊重对方不想继续的表示。",
            "memory_updates": []
        }
    if "用户要主动发起聊天" in body:
        return {
            "consultation": "先从低压力问候开始，有共同话题时再推进。",
            "candidates": [
                {"text": "嗨，最近怎么样？这周有空一起走走吗？", "label": "首选", "reason": "自然且低压", "tradeoff": "需要对方给出空闲时间"},
                {"text": "最近看到你之前提过的那家展，还想去看吗？", "label": "备选", "reason": "承接共同话题", "tradeoff": "依赖此前话题仍然相关"}
            ],
            "timing": "今天白天发送即可。",
            "positive": "对方给出时间时继续确认安排。",
            "ambiguous": "只回答近况时先闲聊。",
            "no_reply": "隔一段时间再联系。",
            "rejection": "尊重明确拒绝。",
            "memory_updates": []
        }
    return COACH_REPLY


def response_text(body: str) -> str:
    if "QA_DELAY" in body:
        time.sleep(8)
    if "你是狗头军师的候选评审" in body:
        return json.dumps(RANK_REPLY, ensure_ascii=False)
    if "你是狗头军师的独立策略判断" in body:
        return json.dumps(JUDGE_REPLY, ensure_ascii=False)
    if "只输出一个 JSON 数组" in body:
        return json.dumps(["周六下午我可以，两点见。", "我确认一下时间，晚点回你。"], ensure_ascii=False)
    if ("consultation" in body or "任务规则：" in body
            or "严格输出 JSON 对象" in body):
        return json.dumps(coach_reply_for(body), ensure_ascii=False)
    if "请只回复两个字" in body:
        return "收到"
    return "收到"


class Handler(BaseHTTPRequestHandler):
    server_version = "GoutouQaMock/1.0"
    response_delay_seconds = 0.0

    def log_message(self, fmt: str, *args: object) -> None:
        print(f"[{self.log_date_time_string()}] {self.client_address[0]} {fmt % args}", flush=True)

    def send_json(self, status: int, value: object) -> None:
        payload = json.dumps(value, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def do_GET(self) -> None:
        if self.path.rstrip("/") == "/v1/models":
            self.send_json(200, {
                "object": "list",
                "data": [{"id": "qa-chat", "object": "model", "owned_by": "local-qa"}],
            })
        else:
            self.send_json(404, {"error": {"message": "not found"}})

    def do_POST(self) -> None:
        if self.path.rstrip("/") not in {"/v1/chat/completions", "/chat/completions"}:
            self.send_json(404, {"error": {"message": "not found"}})
            return
        length = int(self.headers.get("Content-Length", "0"))
        raw = self.rfile.read(length).decode("utf-8", errors="replace")
        try:
            request = json.loads(raw)
        except json.JSONDecodeError:
            self.send_json(400, {"error": {"message": "invalid json"}})
            return
        messages = request.get("messages", [])
        text = "\n".join(str(item.get("content", "")) for item in messages if isinstance(item, dict))
        content = response_text(text)
        model = str(request.get("model", "qa-chat"))
        if self.response_delay_seconds > 0:
            time.sleep(self.response_delay_seconds)
        self.send_json(200, {
            "id": "qa-chatcmpl-1",
            "object": "chat.completion",
            "created": int(time.time()),
            "model": model,
            "choices": [{
                "index": 0,
                "message": {"role": "assistant", "content": content},
                "finish_reason": "stop",
            }],
            "usage": {"prompt_tokens": 1, "completion_tokens": 1, "total_tokens": 2},
        })


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=8765)
    parser.add_argument(
        "--delay-seconds",
        type=float,
        default=0.0,
        help="Delay every completion response for cancellation QA.",
    )
    args = parser.parse_args()
    Handler.response_delay_seconds = max(0.0, args.delay_seconds)
    server = ThreadingHTTPServer((args.host, args.port), Handler)
    print(f"QA mock service listening on http://{args.host}:{args.port}/v1", flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
