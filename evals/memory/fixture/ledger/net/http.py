import json
import urllib.parse
import urllib.request


class Response:
    def __init__(self, status, content):
        self.status, self.content = status, content

    def json_or(self, default):
        return json.loads(self.content) if self.content else default


class Client:
    base = "https://fx.example"

    def get(self, path, params=None):
        url = self.base + path + ("?" + urllib.parse.urlencode(params) if params else "")
        with urllib.request.urlopen(url, timeout=10) as r:
            return Response(r.status, r.read())


client = Client()
