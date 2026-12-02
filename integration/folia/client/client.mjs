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
  keepAlive: true,
  checkTimeoutInterval: 30_000
})

let input
let selfEntityId
let respawnRequested = false
let playerLoadedSent = false
let position = { x: 0, y: 0, z: 0, yaw: 0, pitch: 0 }
let teleportConfirmCount = 0
let loginPacketCount = 0
const keepAliveReplies = new Map()

client.on('packet', (packet, metadata) => {
  if (client.state !== 'play' && loginPacketCount < 40) {
    loginPacketCount++
    send({
      type: 'login_packet',
      name: metadata?.name ?? null,
      state: client.state,
      ...(metadata?.name === 'disconnect' ? { packet } : {})
    })
  }
})

const writePacket = client.write.bind(client)
client.write = (name, packet) => {
  const result = writePacket(name, packet)
  if (name === 'keep_alive') {
    const id = String(packet.keepAliveId)
    const count = (keepAliveReplies.get(id) ?? 0) + 1
    keepAliveReplies.set(id, count)
    send({ type: 'keepalive_reply_sent', username, id, count })
  }
  return result
}
client.on('keep_alive', packet => {
  const id = String(packet.keepAliveId)
  send({ type: 'keepalive_request_observed', username, id, replyCount: keepAliveReplies.get(id) ?? 0 })
})

function hasFlag(flags, name, bit) {
  if (Array.isArray(flags)) return flags.includes(name)
  if (flags instanceof Set) return flags.has(name)
  if (flags && typeof flags === 'object') return flags[name] === true
  if (Number.isInteger(flags)) return (flags & (1 << bit)) !== 0
  return false
}

function resolvePosition(packet) {
  const flags = packet.flags
  const relative = name => hasFlag(flags, name, ({ x: 0, y: 1, z: 2, yaw: 3, pitch: 4 })[name])
  position = {
    x: relative('x') ? position.x + packet.x : packet.x,
    y: relative('y') ? position.y + packet.y : packet.y,
    z: relative('z') ? position.z + packet.z : packet.z,
    yaw: relative('yaw') ? position.yaw + packet.yaw : packet.yaw,
    pitch: relative('pitch') ? position.pitch + packet.pitch : packet.pitch
  }
  return { ...position }
}

function sendMovement(command) {
  const destination = {
    x: Number(command.x),
    y: Number(command.y),
    z: Number(command.z)
  }
  if (!Object.values(destination).every(Number.isFinite)) {
    throw new Error('movement requires finite x, y, and z coordinates')
  }
  client.write('position', {
    ...destination,
    flags: {
      onGround: command.onGround === true,
      hasHorizontalCollision: command.hasHorizontalCollision === true
    }
  })
  position = { ...position, ...destination }
  send({ type: 'movement_sent', username, ...destination, onGround: command.onGround === true })
}

client.on('login', packet => {
  if (Number.isInteger(packet.entityId)) selfEntityId = packet.entityId
  send({ type: 'login', username, entityId: selfEntityId ?? null })
})

client.on('position', packet => {
  try {
    const resolved = resolvePosition(packet)
    const confirmation = {
      teleportId: packet.teleportId,
      x: resolved.x,
      y: resolved.y,
      z: resolved.z,
      yRot: resolved.yaw,
      xRot: resolved.pitch
    }
    client.write('teleport_confirm', confirmation)
    teleportConfirmCount++
    send({
      type: 'teleport_confirmed',
      username,
      ...confirmation,
      flags: packet.flags,
      confirmationNumber: teleportConfirmCount
    })
    if (!playerLoadedSent) {
      client.write('player_loaded', {})
      playerLoadedSent = true
      send({ type: 'player_loaded', username })
    }
  } catch (error) {
    send({ type: 'error', message: `teleport confirmation failed: ${error.message}` })
  }
})

client.on('death_combat_event', packet => {
  if (selfEntityId === undefined || packet.playerId !== selfEntityId || respawnRequested) return
  respawnRequested = true
  try {
    client.write('client_command', { actionId: 0 })
    send({ type: 'respawn_requested', username, playerId: packet.playerId })
  } catch (error) {
    send({ type: 'error', message: `respawn request failed: ${error.message}` })
  }
})

client.on('respawn', () => {
  respawnRequested = false
  send({ type: 'respawned', username })
})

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
  } else if (command.action === 'move') {
    try {
      sendMovement(command)
    } catch (error) {
      send({ type: 'error', message: `movement send failed: ${error.message}` })
    }
  } else if (command.action === 'start-gliding') {
    try {
      if (!Number.isInteger(selfEntityId)) throw new Error('player entity ID is not available')
      client.write('entity_action', { entityId: selfEntityId, actionId: 6, jumpBoost: 0 })
      send({ type: 'gliding_requested', username })
    } catch (error) {
      send({ type: 'error', message: `gliding request failed: ${error.message}` })
    }
  } else if (command.action === 'quit') {
    client.end('integration test complete')
  } else {
    send({ type: 'error', message: 'unsupported controller action' })
  }
})

process.on('SIGTERM', () => client.end('controller shutdown'))
