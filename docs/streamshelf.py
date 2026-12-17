"""StreamShelf local helper. Run with Python 3.10+ and yt-dlp[default]."""
import json
import re
import secrets
import shutil
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlsplit

from yt_dlp import YoutubeDL
from yt_dlp.networking import Request

HOST = '127.0.0.1:17843'
OUT = Path.home() / 'Downloads' / 'StreamShelf'
LOCK = threading.Lock()
TOKEN = secrets.token_hex(24)
LINK = re.compile(r'https://(?:www\.youtube\.com/watch\?v=[\w-]{11}|chzzk\.naver\.com/video/[0-9]{1,16}|ci\.me/(?:@[a-zA-Z0-9_%.-]+/)?(vods|clips)/([0-9]{1,16}))', re.ASCII)
PAGE = """<!doctype html><html lang="ko"><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>StreamShelf · PC 저장</title>
<style>body{background:#101619;color:#eee;font:16px/1.7 system-ui;margin:12vh auto;padding:20px;max-width:520px;overflow-wrap:anywhere}button{width:100%;background:#a8f5ce;border:none;border-radius:14px;padding:15px;font:inherit;color:#12392f}button:disabled{opacity:.55}p{color:#acbabc}</style>
<h2>StreamShelf · PC 저장</h2>
<div id="link"></div>
<p>이 주소가 맞는지 확인하세요. 사용자 폴더의 Downloads/StreamShelf에 저장합니다.</p>
<button id="start" disabled>이 영상 저장</button><p role="status" id="state"></p>
<script nonce="TOKEN">
const url = decodeURIComponent(location.hash.slice(1))
history.replaceState(null,'','/')
const button = document.querySelector('#start'), statusLine = document.querySelector('#state')
document.querySelector('#link').textContent = url || 'StreamShelf 웹에서 영상 링크를 입력하세요.'
button.disabled = !url
button.onclick = async () => {
  button.disabled = true
  statusLine.textContent = '영상 정보를 확인하는 중…'
  try {
    const res = await fetch('/save',{method:'POST',headers:{'X-StreamShelf':'TOKEN'},body:url})
    if (!res.ok) { statusLine.textContent = await res.text(); return }
    const reader = res.body.pipeThrough(new TextDecoderStream()).getReader()
    let text = ''
    while (true) {
      const {value,done} = await reader.read()
      if (done) break
      text = (text+value).slice(-512)
      statusLine.textContent = text.trim().split('\\n').pop()
    }
  } catch { statusLine.textContent = '연결이 끊겼어요. PC 터미널을 확인하세요.' }
  finally { button.disabled = false }
}
</script></html>""".replace('TOKEN', TOKEN)


def cime(ydl, kind, number):
    video = kind == 'vods'
    body = {'type': 'VIDEO' if video else 'CLIP', 'videoId' if video else 'clipId': number}
    api = 'https://ci.me/api/app/'
    endpoint = 'videos' if video else 'clips'
    with ydl.urlopen(api + endpoint + '/' + number) as res:
        meta = json.load(res)
    data = meta.get('data') or {}
    if meta.get('code') != 200 or any(data.get(k) for k in ('isPrivate','isAdult','isSubscriberOnly','drm')):
        raise ValueError('공개 영상만 지원합니다.')
    playback = data.get('playback') or {}
    stream = (video and playback.get('file')) or playback.get('url') or data.get('playbackUrl')
    uri = urlsplit(stream or '')
    if (uri.scheme != 'https' or not (uri.hostname or '').endswith('.ci.me') or
            uri.port not in (443,None) or uri.username is not None or
            not uri.path.lower().endswith(('.mp4','.m3u8'))):
        raise ValueError('지원하는 공개 미디어 파일이 없습니다.')
    if uri.hostname == 'streaming.cf.ci.me':
        req = Request(api+'streams/sign-cookie', data=json.dumps(body).encode(),
                      headers={'Content-Type':'application/json'})
        with ydl.urlopen(req) as response:
            response.read()
    return stream


