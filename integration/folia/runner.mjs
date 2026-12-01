import { createHash, randomBytes } from 'node:crypto'
import { spawn, execFileSync } from 'node:child_process'
import { createConnection } from 'node:net'
import { createReadStream, createWriteStream } from 'node:fs'
import { copyFile, mkdir, mkdtemp, readFile, rm, writeFile } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { dirname, join, resolve } from 'node:path'
import { pipeline } from 'node:stream/promises'
import { fileURLToPath } from 'node:url'
import readline from 'node:readline'

const scriptDir = dirname(fileURLToPath(import.meta.url))
const repositoryRoot = resolve(scriptDir, '../..')
const config = JSON.parse(await readFile(join(scriptDir, 'versions.json'), 'utf8'))
const timeoutMs = 12_000
const pollMs = 150
let temporaryRoot
let clientRuntimeDirectory
let interrupted = false
const containers = new Set()
const results = []

process.on('SIGINT', () => { interrupted = true })
process.on('SIGTERM', () => { interrupted = true })

function parseArguments(args) {
  const parsed = { buildOnly: false, acceptEula: false, platform: 'both' }
  for (let index = 0; index < args.length; index++) {
    switch (args[index]) {
      case '--build-only':
        parsed.buildOnly = true
        break
      case '--accept-eula':
        parsed.acceptEula = true
        break
      case '--platform':
        parsed.platform = args[++index]
        if (!['paper', 'folia', 'both'].includes(parsed.platform)) {
          throw new Error('--platform must be paper, folia, or both')
        }
        break
      case '--help':
        parsed.help = true
        break
      default:
        throw new Error(`unknown argument: ${args[index]}`)
    }
  }
  if (parsed.buildOnly && parsed.acceptEula) {
    throw new Error('--build-only cannot be combined with --accept-eula')
  }
  return parsed
}

function printHelp() {
  process.stdout.write('Usage: run.sh --build-only | --accept-eula [--platform paper|folia|both]\n')
  process.stdout.write('Server artifacts are downloaded only after the explicit EULA flag is supplied.\n')
}

function run(command, args, options = {}) {
  const output = execFileSync(command, args, {
    cwd: options.cwd ?? repositoryRoot,
    encoding: options.encoding ?? 'utf8',
    stdio: options.stdio ?? ['ignore', 'pipe', 'pipe'],
    timeout: options.timeout ?? 120_000,
    env: process.env
  })
  return typeof output === 'string' ? output.trim() : ''
}

async function buildArtifacts() {
  process.stdout.write('Building GSit...\n')
  run('./gradlew', ['build'], { stdio: 'inherit', timeout: 900_000 })
  const gsitJar = join(repositoryRoot, 'build/libs/GSit-3.8.0.jar')
  process.stdout.write('Building the disposable server probe...\n')
  run('./gradlew', ['-p', join(scriptDir, 'probe'), 'build', `-PgsitJar=${gsitJar}`], {
    stdio: 'inherit',
    timeout: 600_000
  })
  const probeJar = join(scriptDir, 'probe/build/libs/gsit-folia-probe.jar')
  return { gsitJar, probeJar }
}

async function sha256(path) {
  const hash = createHash('sha256')
  for await (const chunk of createReadStream(path)) hash.update(chunk)
  return hash.digest('hex')
}

async function downloadArtifact(server, destination) {
  const response = await fetch(server.url, { signal: AbortSignal.timeout(90_000) })
  if (!response.ok || !response.body) {
    throw new Error(`artifact download failed (${response.status} ${response.statusText})`)
  }
  await pipeline(response.body, createWriteStream(destination, { flags: 'wx' }))
  const actual = await sha256(destination)
  if (actual !== server.sha256) {
    throw new Error(`SHA-256 mismatch for ${server.artifact}: expected ${server.sha256}, received ${actual}`)
  }
  return destination
}

