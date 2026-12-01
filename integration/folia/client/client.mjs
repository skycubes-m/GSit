import minecraftProtocol from 'minecraft-protocol'
import readline from 'node:readline'

const { createClient } = minecraftProtocol
const [host, rawPort, username] = process.argv.slice(2)
const port = Number(rawPort)

function send(value) {
  process.stdout.write(`${JSON.stringify(value)}\n`)
}

if (!host || !Number.isInteger(port) || !username) {
  throw new Error('client requires host, port, and username')
}

const client = createClient({
  host,
  port,
  username,
  auth: 'offline',
  version: '26.3',
  hideErrors: false,
  checkTimeoutInterval: 2_000
})

let input
let respawnRequested = false
client.on('login', () => send({ type: 'login', username }))
client.on('keep_alive', packet => {
  try {
    client.write('keep_alive', packet)
  } catch (error) {
    send({ type: 'error', message: `keep-alive response failed: ${error.message}` })
  }
})
client.on('game_state_change', packet => {
  if (packet.reason !== 'no_respawn_block_available' && packet.reason !== 0) return
  if (respawnRequested) return
  respawnRequested = true
  try {
    client.write('client_command', { actionId: 0 })
    send({ type: 'respawn_requested', username })
  } catch (error) {
    send({ type: 'error', message: `respawn request failed: ${error.message}` })
  }
})
client.on('respawn', () => { respawnRequested = false })
client.on('error', error => send({ type: 'error', message: error.message }))
client.on('end', reason => {
  send({ type: 'end', reason: String(reason ?? '') })
  input?.close()
  process.stdin.pause()
})

input = readline.createInterface({ input: process.stdin, crlfDelay: Infinity })
input.on('line', line => {
  let command
  try {
    command = JSON.parse(line)
  } catch (error) {
    send({ type: 'error', message: `invalid controller message: ${error.message}` })
    return
  }

  if (command.action === 'chat' && typeof command.text === 'string') {
    try {
      client.chat(command.text)
      send({ type: 'sent', text: command.text })
    } catch (error) {
      send({ type: 'error', message: `chat send failed: ${error.message}` })
    }
  } else if (command.action === 'quit') {
    client.end('integration test complete')
  } else {
    send({ type: 'error', message: 'unsupported controller action' })
  }
})

process.on('SIGTERM', () => client.end('controller shutdown'))
