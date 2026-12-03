// Runs the session list filter behind a launcher, in front of a fake agent:
//
//   node test/session-list-filter.cjs
//
// SessionListFilterTest covers more, but needs the Gradle build and with it an IDE. This
// needs node alone, so CI can run it on Windows, where signals do not exist and the launcher
// stays in front of the filter as a `cmd.exe` of its own. The real ACP package is left out:
// its pinned version would have to be written down in one more place.
'use strict'

const assert = require('node:assert')
const { spawn } = require('node:child_process')
const fs = require('node:fs')
const os = require('node:os')
const path = require('node:path')

const windows = process.platform === 'win32'
const TIMEOUT_MS = 15000
const FILTER = path.join(__dirname, '../src/main/resources/dev/vanssa/claudeacp/session-list-filter.cjs')

// Stands in for npx: a process between the filter and the agent. `crash` ends it early.
const FAKE_NPX = `
const { spawn } = require('node:child_process')
const agent = spawn(process.execPath, [process.argv[2], process.ppid, process.pid], { stdio: 'inherit' })
agent.on('exit', (code) => process.exit(code))
if (process.argv[3] === 'crash') agent.on('spawn', () => process.exit(3))
`

// Answers the handshake as the package does to Air, then names every process in the chain.
const FAKE_AGENT = `
const pids = [...process.argv.slice(2).map(Number), process.pid]
const result = {
  protocolVersion: 1,
  agentCapabilities: { sessionCapabilities: { list: {}, resume: {} } },
  _meta: { jetbrains: { air: { version: 1, capabilities: ['diffPatch', 'sessionIndex'] } } },
}
process.stdin.on('data', (data) => {
  if (String(data).includes('quit')) process.exit(7)
  console.log(JSON.stringify({ jsonrpc: '2.0', id: 1, result }))
  console.log(JSON.stringify({ pids }))
})
process.stdin.on('end', () => process.exit(0))
`

// A space in the path, as in many Windows user names.
const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'session list filter '))

/**
 * The same form as `AgentLauncher` writes. A copy, because building the real one takes an IDE:
 * change it together with `windowsLauncher` there.
 */
function writeLauncher() {
  const write = (name, content) => {
    fs.writeFileSync(path.join(dir, name), content, { mode: 0o755 })
    return path.join(dir, name)
  }
  const command = [process.execPath, FILTER, write('npx.cjs', FAKE_NPX), write('agent.cjs', FAKE_AGENT)]
  const escape = (value) => value.replaceAll('%', '%%')
  return windows
    ? write(
        'agent.cmd',
        '@echo off\r\n' +
          `set "PATH=${escape(path.dirname(process.execPath))};%PATH%"\r\n` +
          `${command.map((part) => `"${escape(part)}"`).join(' ')} %*\r\n`,
      )
    : write('agent', `#!/bin/sh\nexec ${command.map((part) => `'${part}'`).join(' ')} "$@"\n`)
}

function start(launcher, ...args) {
  const options = { stdio: ['pipe', 'pipe', 'inherit'] }
  // Node refuses to start a .cmd by itself; Windows runs one through cmd.exe for the IDE too.
  const child = windows
    ? spawn('cmd.exe', ['/d', '/s', '/c', `""${launcher}" ${args.join(' ')}"`], { ...options, windowsVerbatimArguments: true })
    : spawn(launcher, args, options)
  child.exited = new Promise((resolve) => child.on('exit', (code) => resolve(code)))
  child.stdin.on('error', () => {})
  return child
}

function within(promise, what) {
  let timer
  const timeout = new Promise((_, reject) => {
    timer = setTimeout(() => reject(new Error(`Timed out: ${what}`)), TIMEOUT_MS)
  })
  return Promise.race([promise, timeout]).finally(() => clearTimeout(timer))
}

/** The answer to `initialize` and the message after it. */
async function handshake(child) {
  const lines = new Promise((resolve) => {
    let output = ''
    child.stdout.on('data', (data) => {
      output += data
      if (output.split('\n').length > 2) resolve(output.split('\n'))
    })
  })
  child.stdin.write('initialize\n')
  const [response, next] = await within(lines, 'the agent did not answer')
  return { result: JSON.parse(response).result, pids: JSON.parse(next).pids }
}

function isAlive(pid) {
  try {
    process.kill(pid, 0)
    return true
  } catch {
    return false
  }
}

async function assertAllGone(pids) {
  const deadline = Date.now() + TIMEOUT_MS
  while (pids.some(isAlive) && Date.now() < deadline) await new Promise((resolve) => setTimeout(resolve, 100))
  assert.deepStrictEqual(pids.filter(isAlive), [], `left running, of filter, npx and agent ${pids}`)
}

const checks = {
  async 'Air is not offered the session list'(launcher) {
    const child = start(launcher)
    const { result, pids } = await handshake(child)
    assert.deepStrictEqual(result.agentCapabilities.sessionCapabilities, { resume: {} })
    assert.deepStrictEqual(result._meta.jetbrains.air.capabilities, ['diffPatch'])
    child.stdin.end()
    assert.strictEqual(await within(child.exited, 'the launcher outlived its stdin'), 0)
    await assertAllGone(pids)
  },

  async 'the exit code passes through'(launcher) {
    const child = start(launcher)
    child.stdin.write('quit\n')
    assert.strictEqual(await within(child.exited, 'the launcher did not exit'), 7)
  },

  async 'a failed start is reported although the agent is still running'(launcher) {
    const child = start(launcher, 'crash')
    try {
      assert.strictEqual(await within(child.exited, 'the launcher waits for the agent'), 3)
    } finally {
      child.stdin.end()
    }
  },

  /** What the IDE does to stop an agent: it ends the launcher and closes the pipes. */
  async 'nothing is left running after a stop'(launcher) {
    const child = start(launcher)
    const { pids } = await handshake(child)
    child.kill()
    child.stdin.destroy()
    child.stdout.destroy()
    await within(child.exited, 'the launcher did not stop')
    await assertAllGone(pids)
  },
}

async function main() {
  const launcher = writeLauncher()
  for (const [name, check] of Object.entries(checks)) {
    try {
      await check(launcher)
      console.log(`ok    ${name}`)
    } catch (error) {
      console.log(`FAIL  ${name}\n      ${error.message}`)
      process.exitCode = 1
    }
  }
  fs.rmSync(dir, { recursive: true, force: true, maxRetries: 10 })
  // A failed check may leave a child behind, which would keep this process waiting for it.
  process.exit()
}

main()