function parseJsonFromRcon(text, description) {
  const source = text.replaceAll('\u0000', '').trim()
  for (let start = source.indexOf('{'); start >= 0; start = source.indexOf('{', start + 1)) {
    let depth = 0
    let inString = false
    let escaped = false
    for (let index = start; index < source.length; index++) {
      const character = source[index]
      if (inString) {
        if (escaped) escaped = false
        else if (character === '\\') escaped = true
        else if (character === '"') inString = false
        continue
      }
      if (character === '"') inString = true
      else if (character === '{') depth++
      else if (character === '}' && --depth === 0) {
        try {
          return JSON.parse(source.slice(start, index + 1))
        } catch {
          break
        }
      }
    }
  }
  throw new Error(`${description} returned no JSON object: ${source.slice(0, 300)}`)
}

class RconClient {
  constructor(socket) {
    this.socket = socket
    this.buffer = Buffer.alloc(0)
    this.packets = []
    this.pending = []
    this.nextRequestId = 1
    socket.on('data', data => this.accept(data))
    socket.on('error', error => this.fail(error))
    socket.on('close', () => this.fail(new Error('RCON connection closed')))
  }

  static async connect(host, port, password) {
    const socket = createConnection({ host, port })
    const rcon = new RconClient(socket)
    await new Promise((resolvePromise, rejectPromise) => {
      socket.once('connect', resolvePromise)
      socket.once('error', rejectPromise)
      socket.setTimeout(2_000, () => rejectPromise(new Error('RCON connect timed out')))
    })
    socket.setTimeout(0)
    const packet = await rcon.sendPacket(3, password, true)
    if (packet.requestId < 0) {
      socket.destroy()
      throw new Error('RCON authentication rejected')
    }
    return rcon
  }

  accept(data) {
    this.buffer = Buffer.concat([this.buffer, data])
    while (this.buffer.length >= 4) {
      const size = this.buffer.readInt32LE(0)
      if (size < 10 || size > 1_048_576) {
        this.fail(new Error(`invalid RCON packet length: ${size}`))
        return
      }
      if (this.buffer.length < size + 4) return
      const packet = this.buffer.subarray(4, size + 4)
      this.buffer = this.buffer.subarray(size + 4)
      const decoded = {
        requestId: packet.readInt32LE(0),
        type: packet.readInt32LE(4),
        body: packet.subarray(8, packet.length - 1).toString('utf8')
      }
      const pendingIndex = this.pending.findIndex(item => item.accept(decoded))
      if (pendingIndex >= 0) this.pending.splice(pendingIndex, 1)
      else this.packets.push(decoded)
    }
  }

  fail(error) {
    for (const waiter of this.pending.splice(0)) waiter.reject(error)
  }

  sendPacket(type, body, acceptAnyId = false) {
    const requestId = this.nextRequestId++
    const content = Buffer.from(body, 'utf8')
    const size = 4 + 4 + content.length + 2
    const packet = Buffer.alloc(size + 4)
    packet.writeInt32LE(size, 0)
    packet.writeInt32LE(requestId, 4)
    packet.writeInt32LE(type, 8)
    content.copy(packet, 12)
    packet.writeInt8(0, packet.length - 2)
    packet.writeInt8(0, packet.length - 1)

    return new Promise((resolvePromise, rejectPromise) => {
      const timer = setTimeout(() => {
        this.pending = this.pending.filter(waiter => waiter !== waiterRef)
        rejectPromise(new Error('RCON response timed out'))
      }, 4_000)
      const waiterRef = {
        accept: decoded => {
          if (!acceptAnyId && decoded.requestId !== requestId) return false
          clearTimeout(timer)
          resolvePromise(decoded)
          return true
        },
        reject: error => {
          clearTimeout(timer)
          rejectPromise(error)
        }
      }
      this.pending.push(waiterRef)
      for (let index = 0; index < this.packets.length; index++) {
        if (waiterRef.accept(this.packets[index])) {
          this.packets.splice(index, 1)
          this.pending = this.pending.filter(waiter => waiter !== waiterRef)
          break
        }
      }
      this.socket.write(packet, error => {
        if (error) waiterRef.reject(error)
      })
    })
  }

  async command(command) {
    const packet = await this.sendPacket(2, command)
    return packet.body
  }

  close() {
    this.socket.destroy()
  }
}

