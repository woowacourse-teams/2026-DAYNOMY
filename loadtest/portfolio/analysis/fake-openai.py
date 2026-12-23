#!/usr/bin/env python3
"""개발 부하테스트 전용. 실제 검색 없이 검증 가능한 가상 응답을 반환한다."""

import argparse
import hashlib
import html
import ipaddress
import json
import math
import time
import threading
import uuid
from datetime import datetime, timedelta, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlsplit


def user_data(body):
    return [json.loads(item["content"]) for item in body["input"] if item["role"] == "user"]


def request_assets(body):
    assets = next(data["assets"] for data in user_data(body)
                  if isinstance(data, dict) and "assets" in data)
    if not isinstance(assets, list) or not 1 <= len(assets) <= 100:
        raise ValueError("invalid_assets")
    names = [asset["assetName"] for asset in assets]
    if any(not isinstance(name, str) or not name.strip() or len(name) > 200 for name in names):
        raise ValueError("invalid_asset_name")
    if len(set(names)) != len(names):
        raise ValueError("duplicate_assets")
    return assets


class Sources:
    """Only generated synthetic HTML is served; no filesystem reads or outbound requests."""
    def __init__(self, base_url):
        self.base_url = base_url.rstrip("/")
        self.day = (datetime.now(timezone(timedelta(hours=9))) - timedelta(days=1)).date().isoformat()
        self.pages = {}
        self.lock = threading.Lock()

    def article(self, name):
        identifier = hashlib.sha256((self.day + name).encode()).hexdigest()[:20]
        path = "/articles/" + identifier
        title = name + " 부하테스트용 가상 기사"
        sentence = name + "의 부하테스트용 가상 자료를 확인했어요."
        page = ("<!doctype html><html lang='ko'><head><meta charset='utf-8'>"
                + "<title>" + html.escape(title) + "</title>"
                + '<meta property="article:published_time" content="' + self.day + '">'
                + "</head><body><article><p>" + html.escape(sentence)
                + "</p><p>실제 투자 판단에 사용할 수 없는 가상 자료예요.</p></article></body></html>")
        with self.lock:
            if path not in self.pages and len(self.pages) >= 10000:
                raise ValueError("fixture_limit")
            self.pages[path] = page.encode()
        return self.base_url + path, title

    def page(self, path):
        with self.lock:
            return self.pages.get(path)


def search_output(body, sources):
    assets = request_assets(body)
    risk = body["text"]["format"].get("name") == "portfolio_risk_sources"
    result, citations = [], []
    # Fixed fixture profile: one primary article, no counter-evidence.
    # Returning no primary sources would skip analysis and AI narrative entirely.
    for asset in assets:
        urls = []
        if not risk:
            url, title = sources.article(asset["assetName"])
            urls.append(url)
            citations.append({"type": "url_citation", "title": title, "url": url})
        result.append({"assetName": asset["assetName"], "urls": urls, "alternativeUrl": None})
    return {"assets": result}, citations


def analysis_output(body):
    assets = request_assets(body)
    inputs = user_data(body)
    grounded = next((data for data in inputs if isinstance(data, dict) and "sources" in data), None)
    impacts = {}
    citations = []
    schema = body["text"]["format"]["schema"]["properties"]["impacts"]
    item = schema.get("items", {})
    item = item.get("anyOf", [item])[0]
    reference_mode = "reference" in item.get("properties", {}).get("evidence", {}).get("items", {}).get("properties", {})
    for asset in assets:
        name = asset["assetName"]
        impact = {
            "direction": "NEUTRAL", "impactLevel": "LOW",
            "issueSummary": name + "의 부하테스트용 가상 자료를 확인했어요.",
            "expectedReaction": "부하테스트용 가상 분석 결과예요.",
            "outlook": "실제 투자 판단에 사용할 수 없는 가상 결과예요.",
            "reason": "부하테스트용으로 생성한 근거예요.",
        }
        if reference_mode:
            if grounded is None:
                raise ValueError("missing_grounded_sources")
            urls = next(a["sourceUrls"] for a in grounded["assets"] if a["assetName"] == name)
            source = next(s for s in grounded["sources"] if s["url"] in urls and s.get("quotes"))
            reference = next((key for key, quote in source["quotes"].items() if name in quote),
                             next(iter(source["quotes"])))
            impact["evidence"] = [{"reference": int(reference), "occurredOn": None}]
            if "expectedReaction" not in item["properties"]:
                del impact["expectedReaction"]
        else:
            # Preserve the older V1/V2 response shape.
            day = (datetime.now(timezone.utc) - timedelta(days=1)).date().isoformat()
            url = "https://loadtest.invalid/announcements/" + hashlib.sha256(name.encode()).hexdigest()[:20]
            impact["sourceUrls"] = [url]
            impact["evidence"] = [{"url": url, "publishedOn": day, "occurredOn": day,
                                   "excerpt": "부하테스트용 가상 자료예요.",
                                   "factQuote": "This is synthetic evidence for load testing."}]
            citations.append({"type": "url_citation", "title": "부하테스트용 가상 자료", "url": url})
        impacts[name] = impact
    values = ([{"assetName": name, **impact} for name, impact in impacts.items()]
              if schema["type"] == "array" else impacts)
    return {"impacts": values}, citations


