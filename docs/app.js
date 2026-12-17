import {videoPage, address, parse, localSource, request, transfer} from './engine.js'

const $ = id => document.getElementById(id)
const direct = !!window.showSaveFilePicker
const max = 128 * 1024 ** 2
const formats = {mp4:'video/mp4',m4v:'video/mp4',webm:'video/webm',mp3:'audio/mpeg',m4a:'audio/mp4',aac:'audio/aac',ogg:'audio/ogg',wav:'audio/wav',flac:'audio/flac',ts:'video/mp2t',mov:'video/quicktime',mkv:'video/x-matroska'}
const mb = bytes => (bytes/1048576).toFixed(2)+' MiB'
let disk = false, plan, variants, controller, objectURL, localResolve
$('limit').textContent = direct
  ? '저장 창에서 위치를 선택하세요. 받는 즉시 파일에 기록해요.'
  : '이 브라우저에서는 최대 128 MiB를 메모리에 모은 뒤 저장해요. 큰 단일 파일은 원본 열기를 사용하세요. 모바일은 공유 메뉴에서 파일에 저장을 선택할 수 있어요.'

function reset() {
  if (objectURL) URL.revokeObjectURL(objectURL)
  objectURL = plan = variants = localResolve = null
  for (const id of ['options','save','original','meter','page']) $(id).hidden = true
  $('save').removeAttribute('href')
  $('original').removeAttribute('href')
  $('status').textContent = ''
  $('go').hidden = false
  $('go').textContent = '파일 확인'
  $('name').disabled = true
  $('quality').replaceChildren()
}
function mode(local) {
  reset()
  disk = local
  $('online').setAttribute('aria-pressed',!disk)
  $('local').setAttribute('aria-pressed',disk)
  $('remote').hidden = disk
  $('disk').hidden = !disk
  $('url').disabled = disk
  $('files').required = disk
}
$('online').onclick = () => mode(false)
$('local').onclick = () => mode(true)
$('files').onchange = reset
$('url').oninput = () => {
  reset()
  $('pc').removeAttribute('href')
  let video
  try { video = videoPage($('url').value.trim()) } catch { return }
  if (!video) return
  $('page').hidden = false
  $('go').hidden = true
  const android = /Android/i.test(navigator.userAgent)
  const mobile = android || /iPhone|iPad|iPod/.test(navigator.userAgent) ||
    (navigator.platform === 'MacIntel' && navigator.maxTouchPoints > 1)
  $('site').textContent = video.site + ' 영상 링크를 확인했어요.'
  $('pc').hidden = $('setup').hidden = mobile
  $('share').hidden = !android
  $('share').textContent = navigator.share ? '앱으로 공유' : '영상 주소 복사'
  $('guide').textContent = android
    ? '공유 메뉴에서 StreamShelf를 선택하고 앱에서 다운로드를 시작하세요. 앱이 없다면 아래에서 설치하세요.'
    : mobile ? '이 기기에서는 직접 파일과 M3U8 주소만 저장할 수 있어요.'
    : 'PC 연결 파일을 먼저 실행하세요. 새 탭에서 저장을 확인하면 다운로드가 시작돼요.'
  $('setup').open = false
  if (android) {
    $('original').href = 'https://github.com/sihoo7005/StreamShelf/releases/latest'
    $('original').textContent = 'Android 앱 받기 ↗'
    $('original').hidden = false
  }
  $('pc').href = 'http://127.0.0.1:17843/#' + encodeURIComponent(video.url)
  $('share').onclick = async () => {
    try {
      if (navigator.share) await navigator.share({text:video.url})
      else {
        await navigator.clipboard.writeText(video.url)
        $('status').textContent = 'StreamShelf 앱에 붙여넣으세요.'
      }
    }
    catch (e) { if (e.name !== 'AbortError') $('status').textContent = '주소를 복사해 StreamShelf에 붙여넣으세요.' }
  }
}
$('clear').onclick = () => { $('form').reset(); reset() }
$('example').onclick = () => {
  mode(false)
  $('url').value = new URL('sample/example.m3u8',location.href).href
  $('form').requestSubmit()
}
$('cancel').onclick = () => controller?.abort()

async function playlist(source,signal) {
  const remote = typeof source === 'string'
  const r = remote ? await request(source,signal) : source
  const stream = remote ? r.body : r.stream()
  const reader = stream.getReader(), chunks = []
  let size = 0
  try {
    for (;;) {
      const {done,value} = await reader.read()
      if (done) break
      size += value.length
      if (size > 4*1024**2) throw Error('재생목록이 4 MiB를 넘어요.')
      chunks.push(value)
    }
  } finally { await reader.cancel().catch(()=>{}) }
  return parse(await new Blob(chunks).text(), remote ? s => address(s,r.url) : localResolve)
}

function show(p) {
  if (p.variants) throw Error('중첩된 화질 목록은 지원하지 않아요.')
  plan = p
  $('ext').textContent = '.'+p.ext
  $('options').hidden = false
  $('name').disabled = false
  $('quality').hidden = $('qLabel').hidden = !variants
  $('info').textContent = (p.seconds ? Math.round(p.seconds)+'초 · '+(p.parts.length-(p.ext==='mp4'?1:0))+'개 조각' : '단일 파일')+
    ' · '+(direct?'디스크에 바로 저장':'최대 128 MiB')
  $('go').textContent = direct ? '저장 위치 선택' : '저장 준비'
  $('go').hidden = false
}

