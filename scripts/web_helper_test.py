import http.client
import sys
import tempfile
import threading
from functools import partial
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from unittest.mock import patch

docs = Path(__file__).resolve().parents[1] / 'docs'
sys.path.insert(0,str(docs))
import streamshelf as app

def serve(handler):
    server = ThreadingHTTPServer(('127.0.0.1',0),handler)
    threading.Thread(target=server.serve_forever,daemon=True).start()
    return server

with tempfile.TemporaryDirectory() as folder, serve(app.Local) as helper, serve(
        partial(SimpleHTTPRequestHandler,directory=str(docs))) as media:
    app.OUT = Path(folder)
    app.HOST = '127.0.0.1:' + str(helper.server_port)
    source = f'http://127.0.0.1:{media.server_port}/sample/example.m3u8'
    headers = {'Origin':'http://'+app.HOST,'X-StreamShelf':app.TOKEN}
    def post(link,h):
        client = http.client.HTTPConnection(app.HOST,timeout=15)
        client.request('POST','/save',body=link,headers=h)
        response = client.getresponse()
        return response.status,response.read().decode()
    url = 'https://ci.me/@user/vods/123'
    assert post(url,{})[0] == 403
    assert post(url,dict(headers,Origin='https://example.org'))[0] == 403
    assert post('https://ci.me.example/vods/1',headers)[0] == 400
    with patch.object(app,'cime',return_value=source):
        code,body = post(url,headers)
        print(code,body)
        assert '저장 완료' in body and next(app.OUT.glob('*.mp4')).stat().st_size > 30000
