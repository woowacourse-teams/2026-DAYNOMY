"""Only synthetic HTTP fixtures; never reads account files or server configuration."""
import argparse
import contextlib
import http.client
import importlib.util
import io
import json
from pathlib import Path
import threading
import unittest
from unittest.mock import patch

spec = importlib.util.spec_from_file_location('fake_openai', Path(__file__).resolve().parents[1] / 'fake-openai.py')
fake = importlib.util.module_from_spec(spec)
spec.loader.exec_module(fake)


def request(kind='sources', name='가상종목'):
    if kind == 'sources':
        schema = {'assets': {'type': 'array'}}
    elif kind == 'summary':
        schema = {'impact': {'type': 'string'}, 'priority': {'type': 'string'}}
    else:
        properties = {'expectedReaction': {}, 'evidence': {'items': {'properties': {'reference': {}}}}}
        schema = {'impacts': {'type': 'array', 'items': {'anyOf': [{'properties': properties}]}}}
    return {'input': [{'role': 'user', 'content': json.dumps({'assets': [{'assetName': name}]})}],
            'text': {'format': {'name': 'portfolio_sources', 'schema': {'properties': schema}}}}


def output(response):
    return json.loads(response['output'][-1]['content'][0]['text'])


class FakeOpenAiTest(unittest.TestCase):
    def setUp(self):
        self.logs = io.StringIO()
        self.capture = contextlib.redirect_stdout(self.logs)
        self.capture.__enter__()
        self.sources = fake.Sources('http://fixture.example')
        self.api = fake.ThreadingHTTPServer(('127.0.0.1', 0), fake.Handler)
        self.api.sources = self.sources
        self.api.analysis_delay, self.api.summary_delay, self.api.search_delay = 40, 5, 0
        self.articles = fake.ThreadingHTTPServer(('127.0.0.1', 0), fake.SourceHandler)
        self.articles.sources = self.sources
        for server in (self.api, self.articles):
            threading.Thread(target=server.serve_forever, daemon=True).start()
        self.sleep = patch.object(fake.time, 'sleep').start()

    def tearDown(self):
        for server in (self.api, self.articles):
            server.shutdown()
            server.server_close()
        patch.stopall()
        self.capture.__exit__(None, None, None)

    def post(self, body, chunked=False):
        raw = json.dumps(body).encode()
        with contextlib.closing(http.client.HTTPConnection('127.0.0.1', self.api.server_port, timeout=3)) as conn:
            data = iter([raw[:23], raw[23:]]) if chunked else raw
            conn.request('POST', '/v1/responses', body=data, encode_chunked=chunked,
                         headers={'Content-Type': 'application/json', 'Authorization': 'Bearer synthetic-secret'})
            response = conn.getresponse()
            return response.status, json.loads(response.read())

    def test_search_serves_readable_escaped_dated_article_and_stable_refresh(self):
        body = request(name='가상종목<script>')
        status, response = self.post(body, chunked=True)
        self.assertEqual(status, 200)
        asset = output(response)['assets'][0]
        url = asset['urls'][0]
        self.assertIsNone(asset['alternativeUrl'])
        self.assertEqual(output(self.post(body)[1]), output(response))
        self.assertEqual(response['output'][0]['status'], 'completed')
        self.assertEqual(response['output'][-1]['content'][0]['annotations'][0]['url'], url)
        with contextlib.closing(http.client.HTTPConnection('127.0.0.1', self.articles.server_port, timeout=3)) as conn:
            conn.request('GET', url.removeprefix(self.sources.base_url))
            article = conn.getresponse()
            self.assertEqual(article.status, 200)
            text = article.read().decode()
            self.assertIn(self.sources.day, text)
            self.assertIn('가상종목&lt;script&gt;', text)
            self.assertNotIn('<script>', text)
        self.sleep.assert_called_with(0)

    def test_analysis_uses_asset_specific_reference_without_invented_urls_or_dates(self):
        body = request('analysis')
        body['input'].append({'role': 'user', 'content': json.dumps({
            'assets': [{'assetName': '가상종목', 'sourceUrls': ['http://fixture.example/articles/a']}],
            'sources': [{'url': 'http://fixture.example/articles/other', 'quotes': {'1': '다른 종목이에요.'}},
                        {'url': 'http://fixture.example/articles/a', 'quotes': {'7': '가상종목의 가상 자료예요.'}}]})})
        status, response = self.post(body)
        self.assertEqual(status, 200)
        impact = output(response)['impacts'][0]
        self.assertEqual(impact['evidence'], [{'reference': 7, 'occurredOn': None}])
        self.assertNotIn('sourceUrls', impact)
        self.sleep.assert_called_with(40)
        del body['text']['format']['schema']['properties']['impacts']['items']['anyOf'][0]['properties']['expectedReaction']
        self.assertNotIn('expectedReaction', output(self.post(body)[1])['impacts'][0])

    def test_risk_search_is_explicitly_empty_but_primary_is_not(self):
        body = request()
        body['text']['format']['name'] = 'portfolio_risk_sources'
        status, response = self.post(body)
        self.assertEqual(status, 200)
        self.assertEqual(output(response)['assets'][0]['urls'], [])
        self.assertEqual(response['output'][0]['type'], 'web_search_call')

    def test_summary_and_legacy_analysis_keep_delays_and_response_shapes(self):
        status, response = self.post(request('summary'))
        self.assertEqual(status, 200)
        self.assertEqual(set(output(response)), {'impact', 'priority'})
        self.sleep.assert_called_with(5)
        for kind in ('object', 'array'):
            body = request('analysis')
            body['text']['format']['schema']['properties']['impacts'] = {'type': kind}
            status, response = self.post(body)
            self.assertEqual(status, 200)
            impacts = output(response)['impacts']
            impact = impacts[0] if kind == 'array' else impacts['가상종목']
            self.assertIn('sourceUrls', impact)
            self.sleep.assert_called_with(40)

    def test_invalid_requests_fail_without_logging_body_names_or_credentials(self):
        for body in ({}, [], request('analysis')):
            self.assertEqual(self.post(body)[0], 400)
        logs = self.logs.getvalue()
        self.assertIn('unsupported_portfolio_request', logs)
        self.assertNotIn('synthetic-secret', logs)
        self.assertNotIn('가상종목', logs)

    def test_missing_source_setup_fails_clearly_without_breaking_legacy_summary(self):
        self.api.sources = None
        status, body = self.post(request())
        self.assertEqual((status, body), (503, {'error': 'missing_source_base_url'}))
        self.assertEqual(self.post(request('summary'))[0], 200)

    def test_article_listener_has_no_api_or_file_access(self):
        with contextlib.closing(http.client.HTTPConnection('127.0.0.1', self.articles.server_port, timeout=3)) as conn:
            for path in ('/v1/responses', '/../../etc/passwd', '/articles/missing'):
                conn.request('GET', path)
                response = conn.getresponse()
                self.assertEqual(response.status, 404)
                self.assertEqual(response.read(), b'')
            conn.request('POST', '/v1/responses', body=b'{}')
            self.assertEqual(conn.getresponse().status, 501)


class PublicOriginTest(unittest.TestCase):
    def test_rejects_nonpublic_literals_credentials_and_non_origin_urls(self):
        for origin in ('http://127.0.0.1:9100', 'http://10.0.0.1', 'http://[::1]',
                       'http://localhost', 'http://user:pass@example.com', 'file:///tmp/test',
                       'https://example.com/path', 'https://example.com/?token=x',
                       'https://example.com/#x'):
            with self.subTest(origin=origin), self.assertRaises(argparse.ArgumentTypeError):
                fake.public_source_url(origin)
        self.assertEqual(fake.public_source_url('https://fixture.example/'), 'https://fixture.example')


if __name__ == '__main__':
    unittest.main()