function waitFor(description, predicate, durationMs = timeoutMs) {
  const deadline = Date.now() + durationMs
  return new Promise((resolvePromise, rejectPromise) => {
    const poll = async () => {
      try {
        if (interrupted) throw new Error('interrupted by signal')
        const value = await predicate()
        if (value) return resolvePromise(value)
        if (Date.now() >= deadline) return rejectPromise(new Error(`timed out waiting for ${description}`))
        setTimeout(poll, pollMs)
      } catch (error) {
        rejectPromise(error)
      }
    }
    poll()
  })
}

class ProtocolClient {
  constructor(username, address) {
    this.username = username
    this.events = []
    this.process = spawn(process.execPath, [join(clientRuntimeDirectory, 'client.mjs'), address.host, String(address.port), username], {
      cwd: clientRuntimeDirectory,
      stdio: ['pipe', 'pipe', 'pipe'],
      env: process.env
    })
    this.lines = readline.createInterface({ input: this.process.stdout, crlfDelay: Infinity })
    this.lines.on('line', line => {
      try {
        const event = JSON.parse(line)
        this.events.push(event)
      } catch (error) {
        this.events.push({ type: 'error', message: `client emitted invalid JSON: ${error.message}` })
      }
    })
    this.stderr = ''
    this.process.stderr.on('data', chunk => {
      this.stderr = (this.stderr + chunk.toString()).slice(-8_000)
    })
    this.closed = new Promise(resolvePromise => {
      this.process.once('close', (code, signal) => resolvePromise({ code, signal }))
    })
  }

  async waitForEvent(type, durationMs = 30_000) {
    return waitFor(`${this.username} protocol ${type}`, () => {
      const error = this.events.find(event => event.type === 'error')
      if (error) throw new Error(`${this.username} client error: ${error.message}\n${this.stderr}`)
      return this.events.find(event => event.type === type)
    }, durationMs)
  }

  async chat(text) {
    if (this.process.exitCode !== null) throw new Error(`${this.username} protocol client has exited`)
    const before = this.events.length
    this.process.stdin.write(`${JSON.stringify({ action: 'chat', text })}\n`)
    await waitFor(`${this.username} sending ${text}`, () => {
      const error = this.events.slice(before).find(event => event.type === 'error')
      if (error) throw new Error(`${this.username} chat send failed: ${error.message}`)
      return this.events.slice(before).find(event => event.type === 'sent' && event.text === text)
    }, 5_000)
  }

  async quit() {
    if (this.process.exitCode !== null) return
    this.process.stdin.write('{"action":"quit"}\n')
    const closed = await Promise.race([
      this.closed,
      new Promise((_, rejectPromise) => setTimeout(() => rejectPromise(new Error(`${this.username} disconnect timed out`)), 8_000))
    ])
    if (closed.code !== 0 && closed.signal === null) {
      throw new Error(`${this.username} protocol client exited with ${closed.code}\n${this.stderr}`)
    }
  }
}

function eventMatches(events, type, subject) {
  return events.some(event => event.type === type && event.subject === subject)
}

function countTree(tree) {
  if (!tree || typeof tree !== 'object') return 0
  return 1 + (Array.isArray(tree.passengers) ? tree.passengers.reduce((sum, passenger) => sum + countTree(passenger), 0) : 0)
}

function treeContainsUuid(tree, uuid) {
  if (!tree || typeof tree !== 'object') return false
  if (tree.uuid === uuid) return true
  return Array.isArray(tree.passengers) && tree.passengers.some(passenger => treeContainsUuid(passenger, uuid))
}