async function inspect(signal) {
  let p, name
  if (disk) {
    const files = [...$('files').files]
    const lists = files.filter(f => /\.m3u8$/i.test(f.name))
    if (lists.length !== 1) throw Error('미디어 재생목록 하나와 그 조각을 함께 선택하세요.')
    localResolve = localSource(files)
    name = lists[0].name
    p = await playlist(lists[0],signal)
  } else {
    const src = address($('url').value.trim())
    const u = new URL(src)
    name = decodeURIComponent(u.pathname.split('/').pop())
    const ext = name.split('.').pop().toLowerCase()
    if (ext === 'm3u8') p = await playlist(src,signal)
    else {
      if (!Object.hasOwn(formats,ext)) throw Error('시청 페이지는 처리할 수 없어요. 확장자가 있는 영상·오디오 파일 또는 M3U8 주소를 입력하세요.')
      p = {ext,parts:[src]}
      $('original').textContent = '원본 열기 ↗'
      $('original').href = src
      $('original').hidden = false
    }
  }
  $('name').value = name.replace(/\.[^.]+$/,'').slice(0,100) || 'StreamShelf'
  if (p.variants) {
    variants = p.variants
    variants.forEach(({height,rate},i) => $('quality').add(new Option(
      (height ? height+'p' : '화질 '+(i+1)) + (rate ? ' · '+Math.round(rate/1000)+' kbps' : ''),i)))
    p = await playlist(variants[0].uri,signal)
  }
  signal.throwIfAborted()
  show(p)
}

async function save(signal) {
  const filename = ($('name').value.replace(/[\\/:*?"<>|\x00-\x1f\u202a-\u202e]/g,'_').trim() || 'StreamShelf')+'.'+plan.ext
  const chunks = []
  let size = 0
  const sink = direct ? await (await window.showSaveFilePicker({suggestedName:filename})).createWritable() : {
    write(chunk) {
      size += chunk.length
      if (size > max) throw Error('128 MiB를 넘었어요. PC용 Chrome 또는 Edge에서 다시 시도하세요.')
      chunks.push(chunk)
    }
  }
  const bar = document.querySelector('progress')
  bar.removeAttribute('value')
  $('stats').textContent = '연결 중…'
  $('meter').hidden = false
  let last = 0
  try {
    const bytes = await transfer(plan.parts,sink,signal,(bytes,i,fraction,total) => {
      if (!direct && total > max) throw Error('128 MiB를 넘어요. 원본 열기 또는 PC용 Chrome을 이용하세요.')
      if (performance.now()-last < 160 && fraction !== 1) return
      last = performance.now()
      const n = plan.parts.length
      if (n>1 || fraction) bar.value = (i+fraction)/n
      $('stats').textContent = mb(bytes)+(n>1?' · '+(i+1)+' / '+n: total?' / '+mb(total):'')
    })
    $('cancel').disabled = true
    if (direct) await sink.close()
    else {
      objectURL = URL.createObjectURL(new Blob(chunks,{type:formats[plan.ext]}))
      $('save').href = objectURL
      $('save').download = filename
      $('save').hidden = false
    }
    $('stats').textContent = mb(bytes)+(direct?' · 저장 완료':' · 준비 완료. 아래 버튼으로 저장하세요.')
    $('go').hidden = true
  } catch (err) {
    if (direct) await sink.abort().catch(()=>{})
    throw err
  }
}

async function run(task) {
  if (controller) return
  controller = new AbortController()
  const fields = ['online','local','url','files','example','clear','quality','name','go']
  fields.forEach(id => $(id).disabled = true)
  $('cancel').hidden = $('cancel').disabled = false
  $('status').textContent = ''
  try {
    await task(controller.signal)
  } catch (e) {
    const cancelled = controller.signal.aborted || e.name === 'AbortError'
    controller.abort()
    if (!plan) reset()
    $('meter').hidden = true
    $('status').textContent = cancelled ? '작업을 취소했어요.' : e instanceof TypeError ?
      '파일을 읽지 못했어요. 네트워크 연결과 원본 서버의 브라우저 읽기 허용(CORS)을 확인하세요.' : e.message
  } finally {
    fields.forEach(id => $(id).disabled = false)
    $('name').disabled = $('options').hidden
    $('url').disabled = disk
    $('cancel').hidden = true
    controller = null
  }
}
$('quality').onchange = () => {
  $('save').hidden = $('meter').hidden = $('go').hidden = true
  if (objectURL) URL.revokeObjectURL(objectURL)
  plan = null
  $('info').textContent = ''
  run(async signal => show(await playlist(variants[$('quality').selectedIndex].uri,signal)))
}
$('name').oninput = () => { if (objectURL) $('save').download = ($('name').value.trim() || 'StreamShelf') + '.' + plan.ext }
$('form').onsubmit = e => { e.preventDefault(); if ($('page').hidden && !$('go').hidden) run(plan ? save : inspect) }
