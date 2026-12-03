// Starts the agent and hides its session list from Air.
//
//   node session-list-filter.cjs <npx-cli.js> <npx arguments…>
//
// Air lists Claude Code sessions from ~/.claude itself and asks this agent for the same
// ones, without merging the two. The package has no switch for its list, but Air only asks
// an agent that advertises one, so the capability is taken out of the `initialize` response.
'use strict'

const { spawn } = require('node:child_process')

const AIR_LIST_CAPABILITIES = ['sessionIndex', 'sessionBatchGet', 'sessionListSubscribe']
const NEWLINE = 0x0a
const LAST_OUTPUT_MS = 2000

const args = process.argv.slice(2)
// The login button's `--cli auth login` is interactive: it needs the real terminal.
const interactive = args.includes('--cli')

// stdin is inherited, not piped: the agent exits when the IDE closes it, and that has to
// keep working when this process was killed and can no longer pass anything on.
const child = spawn(process.execPath, args, { stdio: ['inherit', interactive ? 'inherit' : 'pipe', 'inherit'] })

// The launcher used to `exec` the agent, so the IDE's signals reached it directly.
// A terminal sends Ctrl+C to the whole group, the agent included: there it is only survived.
for (const signal of ['SIGTERM', 'SIGINT', 'SIGHUP']) {
  process.on(signal, () => {
    if (!(interactive && signal === 'SIGINT')) child.kill(signal)
  })
}

child.on('error', (error) => {
  console.error(`Could not start the agent: ${error.message}`)
  process.exitCode = 1
})

// npx can be gone while the agent it started still runs and holds the output open. The
// launcher used to be gone with npx, and the IDE waits for that before it reports anything.
child.on('exit', (code, signal) => {
  if (signal) {
    process.removeAllListeners(signal)
    process.kill(process.pid, signal)
    return
  }
  process.exitCode = code
  // The last of the output, such as the reason for a crash, may still be on its way.
  // Closed rather than `process.exit()`, which can cut off what is being written.
  setTimeout(() => child.stdout?.destroy(), LAST_OUTPUT_MS).unref()
})

if (!interactive) filterInitialize(child.stdout, process.stdout)

/** Copies `from` to `to`, reading lines only until the `initialize` response has passed. */
function filterInitialize(from, to) {
  // The IDE closed its end: closing ours lets the agent see the same broken pipe.
  to.on('error', () => from.destroy())

  let pending = Buffer.alloc(0)
  const onData = (chunk) => {
    pending = Buffer.concat([pending, chunk])
    let end
    while ((end = pending.indexOf(NEWLINE)) !== -1) {
      const line = pending.subarray(0, end + 1)
      pending = pending.subarray(end + 1)
      const response = initializeResponse(line)
      to.write(response && hideSessionList(response.result) ? JSON.stringify(response) + '\n' : line)
      if (response) {
        from.off('data', onData)
        from.off('close', onClose)
        if (pending.length > 0) to.write(pending)
        from.pipe(to)
        return
      }
    }
  }
  // Not `end`: that one is missing when the output is closed from this side.
  const onClose = () => to.write(pending)
  from.on('data', onData)
  from.on('close', onClose)
}

/** The parsed message when `line` is the response to `initialize`, the only one with a protocol version. */
function initializeResponse(line) {
  try {
    const message = JSON.parse(line.toString('utf8'))
    return message?.result?.protocolVersion === undefined ? null : message
  } catch {
    return null
  }
}

/**
 * Whether anything was removed. The agent answers with `_meta.jetbrains.air` only to Air;
 * AI Assistant has no other source for its chat history, so it keeps the list.
 */
function hideSessionList(result) {
  const air = result._meta?.jetbrains?.air
  if (!air) return false
  delete result.agentCapabilities?.sessionCapabilities?.list
  if (Array.isArray(air.capabilities)) {
    air.capabilities = air.capabilities.filter((name) => !AIR_LIST_CAPABILITIES.includes(name))
  }
  return true
}