class SourceHandler(BaseHTTPRequestHandler):
    def log_message(self, *_args):
        pass

    def do_GET(self):
        page = self.server.sources.page(self.path)
        self.send_response(200 if page is not None else 404)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Content-Length", str(len(page) if page else 0))
        self.end_headers()
        if page:
            self.wfile.write(page)


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *_args):
        # Authorization·Cookie·요청 본문을 로그에 기록하지 않는다.
        pass

    def send_json(self, status, body):
        raw = json.dumps(body, ensure_ascii=False).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def read_body(self):
        limit = 1048576
        if self.headers.get("Transfer-Encoding", "").lower() == "chunked":
            chunks = bytearray()
            while True:
                size = int(self.rfile.readline(128).split(b";", 1)[0], 16)
                if size == 0:
                    if self.rfile.readline(128) != b"\r\n":
                        raise ValueError("unsupported_trailers")
                    return bytes(chunks)
                if size < 0 or len(chunks) + size > limit:
                    raise ValueError("body_too_large")
                chunk = self.rfile.read(size)
                if len(chunk) != size or self.rfile.read(2) != b"\r\n":
                    raise ValueError("invalid_chunk")
                chunks.extend(chunk)
        size = int(self.headers.get("Content-Length", "0"))
        if not 0 < size <= limit:
            raise ValueError("invalid_body_size")
        return self.rfile.read(size)

    def do_GET(self):
        if self.path not in ("/health", "/v1/models"):
            self.send_json(404, {"error": "not_found"})
            return
        self.send_json(200, {
            "fake_openai": True,
            "analysis_delay_seconds": self.server.analysis_delay,
            "summary_delay_seconds": self.server.summary_delay,
            "source_search_delay_seconds": self.server.search_delay,
            "source_profile": "synthetic_primary_no_counter_evidence",
            "source_configured": self.server.sources is not None,
        })

    def do_POST(self):
        if self.path != "/v1/responses":
            self.send_json(404, {"error": "not_found"})
            return
        try:
            self.connection.settimeout(15)
            body = json.loads(self.read_body())
            properties = body["text"]["format"]["schema"]["properties"]
            if "assets" in properties:
                if self.server.sources is None:
                    print(json.dumps({"operation": "source_search", "status": 503,
                                      "error": "missing_source_base_url"}), flush=True)
                    self.send_json(503, {"error": "missing_source_base_url"})
                    return
                value, citations = search_output(body, self.server.sources)
                delay = self.server.search_delay
                output = [{"type": "web_search_call", "status": "completed"}]
                operation = "source_search"
            elif "impacts" in properties:
                value, citations = analysis_output(body)
                delay = self.server.analysis_delay
                output = [{"type": "web_search_call", "status": "completed"}]
                operation = "analysis"
            elif "impact" in properties and "priority" in properties:
                value = {
                    "impact": "부하테스트를 위해 생성한 가상 분석이에요. 실제 투자 판단의 근거로 사용할 수 없어요.",
                    "priority": "실제 정보는 별도로 확인해야 해요.",
                }
                citations = []
                delay = self.server.summary_delay
                output = []
                operation = "summary"
            else:
                raise ValueError("unsupported_schema")
        except (ValueError, KeyError, TypeError, StopIteration, AttributeError, IndexError):
            print(json.dumps({"operation": "request", "status": 400,
                              "error": "unsupported_portfolio_request"}), flush=True)
            self.send_json(400, {"error": "unsupported_portfolio_request"})
            return
        time.sleep(delay)
        output.append({"type": "message", "role": "assistant", "content": [{
            "type": "output_text", "text": json.dumps(value, ensure_ascii=False),
            "annotations": citations,
        }]})
        try:
            self.send_json(200, {"id": "resp_fake_" + uuid.uuid4().hex,
                                 "status": "completed", "output": output})
            print(json.dumps({"operation": operation, "delay_seconds": delay}), flush=True)
        except (BrokenPipeError, ConnectionResetError):
            pass


