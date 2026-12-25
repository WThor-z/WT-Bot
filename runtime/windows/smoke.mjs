// Run with the packaged Windows node.exe. No network model or real profile.
import assert from 'node:assert/strict'
import { spawn, spawnSync } from 'node:child_process'
import { randomUUID } from 'node:crypto'
import { mkdtempSync, rmSync, readFileSync } from 'node:fs'
import { dirname, join } from 'node:path'
import { setTimeout as sleep } from 'node:timers/promises'
import { once } from 'node:events'

assert.equal(process.platform, 'win32')
const bin = dirname(process.execPath)
const exe = join(bin, 'wtbot-runtime.exe')
const env = { WTBOT_TEST_FAUX: '1' }
for (const k of ['SystemRoot', 'USERPROFILE', 'LOCALAPPDATA', 'TEMP', 'TMP', 'PATH']) {
  if (process.env[k]) env[k] = process.env[k]
}
const root = mkdtempSync(join(env.LOCALAPPDATA, 'WT-Bot test-'))
const args = ['--data-dir', root, 'serve', '--node', process.execPath,
  '--worker', join(bin,'worker','dist','index.js'), '--listen', '127.0.0.1:0', '--idle-seconds','2']

async function run(check) {
  const child = spawn(exe, args, {cwd: bin, env, windowsHide: true, stdio: ['pipe','pipe','inherit']})
  const exited = once(child, 'exit')
  const timer = setTimeout(() => child.kill(), 45000)
  const stream = child.stdout[Symbol.asyncIterator]()
  let pending = Buffer.alloc(0)
  async function read(n) {
    while (pending.length < n) {
      const {done, value} = await stream.next()
      assert.ok(!done, 'Runtime stopped early')
      pending = Buffer.concat([pending,value])
    }
    const chunk = pending.subarray(0,n)
    pending = pending.subarray(n)
    return chunk
  }
  async function rpc(command, fields = {}) {
    const payload = Buffer.from(JSON.stringify({command,...fields}))
    const len = Buffer.alloc(4)
    len.writeUInt32BE(payload.length)
    child.stdin.write(Buffer.concat([len,payload]))
    const size = (await read(4)).readUInt32BE()
    assert.ok(size > 0 && size < 1024 * 1024)
    const result = JSON.parse(await read(size))
    assert.equal(result.error, undefined)
    return result.data
  }
  try {
    await check(rpc)
  } finally {
    child.stdin.end()
    try { assert.equal((await exited)[0],0) } finally { clearTimeout(timer) }
  }
}

try {
  const key = 'synthetic-private-test-key'
  const profile = {revision:'', providers:[{id:'wt:test',apiKey:key,models:[]}]}
  function store(write) {
    const result = spawnSync(exe, ['--data-dir', root, 'model-store', ...(write ? ['--write'] : [])],
      {cwd:bin, env, input:write ? JSON.stringify(profile) : '', encoding:'utf8', timeout:10000, windowsHide:true})
    assert.equal(result.status, 0, result.stderr)
    return JSON.parse(result.stdout)
  }
  const saved = store(true)
  assert.ok(saved.revision)
  assert.ok(!readFileSync(join(root,'model-library.bin')).includes(key))
  assert.deepEqual(store(false), saved)
  assert.equal(saved.providers[0].apiKey, key)
  const bot = 'sample'
  const text = '你好，Windows'
  let id
  await run(async rpc => {
    assert.equal((await rpc('status')).workerPid, null)
    const second = spawnSync(exe, args, {cwd:bin,env,stdio:'ignore',timeout:5000,windowsHide:true})
    assert.ok(!second.error && second.status !== 0, 'expected exclusive ownership')
    const invite = await rpc('pair', {host:'127.0.0.1',manageBots:true})
    assert.ok(invite.startsWith('wtbot'))
    await rpc('create',{bot, provider:'faux', model:'faux-1',instructions:''})
    id = (await rpc('send',{bot, text,requestId:randomUUID(),device:'desktop'})).workId
    for (let i=0; i<100; i++) {
      const work = await rpc('get',{id})
      if (work.state === 'done') break
      await sleep(200)
    }
    assert.equal((await rpc('get',{id})).reply?.text, '收到：'+text)
    for(let i=0;i<50 && (await rpc('status')).workerPid !== null;i++) await sleep(200)
    assert.equal((await rpc('status')).workerPid,null)
  })
  await run(async rpc => {
    const history = await rpc('history',{bot,limit:2})
    assert.equal(history[0].workId,id)
    assert.equal(history[0].reply.text,'收到：'+text)
  })
  console.log('Windows smoke passed: exclusive lock, pair, reply, idle exit, restart, history')
} finally {
  rmSync(root,{recursive:true,maxRetries:5,retryDelay:200})
}