async function executePlatform(platform, jars) {
  const server = config.servers[platform]
  const serverDirectory = join(temporaryRoot, `${platform}-${randomBytes(4).toString('hex')}`)
  await mkdir(join(serverDirectory, 'plugins'), { recursive: true })
  const serverJar = await downloadArtifact(server, join(serverDirectory, server.artifact))
  await copyFile(jars.gsitJar, join(serverDirectory, 'plugins/GSit.jar'))
  await copyFile(jars.probeJar, join(serverDirectory, 'plugins/GSitFoliaProbe.jar'))
  const rconPassword = randomBytes(24).toString('hex')
  const configRoot = join(serverDirectory, 'config')
  if (platform === 'folia') await mkdir(configRoot, { recursive: true })
  await writeFile(join(serverDirectory, 'eula.txt'), 'eula=true\n', { mode: 0o600 })
  await writeFile(join(serverDirectory, 'server.properties'), [
    'server-port=25565',
    'server-ip=0.0.0.0',
    'online-mode=false',
    'enable-rcon=true',
    'rcon.port=25575',
    `rcon.password=${rconPassword}`,
    'max-players=4',
    'motd=Disposable GSit integration test',
    'level-name=world',
    'level-type=minecraft:flat',
    'spawn-protection=0',
    'view-distance=6',
    'simulation-distance=6',
    'allow-flight=true',
    'enable-command-block=false',
    'white-list=false'
  ].join('\n') + '\n', { mode: 0o600 })
  if (platform === 'folia') {
    await writeFile(join(configRoot, 'folia-global.yml'), 'threaded-regions:\n  threads: 2\n')
  }

  const containerName = `gsit-a0-${platform}-${randomBytes(4).toString('hex')}`
  const image = config.dockerJavaImage
  containers.add(containerName)
  run('docker', [
    'run', '--detach', '--name', containerName,
    '--publish', '127.0.0.1::25565/tcp',
    '--publish', '127.0.0.1::25575/tcp',
    '--mount', `type=bind,src=${serverDirectory},dst=/data`,
    '--workdir', '/data',
    '--env', 'JAVA_TOOL_OPTIONS=-XX:ActiveProcessorCount=4',
    image,
    'java', '-Xms1G', '-Xmx2G', '-jar', server.artifact, '--nogui'
  ], { timeout: 90_000 })

  let rcon
  let clients = new Map()
  const record = {
    platform,
    status: 'running',
    eulaAcceptedForTemporaryServer: true,
    server: {
      artifact: server.artifact,
      build: server.build,
      sourceCommit: server.sourceCommit,
      sha256: await sha256(serverJar)
    },
    assertions: [],
    skipped: [],
    diagnostics: { playerSamples: [], warnings: [] }
  }
  results.push(record)

  const command = async text => rcon.command(text)
  const probe = async text => parseJsonFromRcon(await command(`gsit-probe ${text}`), `gsit-probe ${text}`)
  const awaitProbeResult = async id => waitFor(`probe action ${id}`, async () => {
    const result = await probe(`result ${id}`)
    if (result.status === 'failed') throw new Error(`probe action ${id} failed: ${JSON.stringify(result)}`)
    return result.status === 'pending' || result.status === 'scheduled' ? null : result
  }, 15_000)

  const captureState = async name => {
    const id = `state${randomBytes(4).toString('hex')}`
    const accepted = await probe(`state ${id} ${name}`)
    if (accepted.status !== 'scheduled') throw new Error(`state request was not scheduled: ${JSON.stringify(accepted)}`)
    const state = await awaitProbeResult(id)
    if (state.status !== 'complete') throw new Error(`state request did not complete: ${JSON.stringify(state)}`)
    const sample = {
      player: name,
      pingMs: state.pingMs,
      thread: state.thread,
      threadId: state.threadId,
      ownedByCurrentRegion: state.ownedByCurrentRegion,
      location: state.location,
      passengerTreeEntityCount: countTree(state.passengerTree),
      passengerTree: state.passengerTree
    }
    const samples = record.diagnostics.playerSamples.filter(existing => existing.player === name)
    if (samples.length < 12) record.diagnostics.playerSamples.push(sample)
    else {
      const lastSampleIndex = record.diagnostics.playerSamples.findLastIndex(existing => existing.player === name)
      record.diagnostics.playerSamples[lastSampleIndex] = sample
    }
    return state
  }

  const capturePair = async (top, bottom) => {
    const id = `pair${randomBytes(4).toString('hex')}`
    const accepted = await probe(`pair-state ${id} ${top} ${bottom}`)
    if (accepted.status !== 'scheduled') throw new Error(`pair state request was not scheduled: ${JSON.stringify(accepted)}`)
    return awaitProbeResult(id)
  }

  const awaitEvent = async (type, subject, duration = timeoutMs) => waitFor(`${type} event for ${subject}`, async () => {
    const found = await probe('events')
    return eventMatches(found.events ?? [], type, subject) ? found.events.find(event => event.type === type && event.subject === subject) : null
  }, duration)

  const assertEvent = async (type, subject, details = undefined, duration = timeoutMs) => {
    const event = await awaitEvent(type, subject, duration)
    if (details) {
      for (const [field, expected] of Object.entries(details)) {
        if (event[field] !== expected) throw new Error(`${type} for ${subject} had ${field}=${event[field]}, expected ${expected}`)
      }
    }
    return event
  }

  const scheduleStateUntil = async (name, predicate, description, duration = 30_000) => waitFor(description, async () => {
    const state = await captureState(name)
    return predicate(state) ? state : null
  }, duration)

  const awaitPlayerSitChainCleared = async (topUuid, description) => scheduleStateUntil(
    'GSitA0Bob',
    state => !state.playerSitTracked
      && !treeContainsUuid(state.passengerTree, topUuid)
      && countTree(state.passengerTree) === 1,
    description,
    15_000
  )

  try {
    rcon = await waitFor(`${platform} server and probe readiness`, async () => {
      let candidate
      try {
        const hostPort = run('docker', ['port', containerName, '25575/tcp']).split('\n')[0]
        const rconPort = Number(hostPort.slice(hostPort.lastIndexOf(':') + 1))
        candidate = await RconClient.connect('127.0.0.1', rconPort, rconPassword)
        const status = parseJsonFromRcon(await candidate.command('gsit-probe status'), 'probe status')
        if (status.gsitEnabled) {
          const gamePortText = run('docker', ['port', containerName, '25565/tcp']).split('\n')[0]
          const gamePort = Number(gamePortText.slice(gamePortText.lastIndexOf(':') + 1))
          return { connection: candidate, address: { host: '127.0.0.1', port: gamePort } }
        }
        candidate.close()
        return null
      } catch {
        candidate?.close()
        return null
      }
    }, 180_000)
    const ready = rcon
    rcon = ready.connection
    const serverAddress = ready.address
    record.assertions.push('server booted with GSit and the test probe enabled')

    for (const username of ['GSitA0Alice', 'GSitA0Bob']) {
      const client = new ProtocolClient(username, serverAddress)
      clients.set(username, client)
      await client.waitForEvent('login')
    }
    await waitFor('both real player sessions to join', async () => {
      const sessionState = await probe('sessions')
      return ['GSitA0Alice', 'GSitA0Bob'].every(name => sessionState.players?.includes(name)) ? sessionState : null
    }, 30_000)
    for (const username of clients.keys()) await command(`op ${username}`)
    record.assertions.push('two offline protocol clients joined as real server players')

    await scheduleStateUntil('GSitA0Alice', state => state.onGround, 'Alice to reach a stable ground position')
    await command('tp GSitA0Bob 4096 80 0')
    await scheduleStateUntil('GSitA0Bob', state => state.onGround, 'Bob to reach the distant test location', 45_000)

    if (platform === 'folia') {
      const id = `regions${randomBytes(4).toString('hex')}`
      const accepted = await probe(`regions ${id} GSitA0Alice GSitA0Bob`)
      if (accepted.status !== 'scheduled') throw new Error(`region observation did not schedule: ${JSON.stringify(accepted)}`)
      const regions = await awaitProbeResult(id)
      if (!regions.ok) throw new Error(`Folia region ownership/concurrency assertion failed: ${JSON.stringify(regions)}`)
      record.diagnostics.regionObservation = regions
      record.assertions.push('distant player callbacks overlapped on distinct owned Folia tick threads')
    } else {
      record.skipped.push({ scenario: 'Folia region ownership/concurrency', reason: 'Paper has one shared server tick thread' })
    }

    await probe('reset')
    await Promise.all(['GSitA0Alice', 'GSitA0Bob'].map(username => clients.get(username).chat('/sit')))
    await Promise.all(['GSitA0Alice', 'GSitA0Bob'].map(username => assertEvent('sit_start', username)))
    const seatedStates = await Promise.all(['GSitA0Alice', 'GSitA0Bob'].map(captureState))
    for (const state of seatedStates) {
      if (!state.vehicle || !state.vehiclePassengerCheck) throw new Error(`seat vehicle/passenger assertion failed: ${JSON.stringify(state)}`)
    }
    await Promise.all(['GSitA0Alice', 'GSitA0Bob'].map(username => clients.get(username).chat('/sit')))
    await Promise.all(['GSitA0Alice', 'GSitA0Bob'].map(username => assertEvent('sit_stop', username)))
    for (const username of ['GSitA0Alice', 'GSitA0Bob']) {
      const state = await scheduleStateUntil(username, current => current.vehicle === null, `${username} seat passenger cleanup`)
      if (countTree(state.passengerTree) !== 1) throw new Error(`seat entity tree remained after stop: ${JSON.stringify(state)}`)
    }
    record.assertions.push('both players started and stopped real GSit seats with intact vehicle links')

    const smokeModes = async (username, commandName, startEvent, stopEvent) => {
      const client = clients.get(username)
      await client.chat(`/${commandName}`)
      await assertEvent(startEvent, username)
      await client.chat(`/${commandName}`)
      await assertEvent(stopEvent, username)
    }
    await smokeModes('GSitA0Alice', 'crawl', 'crawl_start', 'crawl_stop')
    await smokeModes('GSitA0Alice', 'lay', 'pose_start', 'pose_stop')
    record.assertions.push('crawl and pose lifecycle start/stop events were observed')

    await probe('reset')
    await command('tp GSitA0Bob GSitA0Alice')
    await scheduleStateUntil('GSitA0Bob', state => state.onGround && state.location.world === 'world', 'Bob to settle with Alice for PlayerSit')
    const aliceState = await captureState('GSitA0Alice')
    const aliceUuid = aliceState.uuid

    const playerSitAction = async id => {
      const started = await probe(`player-sit ${id} GSitA0Alice GSitA0Bob`)
      if (started.status !== 'scheduled') throw new Error(`PlayerSit request was not scheduled: ${JSON.stringify(started)}`)
      const result = await awaitProbeResult(id)
      if (!result.started) throw new Error(`PlayerSit service rejected two live player sessions: ${JSON.stringify(result)}`)
      return result
    }
    const initialPlayerSitId = `ps${randomBytes(4).toString('hex')}`
    await playerSitAction(initialPlayerSitId)
    await assertEvent('player_sit_start', 'GSitA0Alice')
    const pair = await capturePair('GSitA0Alice', 'GSitA0Bob')
    if (!pair.topTracked || !pair.bottomTracked || !pair.topHasVehicle || !pair.bottomTreeContainsTop) {
      throw new Error(`PlayerSit passenger chain assertion failed: ${JSON.stringify(pair)}`)
    }
    const dismountId = `dismount${randomBytes(4).toString('hex')}`
    const dismountRequest = await probe(`dismount ${dismountId} GSitA0Alice`)
    if (dismountRequest.status !== 'scheduled') throw new Error(`dismount request was not scheduled: ${JSON.stringify(dismountRequest)}`)
    const dismount = await awaitProbeResult(dismountId)
    if (!dismount.hadVehicle || !dismount.leftVehicle) throw new Error(`real passenger dismount did not complete: ${JSON.stringify(dismount)}`)
    await assertEvent('player_sit_stop', 'GSitA0Alice')
    const dismounted = await captureState('GSitA0Alice')
    if (dismounted.playerSitTracked || dismounted.vehicle !== null) throw new Error(`PlayerSit dismount did not clean up: ${JSON.stringify(dismounted)}`)
    await awaitPlayerSitChainCleared(aliceUuid, 'PlayerSit passenger chain cleanup after dismount')

    await probe('reset')
    const teleportSitId = `ps${randomBytes(4).toString('hex')}`
    await playerSitAction(teleportSitId)
    await command('tp GSitA0Alice 64 80 0')
    await assertEvent('player_sit_stop', 'GSitA0Alice', { reason: 'TELEPORT' })
    const teleportedState = await captureState('GSitA0Alice')
    if (teleportedState.playerSitTracked || teleportedState.vehicle !== null) throw new Error(`PlayerSit teleport did not clean up: ${JSON.stringify(teleportedState)}`)
    await awaitPlayerSitChainCleared(aliceUuid, 'PlayerSit passenger chain cleanup after teleport')
    await scheduleStateUntil('GSitA0Alice', state => state.onGround, 'Alice to settle after teleport cleanup')

    await probe('reset')
    await command('tp GSitA0Bob GSitA0Alice')
    await scheduleStateUntil('GSitA0Bob', state => state.onGround, 'Bob to settle before quit cleanup')
    const quitSitId = `ps${randomBytes(4).toString('hex')}`
    await playerSitAction(quitSitId)
    const disconnectingClient = clients.get('GSitA0Alice')
    await disconnectingClient.quit()
    clients.delete('GSitA0Alice')
    await assertEvent('quit', 'GSitA0Alice', undefined, 15_000)
    await assertEvent('player_sit_stop', 'GSitA0Alice', { reason: 'DISCONNECT' }, 15_000)
    await waitFor('Alice session removal', async () => {
      const current = await probe('sessions')
      return !current.players.includes('GSitA0Alice')
    })
    await awaitPlayerSitChainCleared(aliceUuid, 'PlayerSit passenger chain cleanup after quit')
    const reconnectedAlice = new ProtocolClient('GSitA0Alice', serverAddress)
    clients.set('GSitA0Alice', reconnectedAlice)
    await reconnectedAlice.waitForEvent('login')
    await waitFor('Alice session rejoin', async () => (await probe('sessions')).players?.includes('GSitA0Alice'))
    await scheduleStateUntil('GSitA0Alice', state => state.onGround, 'Alice to settle after reconnect')
    record.assertions.push('PlayerSit passenger links cleaned up on dismount, teleport, and quit')

    await probe('reset')
    await command('tp GSitA0Bob GSitA0Alice')
    await scheduleStateUntil('GSitA0Bob', state => state.onGround, 'Bob to settle before death cleanup')
    const deathSitId = `ps${randomBytes(4).toString('hex')}`
    await playerSitAction(deathSitId)
    await command('kill GSitA0Alice')
    await assertEvent('death', 'GSitA0Alice', undefined, 15_000)
    await assertEvent('player_sit_stop', 'GSitA0Alice', { reason: 'DEATH' }, 15_000)
    await scheduleStateUntil('GSitA0Alice', state => state.online && !state.playerSitTracked && state.vehicle === null, 'Alice PlayerSit state cleanup after death', 20_000)
    await scheduleStateUntil('GSitA0Alice', state => state.onGround, 'Alice to settle after death')
    await awaitPlayerSitChainCleared(aliceUuid, 'PlayerSit passenger chain cleanup after death')
    record.assertions.push('PlayerSit passenger links cleaned up on death')

    await probe('reset')
    await command('tp GSitA0Bob 4096 80 0')
    await scheduleStateUntil('GSitA0Bob', state => state.onGround, 'Bob to settle before reload')
    await Promise.all(['GSitA0Alice', 'GSitA0Bob'].map(username => clients.get(username).chat('/sit')))
    await Promise.all(['GSitA0Alice', 'GSitA0Bob'].map(username => assertEvent('sit_start', username)))
    await command('gsitreload')
    await assertEvent('gsit_reload', 'GSit')
    await assertEvent('gsit_loaded', 'GSit', undefined, 30_000)
    await Promise.all(['GSitA0Alice', 'GSitA0Bob'].map(username => assertEvent('sit_stop', username, undefined, 30_000)))
    for (const username of ['GSitA0Alice', 'GSitA0Bob']) {
      const state = await captureState(username)
      if (state.vehicle !== null || !state.online) throw new Error(`reload left a seat or lost ${username}: ${JSON.stringify(state)}`)
    }
    const finalStatus = parseJsonFromRcon(await command('gsit-probe status'), 'final probe status')
    const finalSessions = parseJsonFromRcon(await command('gsit-probe sessions'), 'final sessions')
    if (!finalStatus.gsitEnabled || !['GSitA0Alice', 'GSitA0Bob'].every(name => finalSessions.players.includes(name))) {
      throw new Error(`reload did not preserve plugin and player sessions: ${JSON.stringify({ finalStatus, finalSessions })}`)
    }
    record.assertions.push('reload completed with both seated sessions retained and seat entities cleaned up')
    record.skipped.push(
      { scenario: 'two-player elytra carry versus solo/independent gliders', reason: 'deferred from the A.0 baseline' },
      { scenario: 'pregenerated versus new-chunk elytra load comparison', reason: 'deferred from the A.0 baseline' },
      { scenario: 'per-region MSPT', reason: 'the selected server does not expose a stable per-region sample through the harness' }
    )

    try {
      record.diagnostics.tps = (await command('tps')).slice(0, 1_000)
    } catch {
      record.diagnostics.tps = 'unavailable'
    }
    const logs = run('docker', ['logs', '--tail', '300', containerName], { timeout: 30_000 })
    record.diagnostics.warnings = logs.split('\n')
      .filter(line => /\b(WARN|WARNING|SEVERE|ERROR|Exception)\b/i.test(line))
      .slice(-80)
    record.diagnostics.logWarningsAreDiagnosticOnly = true
    record.status = 'passed'
  } catch (error) {
    record.status = 'failed'
    record.failure = error.message
    try {
      record.diagnostics.serverLogTail = run('docker', ['logs', '--tail', '160', containerName], { timeout: 30_000 })
    } catch (logError) {
      record.diagnostics.serverLogTail = `unavailable: ${logError.message}`
    }
    throw error
  } finally {
    for (const actor of clients.values()) {
      try { await actor.quit() } catch (error) { record.diagnostics.cleanupErrors ??= []; record.diagnostics.cleanupErrors.push(error.message) }
    }
    rcon?.close()
    try { run('docker', ['rm', '--force', containerName], { timeout: 30_000 }) } catch { }
    containers.delete(containerName)
  }
}