def download(url, update):
    match = LINK.fullmatch(url)
    if not match:
        raise ValueError('지원하지 않는 주소입니다.')
    previous = -1

    def progress(info):
        nonlocal previous
        if info['status'] == 'finished':
            update('파일을 정리하고 있어요.')
            return
        count = info.get('downloaded_bytes') or 0
        total = info.get('total_bytes') or info.get('total_bytes_estimate')
        mb = count // 1048576
        if mb != previous:
            previous = mb
            update(f'{mb} MiB 수신' + (f' · {100*count/total:.1f}%' if total else ''))

    out = '%(title).100s [%(id)s].%(ext)s'
    if match[1]:
        out = 'ci.me-' + match[1] + '-' + match[2] + '.%(ext)s'
    opts = dict(paths={'home':str(OUT)}, outtmpl=out, noplaylist=True, overwrites=False,
                progress_hooks=[progress], concurrent_fragment_downloads=5, skip_unavailable_fragments=False,
                noprogress=True,
                match_filter=lambda info, **kw: '제한된 영상' if info.get('is_live') or
                info.get('has_drm') or (info.get('age_limit') or 0) >= 18 else None)
    if not shutil.which('ffmpeg'):
        opts['format'] = 'best'
    with YoutubeDL(opts) as ydl:
        source = cime(ydl,*match.groups()) if match[1] else url
        info = ydl.extract_info(source, download=True)
        if not info or not info.get('requested_downloads'):
            raise ValueError('저장할 수 없는 영상입니다.')
    update('저장 완료 · Downloads/StreamShelf 폴더를 확인하세요.')


class Local(BaseHTTPRequestHandler):
    def reply(self, code, msg, mime='text/plain'):
        self.send_response(code)
        self.send_header('Content-Type', mime+'; charset=utf-8')
        self.send_header('Cache-Control','no-store')
        self.send_header('Referrer-Policy','no-referrer')
        self.send_header('Content-Security-Policy', f"default-src 'none'; script-src 'nonce-{TOKEN}'; style-src 'unsafe-inline'; connect-src 'self'; frame-ancestors 'none'")
        self.end_headers()
        self.wfile.write(msg.encode())

    def do_GET(self):
        if self.path != '/' or self.headers.get('Host') != HOST:
            return self.reply(404,'')
        self.reply(200,PAGE,'text/html')

    def do_POST(self):
        if (self.path != '/save' or self.headers.get('Host') != HOST or
                self.headers.get('Origin') != 'http://'+HOST or
                self.headers.get('X-StreamShelf') != TOKEN):
            return self.reply(403,'연결 파일을 다시 열어 주세요.')
        size = self.headers.get('Content-Length','')
        if not re.fullmatch('[0-9]{1,4}',size) or not 1 <= int(size) <= 2048:
            return self.reply(400,'주소 길이를 확인하세요.')
        url = self.rfile.read(int(size)).decode('utf8','replace')
        if not LINK.fullmatch(url):
            return self.reply(400,'지원하지 않는 영상 주소입니다.')
        if not LOCK.acquire(False):
            return self.reply(409,'다른 파일을 저장 중이에요.')
        try:
            self.reply(200,'영상 정보를 확인하는 중…\n')
            def update(msg):
                self.wfile.write((msg+'\n').encode())
            try:
                download(url,update)
            except Exception as error:
                print(type(error).__name__, flush=True)
                update('저장 실패 · 공개 영상인지 확인하고 PC 터미널을 확인하세요.')
        finally:
            LOCK.release()


if __name__ == '__main__':
    with ThreadingHTTPServer(('127.0.0.1',17843),Local) as server:
        print('StreamShelf 준비 완료 · 웹에서 PC 저장을 누르세요. 종료는 Ctrl+C')
        server.serve_forever()
