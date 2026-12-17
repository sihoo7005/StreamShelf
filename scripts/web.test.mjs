import test from 'node:test'
import assert from 'node:assert/strict'
import {readFile,readdir} from 'node:fs/promises'
import {address,parse,localSource,transfer} from '../docs/engine.js'
const dir=new URL('../docs/sample/',import.meta.url)
const files=await Promise.all((await readdir(dir)).map(async name=>new File([await readFile(new URL(name,dir))],name)))
const local=localSource(files)
const text=await local('example.m3u8').text()
const signal=new AbortController().signal
test('join real fMP4 in playlist order',async()=>{
  const p=parse(text,local)
  assert.equal(p.seconds,4)
  const chunks=[]
  const n=await transfer(p.parts,{write:c=>chunks.push(c)},signal,()=>{})
  assert.equal(n,Buffer.concat(chunks).length)
  assert.deepEqual(Buffer.concat(chunks),Buffer.concat(await Promise.all(['init.mp4','example0.m4s','example1.m4s'].map(name=>readFile(new URL(name,dir))))))
})
test('reject protected, incomplete, live and missing sources',()=>{
  for(const bad of ['#EXT-X-KEY:METHOD=AES-128','#EXT-X-DISCONTINUITY','#EXT-X-BYTERANGE:1','#EXTINF:5,'])
    assert.throws(()=>parse(text+'\n'+bad,local))
  assert.throws(()=>parse(text.replace('#EXT-X-ENDLIST',''),local))
  assert.throws(()=>parse(text.replace('init.mp4','missing.mp4'),local))
  assert.throws(()=>address('javascript:void(0)'))
})
test('sort resolutions and resolve relative paths',()=>{
  const p=parse('#EXTM3U\n#EXT-X-STREAM-INF:RESOLUTION=640x360\nsmall\n#EXT-X-STREAM-INF:RESOLUTION=1280x720\n../large',s=>address(s,'https://example.org/path/master'))
  assert.equal(p.variants[0].uri,'https://example.org/large')
})
test('stop before next write',async()=>{
  const c=new AbortController()
  let count=0
  await assert.rejects(transfer(files,{write(){count++;c.abort()}},c.signal,()=>{}),{name:'AbortError'})
  assert.equal(count,1)
})