async function main() {
  const options = parseArguments(process.argv.slice(2))
  if (options.help) {
    printHelp()
    return
  }
  if (!options.buildOnly && !options.acceptEula) {
    printHelp()
    throw new Error('server runs require an explicit --accept-eula opt-in; no server files were created')
  }

  const jars = await buildArtifacts()
  if (options.buildOnly) {
    process.stdout.write(JSON.stringify({ status: 'build-only-complete', gsitJar: 'build/libs/GSit-3.8.0.jar', probeJar: 'integration/folia/probe/build/libs/gsit-folia-probe.jar' }, null, 2) + '\n')
    return
  }

  run('docker', ['info'], { timeout: 30_000 })
  temporaryRoot = await mkdtemp(join(tmpdir(), 'gsit-folia-a0-'))
  clientRuntimeDirectory = join(temporaryRoot, 'client')
  await mkdir(clientRuntimeDirectory, { recursive: true })
  await copyFile(join(scriptDir, 'client/package.json'), join(clientRuntimeDirectory, 'package.json'))
  await copyFile(join(scriptDir, 'client/client.mjs'), join(clientRuntimeDirectory, 'client.mjs'))
  run('npm', ['install', '--ignore-scripts', '--no-audit', '--no-fund'], { cwd: clientRuntimeDirectory, stdio: 'inherit', timeout: 600_000 })
  const platforms = options.platform === 'both' ? ['folia', 'paper'] : [options.platform]
  for (const platform of platforms) await executePlatform(platform, jars)
  process.stdout.write(JSON.stringify({ status: 'passed', eulaAcceptedForDisposableServers: true, platforms: results }, null, 2) + '\n')
}

try {
  await main()
} catch (error) {
  process.stderr.write(`Integration harness failed: ${error.message}\n`)
  if (results.length) process.stdout.write(JSON.stringify({ status: 'failed', platforms: results }, null, 2) + '\n')
  if (!interrupted) process.exitCode = 1
} finally {
  for (const name of containers) {
    try { run('docker', ['rm', '--force', name], { timeout: 30_000 }) } catch { }
  }
  if (temporaryRoot) await rm(temporaryRoot, { recursive: true, force: true })
}