def public_source_url(value):
    try:
        parsed = urlsplit(value)
    except ValueError as error:
        raise argparse.ArgumentTypeError("잘못된 기사 주소입니다.") from error
    if (parsed.scheme not in ("http", "https") or not parsed.hostname
            or parsed.username or parsed.password or parsed.query or parsed.fragment
            or parsed.path not in ("", "/")):
        raise argparse.ArgumentTypeError("기사 주소는 경로·인증정보 없는 공개 HTTP(S) origin이어야 합니다.")
    try:
        address = ipaddress.ip_address(parsed.hostname)
    except ValueError:
        address = None
    if (address is not None and not address.is_global) or parsed.hostname.lower() == "localhost":
        raise argparse.ArgumentTypeError("백엔드 원문 검증은 사설·루프백 주소를 차단합니다. 공개 기사 주소가 필요합니다.")
    try:
        parsed.port
    except ValueError as error:
        raise argparse.ArgumentTypeError("잘못된 기사 포트입니다.") from error
    return value.rstrip("/")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__, epilog=
        "AI API는 127.0.0.1에만 바인딩합니다. 기사 전용 포트를 공개 주소에 연결하세요. "
        "예: --source-host 0.0.0.0 --source-base-url http://PUBLIC_IP:9100. "
        "검색은 기본 지연 0초, 분석·설명은 기존 지연을 적용합니다. "
        "원문은 고정 합성 자료이므로 실제 AI 품질이나 UPDATED 비율을 측정하지 않습니다.")
    parser.add_argument("--port", type=int, default=9099)
    parser.add_argument("--analysis-delay", type=float, default=40)
    parser.add_argument("--summary-delay", type=float, default=5)
    parser.add_argument("--search-delay", type=float, default=0)
    parser.add_argument("--source-host", default="127.0.0.1", choices=["127.0.0.1", "0.0.0.0"])
    parser.add_argument("--source-port", type=int, default=9100)
    parser.add_argument("--source-base-url", type=public_source_url,
                        help="백엔드에서 접근할 공개 기사 origin. /articles/ 경로를 기사 포트로 연결해야 합니다.")
    args = parser.parse_args()
    if any(not math.isfinite(n) or n < 0 for n in (args.analysis_delay, args.summary_delay, args.search_delay)):
        parser.error("지연 시간은 0 이상의 유한한 숫자여야 합니다.")
    sources = Sources(args.source_base_url) if args.source_base_url else None
    source_server = None
    if sources:
        source_server = ThreadingHTTPServer((args.source_host, args.source_port), SourceHandler)
        source_server.sources = sources
    try:
        server = ThreadingHTTPServer(("127.0.0.1", args.port), Handler)
    except OSError:
        if source_server:
            source_server.server_close()
        raise
    server.sources = sources
    server.analysis_delay = args.analysis_delay
    server.summary_delay = args.summary_delay
    server.search_delay = args.search_delay
    if source_server:
        threading.Thread(target=source_server.serve_forever, daemon=True).start()
    print("Fake OpenAI listening on 127.0.0.1:" + str(server.server_port), flush=True)
    if source_server:
        print("Synthetic articles listening on " + args.source_host + ":" + str(source_server.server_port), flush=True)
    else:
        print("Legacy mode: async analysis requires --source-base-url and a reachable article listener.", flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()
        if source_server:
            source_server.shutdown()
            source_server.server_close()
