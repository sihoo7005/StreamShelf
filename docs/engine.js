// StreamShelf CimeHls.kt adapted for browser streams.
export function address(input, base) {
  let u
  try { u = new URL(input, base) } catch { throw Error('올바른 파일 주소를 입력하세요.') }
  if (u.protocol !== 'https:' && !(u.protocol === 'http:' && ['localhost','127.0.0.1'].includes(u.hostname)))
    throw Error('HTTPS 주소를 사용하세요.')
  if (u.username || u.password) throw Error('계정 정보가 포함된 주소는 사용할 수 없어요.')
  return u.href
}

function attrs(line) {
  return Object.fromEntries([...line.matchAll(/([A-Z][A-Z0-9-]*)=("[^"]*"|[^,]+)/g)]
    .map(([,key,val]) => [key,val.replace(/^"|"$/g,'')]))
}

export function parse(text, resolve) {
  const lines = text.split(/\r?\n/).map(l => l.trim()).filter(Boolean)
  if (lines.shift() !== '#EXTM3U') throw Error('올바른 M3U8 재생목록이 아니에요.')
  const variants = [], parts = []
  let init, duration, variant, seconds = 0
  for (const line of lines) {
    if (/^#EXT-X-(SESSION-)?KEY:/.test(line) && attrs(line).METHOD !== 'NONE')
      throw Error('암호화된 영상은 지원하지 않아요.')
    if (/^#EXT-X-(BYTERANGE|PART:|DISCONTINUITY|I-FRAMES-ONLY|GAP|DEFINE)/.test(line))
      throw Error('이 재생목록의 분할 방식은 지원하지 않아요.')
    if (line.startsWith('#EXT-X-STREAM-INF:')) {
      variant = attrs(line)
      if (variant.AUDIO) throw Error('오디오가 별도로 구성된 목록은 지원하지 않아요.')
    } else if (line.startsWith('#EXT-X-MAP:')) {
      const a = attrs(line)
      if (init || parts.length || !a.URI || a.BYTERANGE) throw Error('초기화 조각을 확인할 수 없어요.')
      init = resolve(a.URI)
    } else if (line.startsWith('#EXTINF:')) {
      if (duration) throw Error('영상 조각 주소가 누락됐어요.')
      duration = Number(line.slice(8).split(',')[0])
      if (!(duration > 0 && Number.isFinite(duration))) throw Error('조각 길이가 올바르지 않아요.')
    } else if (!line.startsWith('#')) {
      if (variant) {
        const height = Number(variant.RESOLUTION?.split('x')[1]) || 0
        variants.push({height, rate:Number(variant['AVERAGE-BANDWIDTH'] || variant.BANDWIDTH) || 0, uri:resolve(line)})
        variant = null
      } else {
        if (!duration) throw Error('조각 시간 정보가 없어요.')
        seconds += duration
        parts.push(resolve(line))
        duration = null
      }
    }
  }
  if (duration || variant || (variants.length && parts.length)) throw Error('불완전한 재생목록이에요.')
  if (variants.length) return {variants:variants.sort((a,b) => b.height-a.height || b.rate-a.rate)}
  if (!parts.length || !lines.includes('#EXT-X-ENDLIST')) throw Error('종료된 영상의 재생목록만 지원해요.')
  if (init) parts.unshift(init)
  return {parts, seconds, ext:init ? 'mp4' : 'ts'}
}

export function localSource(files) {
  const map = new Map()
  for (const file of files) {
    if (map.has(file.name)) throw Error('이름이 같은 파일이 있어요. 한 영상의 파일만 선택하세요.')
    map.set(file.name,file)
  }
  return path => {
    const name = decodeURIComponent(path.split(/[?#]/)[0].split('/').pop())
    if (!map.has(name)) throw Error('함께 선택해야 하는 파일이 빠졌어요. ' + name)
    return map.get(name)
  }
}

export async function request(url, signal) {
  const r = await fetch(url,{signal,credentials:'omit',referrerPolicy:'no-referrer',cache:'no-store'})
  if (!r.ok) throw Error('서버가 요청을 거부했어요. HTTP ' + r.status)
  if (/html|json|xml/i.test(r.headers.get('content-type') || '')) {
    await r.body?.cancel()
    throw Error('영상 페이지 대신 파일 또는 M3U8 주소가 필요해요.')
  }
  return r
}

// Keep at most five requests open. Write in playlist order with backpressure.
export async function transfer(parts, sink, signal, report) {
  const pending = []
  let bytes = 0, next = 0
  const open = async part => {
    if (typeof part !== 'string') return {body:part.stream(),size:part.size}
    const r = await request(part,signal)
    return {body:r.body,size:r.headers.get('content-encoding') ? 0 : Number(r.headers.get('content-length'))}
  }
  for (let i=0; i<parts.length; i++) {
    signal.throwIfAborted()
    while (next < parts.length && pending.length < 5)
      pending.push(open(parts[next++]).catch(error => ({error})))
    const {body,size,error} = await pending.shift()
    if (error) throw error
    if (!body) throw Error('빈 파일이에요.')
    const reader = body.getReader()
    let count = 0
    try {
      for (;;) {
        signal.throwIfAborted()
        const {done,value} = await reader.read()
        if (done) break
        signal.throwIfAborted()
        await sink.write(value)
        bytes += value.length
        count += value.length
        report(bytes, i, size ? Math.min(1,count/size) : 0, size)
      }
    } finally { await reader.cancel().catch(()=>{}) }
    if (!count || (size && count !== size)) throw Error('일부 데이터가 누락됐어요. 다시 시도하세요.')
    report(bytes,i,1,size)
  }
  signal.throwIfAborted()
  return bytes
}

// Only pass individual video IDs to another app. Drop tracking and playlist fields.
export function videoPage(input) {
  const u = new URL(address(input))
  if (u.port || u.protocol !== 'https:') return
  const host = u.hostname.replace(/^(www|m)\./,'')
  const path = u.pathname.replace(/\/$/,'')
  if (host === 'youtube.com' || host === 'youtu.be') {
    const id = host === 'youtu.be' ? path.slice(1) : path === '/watch' ?
      u.searchParams.get('v') : path.match(/^\/(?:shorts|live|embed)\/([^/]+)$/)?.[1]
    if (/^[\w-]{11}$/.test(id || '')) return {site:'유튜브', url:'https://www.youtube.com/watch?v='+id}
  }
  if (host === 'chzzk.naver.com' && /^\/video\/\d{1,16}$/.test(path))
    return {site:'치지직',url:'https://chzzk.naver.com'+path}
  if (host === 'ci.me' && /^\/(?:@[^/]+\/)?(?:vods|clips)\/\d{1,16}$/.test(path))
    return {site:'씨미',url:'https://ci.me'+path}
}
