import { createHash, randomBytes } from 'node:crypto'
import { spawn, execFileSync } from 'node:child_process'
import { createRequire } from 'node:module'
import { createReadStream, createWriteStream } from 'node:fs'
import { copyFile, mkdir, mkdtemp, readFile, rm, writeFile } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { dirname, join, resolve } from 'node:path'
import { pipeline } from 'node:stream/promises'
import { fileURLToPath, pathToFileURL } from 'node:url'
import readline from 'node:readline'
import {
  ARTIFACT_KIND,
  assertArtifactSourceSnapshotUnchanged,
  captureArtifactSourceSnapshot,
  createArtifactManifest,
  validateArtifactManifest,
  writeArtifactManifest
} from './artifact-manifest.mjs'

const scriptDir = dirname(fileURLToPath(import.meta.url))
const repositoryRoot = resolve(scriptDir, '../..')
const config = JSON.parse(await readFile(join(scriptDir, 'versions.json'), 'utf8'))
const timeoutMs = 12_000
const pollMs = 150
let temporaryRoot
let clientRuntimeDirectory
let Rcon
let interrupted = false
const containers = new Set()
const results = []

process.on('SIGINT', () => { interrupted = true })
process.on('SIGTERM', () => { interrupted = true })

function parseArguments(args) {
  const parsed = { buildOnly: false, acceptEula: false, reuseArtifacts: false, includeReloadRepro: false, platform: 'both' }
  for (let index = 0; index < args.length; index++) {
    switch (args[index]) {
      case '--build-only':
        parsed.buildOnly = true
        break
      case '--accept-eula':
        parsed.acceptEula = true
        break
      case '--reuse-artifacts':
        parsed.reuseArtifacts = true
        break
      case '--include-reload-repro':
        parsed.includeReloadRepro = true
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
  if (parsed.buildOnly && parsed.reuseArtifacts) {
    throw new Error('--build-only cannot be combined with --reuse-artifacts')
  }
  if (parsed.buildOnly && parsed.includeReloadRepro) {
    throw new Error('--build-only cannot be combined with --include-reload-repro')
  }
  return parsed
}

function printHelp() {
  process.stdout.write('Usage: run.sh --build-only | --accept-eula [--reuse-artifacts] [--include-reload-repro] [--platform paper|folia|both]\n')
  process.stdout.write('Server artifacts are downloaded only after the explicit EULA flag is supplied.\n')
  process.stdout.write('--reuse-artifacts requires both focused test JARs and a source-matching artifact manifest.\n')
  process.stdout.write('--include-reload-repro runs the separate active-session reload regression scenario.\n')
}

function run(command, args, options = {}) {
  const output = execFileSync(command, args, {
    cwd: options.cwd ?? repositoryRoot,
    encoding: options.encoding ?? 'utf8',
    stdio: options.stdio ?? ['ignore', 'pipe', 'pipe'],
    timeout: options.timeout ?? 120_000,
    maxBuffer: options.maxBuffer ?? 1_048_576,
    env: process.env
  })
  return typeof output === 'string' ? output.trim() : ''
}

class MinecraftRconClient {
  constructor(host, port, password, timeout = 10_000) {
    this.options = { host, port, password, timeout, connectTimeout: timeout, reconnect: false }
    this.client = null
  }

  async connect() {
    this.client = await Rcon.connect(this.options)
  }

  execute(command) {
    if (!this.client) throw new Error('RCON client is not connected')
    return this.client.send(command, { timeout: this.options.timeout })
  }

  async close() {
    const client = this.client
    this.client = null
    if (client) await client.end()
  }
}

async function buildArtifacts(reuseArtifacts) {
  const outputDirectory = join(scriptDir, 'build/focused-26.3')
  const gsitJar = join(outputDirectory, 'root/libs/GSit-3.8.0-26.3-test-fixture.jar')
  const probeJar = join(outputDirectory, 'probe/libs/gsit-folia-probe-26.3-test-fixture.jar')
  const manifestPath = join(outputDirectory, 'artifact-manifest.json')
  const sourceSnapshot = await captureArtifactSourceSnapshot(repositoryRoot)
  const sourceRevision = sourceSnapshot.sourceRevision
  if (reuseArtifacts) {
    process.stdout.write('Validating focused test artifacts against the current source revision and build inputs...\n')
    const verified = await validateArtifactManifest({
      manifestPath,
      repositoryRoot,
      sourceRevision,
      artifacts: { gsit: gsitJar, probe: probeJar }
    })
    await assertArtifactSourceSnapshotUnchanged(repositoryRoot, sourceSnapshot)
    return {
      gsitJar,
      probeJar,
      gsitSha256: verified.gsitSha256,
      probeSha256: verified.probeSha256,
      artifactKind: verified.artifactKind,
      sourceRevision
    }
  } else {
    const initScript = join(scriptDir, 'focused-26.3.init.gradle')
    process.stdout.write('Building the focused 26.3 GSit test artifact (core + v26_3)...\n')
    run('./gradlew', [
      '--init-script', initScript,
      ':shadowJarDev',
      '--configure-on-demand',
      '--no-configuration-cache',
      '--no-parallel',
      '--max-workers=2',
      '--console=plain'
    ], { stdio: 'inherit', timeout: 1_200_000 })
    process.stdout.write('Building the disposable server probe...\n')
    run('./gradlew', [
      '--init-script', join(scriptDir, 'probe/focused-26.3.init.gradle'),
      '-p', join(scriptDir, 'probe'), 'build', `-PgsitJar=${gsitJar}`,
      '--no-configuration-cache', '--no-parallel', '--max-workers=2', '--console=plain'
    ], { stdio: 'inherit', timeout: 600_000 })
  }
  await assertArtifactSourceSnapshotUnchanged(repositoryRoot, sourceSnapshot)
  const manifest = await createArtifactManifest({
    repositoryRoot,
    sourceRevision,
    sourceSnapshot,
    artifacts: { gsit: gsitJar, probe: probeJar }
  })
  await assertArtifactSourceSnapshotUnchanged(repositoryRoot, sourceSnapshot)
  await writeArtifactManifest(manifestPath, manifest)
  process.stdout.write(`Wrote focused artifact manifest for ${sourceRevision} (${manifest.sourceFileCount} relevant inputs).\n`)
  return {
    gsitJar,
    probeJar,
    gsitSha256: manifest.artifacts.gsit.sha256,
    probeSha256: manifest.artifacts.probe.sha256,
    artifactKind: ARTIFACT_KIND,
    sourceRevision
  }
}

async function installPinnedProtocolData() {
  const packageDirectory = join(clientRuntimeDirectory, 'node_modules/minecraft-data')
  const sourceDirectory = join(packageDirectory, 'minecraft-data')
  await rm(sourceDirectory, { recursive: true, force: true })
  await mkdir(sourceDirectory, { recursive: true })
  run('git', ['init', '--quiet'], { cwd: sourceDirectory, timeout: 30_000 })
  run('git', ['remote', 'add', 'origin', config.protocolClient.dataSourceRepository], {
    cwd: sourceDirectory,
    timeout: 30_000
  })
  run('git', ['fetch', '--depth', '1', 'origin', config.protocolClient.dataSourceCommit], {
    cwd: sourceDirectory,
    timeout: 120_000
  })
  run('git', ['checkout', '--quiet', '--detach', 'FETCH_HEAD'], {
    cwd: sourceDirectory,
    timeout: 30_000
  })
  const actualCommit = run('git', ['rev-parse', 'HEAD'], { cwd: sourceDirectory })
  if (actualCommit !== config.protocolClient.dataSourceCommit) {
    throw new Error('protocol data source SHA mismatch: expected ' + config.protocolClient.dataSourceCommit + ', received ' + actualCommit)
  }
  run(process.execPath, ['bin/generate_data.js'], { cwd: packageDirectory, timeout: 120_000 })
  run(process.execPath, [
    '-e',
    'const data = require("minecraft-data")("26.3"); if (!data || data.version.minecraftVersion !== "26.3") throw new Error("26.3 protocol data unavailable"); process.stdout.write("Minecraft protocol data 26.3 ready\\n")'
  ], { cwd: clientRuntimeDirectory, timeout: 30_000 })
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
      this.process.once('close', (code, signal) => {
        this.events.push({ type: 'process_closed', code, signal, recentEvents: this.events.slice(-40) })
        resolvePromise({ code, signal })
      })
    })
  }

  async waitForEvent(type, durationMs = 30_000, fromIndex = 0) {
    try {
      return await waitFor(`${this.username} protocol ${type}`, () => {
        const events = this.events.slice(fromIndex)
        const error = events.find(event => event.type === 'error')
        if (error) throw new Error(`${this.username} client error: ${error.message}\n${this.stderr}`)
        const closed = events.find(event => event.type === 'process_closed')
        if (closed) throw new Error(`${this.username} client process exited (${JSON.stringify(closed)})\n${this.stderr}`)
        return events.find(event => event.type === type)
      }, durationMs)
    } catch (error) {
      if (error.message.startsWith('timed out waiting for')) {
        throw new Error(`${error.message}\n${this.username} client stderr:\n${this.stderr || '(empty)'}`)
      }
      throw error
    }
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

  async move(x, y, z, onGround = false) {
    if (this.process.exitCode !== null) throw new Error(`${this.username} protocol client has exited`)
    const before = this.events.length
    this.process.stdin.write(`${JSON.stringify({ action: 'move', x, y, z, onGround })}\n`)
    return this.waitForEvent('movement_sent', 5_000, before)
  }

  async quit() {
    if (this.process.exitCode !== null) return
    this.process.stdin.write('{"action":"quit"}\n')
    let timer
    let closed
    try {
      closed = await Promise.race([
        this.closed,
        new Promise((_, rejectPromise) => { timer = setTimeout(() => rejectPromise(new Error(`${this.username} disconnect timed out`)), 8_000) })
      ])
    } finally {
      clearTimeout(timer)
    }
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

function treeHasUnavailableEntity(tree) {
  if (!tree || typeof tree !== 'object') return true
  if (typeof tree.observation === 'string') return true
  if (tree.cycleOrDepthLimit === true) return true
  return Array.isArray(tree.passengers) && tree.passengers.some(treeHasUnavailableEntity)
}

class ProductRegressionRepro extends Error {
  constructor(message, evidence) {
    super(message)
    this.name = 'ProductRegressionRepro'
    this.evidence = evidence
  }
}

class ScenarioBlocked extends Error {
  constructor(message, evidence) {
    super(message)
    this.name = 'ScenarioBlocked'
    this.evidence = evidence
  }
}

function requireProduct(condition, message, evidence) {
  if (!condition) throw new ProductRegressionRepro(message, evidence)
}

function hasPacketFlag(flags, name) {
  if (Array.isArray(flags)) return flags.includes(name)
  if (flags && typeof flags === 'object') return flags[name] === true
  if (Number.isInteger(flags)) {
    const bit = { x: 0, y: 1, z: 2, yaw: 3, pitch: 4, dx: 5, dy: 6, dz: 7, yawDelta: 8 }[name]
    return bit !== undefined && (flags & (1 << bit)) !== 0
  }
  return false
}

function reloadOwnershipFailure(logs) {
  const lines = logs.split('\n')
  for (let exceptionIndex = 0; exceptionIndex < lines.length; exceptionIndex++) {
    if (!lines[exceptionIndex].includes('IllegalStateException: Thread failed main thread check: Cannot read world asynchronously')) continue
    const stackEnd = Math.min(lines.length, exceptionIndex + 81)
    for (let frameIndex = exceptionIndex + 1; frameIndex < stackEnd; frameIndex++) {
      if (lines[frameIndex].includes('IllegalStateException:')) break
      if (lines[frameIndex].includes('SitService.handleSafeSeatDismount')) {
        return lines.slice(exceptionIndex, frameIndex + 1).join('\n').slice(0, 3_000)
      }
    }
  }
  return null
}

function appendedLogLines(before, after) {
  const beforeLines = before.split('\n').filter(Boolean)
  const afterLines = after.split('\n').filter(Boolean)
  if (afterLines.length < beforeLines.length || beforeLines.some((line, index) => afterLines[index] !== line)) {
    throw new ScenarioBlocked('Docker log boundary changed during the reload repro; new log evidence cannot be attributed safely')
  }
  return afterLines.slice(beforeLines.length).join('\n')
}

async function executePlatform(platform, jars, options) {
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
  await writeFile(join(serverDirectory, 'bukkit.yml'), 'settings:\n  connection-throttle: -1\n', { mode: 0o600 })
  if (platform === 'folia') {
    await writeFile(join(configRoot, 'paper-global.yml'), 'threaded-regions:\n  threads: 2\n')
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
    testArtifacts: {
      kind: jars.artifactKind,
      gsitSha256: jars.gsitSha256,
      probeSha256: jars.probeSha256
    },
    assertions: [],
    scenarios: [],
    skipped: [],
    diagnostics: { playerSamples: [], warnings: [], clients: {} }
  }
  results.push(record)

  let commandQueue = Promise.resolve()
  const command = text => {
    const pending = commandQueue.then(async () => {
      const response = await rcon.execute(text)
      const responseBytes = Buffer.byteLength(response)
      if (responseBytes > 1_048_576) {
        throw new Error('RCON response exceeded the 1 MiB test-harness limit')
      }
      return response
    })
    commandQueue = pending.catch(() => {})
    return pending
  }
  const probe = async text => parseJsonFromRcon(await command(`gsit-probe ${text}`), `gsit-probe ${text}`)
  const awaitProbeResult = async id => waitFor(`probe action ${id}`, async () => {
    const result = await probe(`result ${id}`)
    if (result.status === 'failed') {
      if (/not owned by the same region|entity retired|did not own player/i.test(result.reason ?? '')) {
        throw new ScenarioBlocked(`probe state could not be safely observed: ${JSON.stringify(result)}`)
      }
      throw new Error(`probe action ${id} failed: ${JSON.stringify(result)}`)
    }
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
      vehicleObservation: state.vehicleObservation,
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

  const awaitEventCount = async (type, subject, expectedCount, duration = timeoutMs) => waitFor(
    type + ' event ' + expectedCount + ' for ' + subject,
    async () => {
      const found = await probe('events')
      const matches = (found.events ?? []).filter(event => event.type === type && event.subject === subject)
      return matches.length >= expectedCount ? matches[expectedCount - 1] : null
    },
    duration
  )

  const scheduleStateUntil = async (name, predicate, description, duration = 30_000) => waitFor(description, async () => {
    const state = await captureState(name)
    if (state.ownedByCurrentRegion !== true || state.vehicleObservation === 'unavailable-cross-region'
      || treeHasUnavailableEntity(state.passengerTree)) {
      throw new ScenarioBlocked(`${description}: the owner-region probe could not safely observe the player state`)
    }
    return predicate(state) ? state : null
  }, duration)

  const awaitPlayerSitChainCleared = async (topUuid, description) => scheduleStateUntil(
    'GSitA0Bob',
    state => !state.playerSitTracked
      && !treeHasUnavailableEntity(state.passengerTree)
      && !treeContainsUuid(state.passengerTree, topUuid)
      && countTree(state.passengerTree) === 1,
    description,
    15_000
  )

  const capturePlayerSitHelperIds = async () => {
    const started = await assertEvent('player_sit_start', 'GSitA0Alice', {
      related: 'GSitA0Bob',
      reason: null
    })
    const found = await probe('events')
    const helperIds = (found.events ?? [])
      .filter(event => event.type === 'player_sit_helper_start' && event.subject === 'GSitA0Alice')
      .map(event => event.related)
    if (helperIds.length === 0) {
      throw new ScenarioBlocked(`PlayerSit helper UUID capture was unavailable: ${JSON.stringify(started)}`)
    }
    if (helperIds.some(id => typeof id !== 'string') || new Set(helperIds).size !== helperIds.length) {
      throw new ScenarioBlocked(`PlayerSit helper UUID capture was incomplete: ${JSON.stringify({ started, helperIds })}`)
    }
    return helperIds
  }

  const verifyPlayerSitHelperRemoval = async (helperIds, lifecycle) => {
    const helpers = []
    for (const helperId of helperIds) {
      helpers.push(await awaitHelperRemoved(helperId, `PlayerSit helper ${helperId} removal after ${lifecycle}`))
    }
    record.diagnostics.playerSitHelperRemovals ??= []
    record.diagnostics.playerSitHelperRemovals.push({ lifecycle, helpers })
  }

  const awaitHelperRemoved = async (uuid, description) => {
    let lastPresentObservation
    try {
      return await waitFor(description, async () => {
        const id = `helper${randomBytes(4).toString('hex')}`
        const accepted = await probe(`helper-status ${id} ${uuid}`)
        if (accepted.status !== 'scheduled') throw new Error(`helper lookup did not schedule: ${JSON.stringify(accepted)}`)
        const observed = await awaitProbeResult(id)
        if (observed.status === 'unavailable') {
          throw new ScenarioBlocked(`helper removal could not be safely established: ${JSON.stringify(observed)}`)
        }
        if (observed.status === 'present') lastPresentObservation = observed
        return observed.status === 'removed' ? observed : null
      }, 15_000)
    } catch (error) {
      if (lastPresentObservation && error.message.startsWith('timed out waiting for')) {
        throw new ProductRegressionRepro(
          `GSit helper entity ${uuid} remained observable after lifecycle stop`,
          lastPresentObservation
        )
      }
      throw error
    }
  }

  const runScenario = async (name, action, recoverFixture) => {
    const scenario = { name, status: 'running' }
    record.scenarios.push(scenario)
    if (record.fixtureUnavailable) {
      scenario.status = 'blocked'
      scenario.reason = 'fixture recovery failed after an earlier scenario'
      return scenario
    }
    try {
      await action()
      scenario.status = 'passed'
    } catch (error) {
      scenario.status = error instanceof ProductRegressionRepro
        ? 'product-regression-repro'
        : error instanceof ScenarioBlocked ? 'blocked' : 'harness-or-client-failure'
      scenario.failure = error.message
      if (error.evidence !== undefined) scenario.evidence = error.evidence
      try {
        const observed = await probe('events')
        scenario.diagnostics = {
          recentProbeEvents: (observed.events ?? []).slice(-30),
          recentClients: Object.fromEntries([...clients].map(([username, client]) => [username, {
            events: client.events.slice(-20),
            stderr: client.stderr
          }])),
          serverLogTail: run('docker', ['logs', '--tail', '120', containerName], { timeout: 30_000 })
        }
      } catch (diagnosticError) {
        scenario.diagnostics = { collectionError: diagnosticError.message }
      }
      record.status = 'failed'
      try {
        await recoverFixture()
      } catch (recoveryError) {
        scenario.recoveryFailure = recoveryError.message
        record.fixtureUnavailable = true
      }
    }
    return scenario
  }

  try {
    rcon = await waitFor(`${platform} server and probe readiness`, async () => {
      let candidate
      try {
        const hostPort = run('docker', ['port', containerName, '25575/tcp']).split('\n')[0]
        const rconPort = Number(hostPort.slice(hostPort.lastIndexOf(':') + 1))
        candidate = new MinecraftRconClient('127.0.0.1', rconPort, rconPassword, 10_000)
        await candidate.connect()
        const status = parseJsonFromRcon(await candidate.execute('gsit-probe status'), 'probe status')
        if (status.gsitEnabled) {
          const gamePortText = run('docker', ['port', containerName, '25565/tcp']).split('\n')[0]
          const gamePort = Number(gamePortText.slice(gamePortText.lastIndexOf(':') + 1))
          return { connection: candidate, address: { host: '127.0.0.1', port: gamePort } }
        }
        await candidate.close()
        return null
      } catch {
        if (candidate) await candidate.close().catch(() => {})
        return null
      }
    }, 180_000)
    const ready = rcon
    rcon = ready.connection
    const serverAddress = ready.address
    record.assertions.push('server booted with GSit and the test probe enabled')
    await command('difficulty peaceful')
    await command('gamerule doMobSpawning false')

    const playerNames = ['GSitA0Alice', 'GSitA0Bob']
    const initialClients = playerNames.map(username => {
      const client = new ProtocolClient(username, serverAddress)
      clients.set(username, client)
      return client
    })
    await Promise.all(initialClients.map(async client => {
      await client.waitForEvent('login')
      await client.waitForEvent('player_loaded')
    }))
    await waitFor('both real player sessions to join', async () => {
      const sessionState = await probe('sessions')
      return playerNames.every(name => sessionState.players?.includes(name)) ? sessionState : null
    }, 30_000)
    for (const username of clients.keys()) await command(`op ${username}`)
    record.assertions.push('two offline protocol clients joined as real server players')
    const ensureClient = async username => {
      let actor = clients.get(username)
      const active = actor && actor.process.exitCode === null
        && !actor.events.some(event => event.type === 'end')
      if (active) return actor
      if (actor) {
        try { await actor.quit() } catch { }
        await waitFor(`${username} previous session to leave`, async () => !(await probe('sessions')).players.includes(username), 15_000)
      }
      actor = new ProtocolClient(username, serverAddress)
      clients.set(username, actor)
      await actor.waitForEvent('login')
      await actor.waitForEvent('player_loaded')
      await waitFor(`${username} session to join`, async () => (await probe('sessions')).players.includes(username), 30_000)
      return actor
    }

    const prepareScenario = async sameRegion => {
      await Promise.all(playerNames.map(ensureClient))
      await probe('reset')
      for (const username of playerNames) await command(`gamemode survival ${username}`)
      await command('tp GSitA0Alice 0 -60 0')
      await command(`tp GSitA0Bob ${sameRegion ? '8' : '4096'} -60 0`)
      for (const username of playerNames) {
        await scheduleStateUntil(username, state => state.onGround && state.vehicleObservation === 'none' && !state.playerSitTracked,
          `${username} to reach a clean ground state`)
      }
      await probe('reset')
    }

    const recoverFixture = async () => {
      await prepareScenario(false)
    }

    const skipScenario = (name, reason) => {
      record.scenarios.push({ name, status: 'skipped', reason })
      record.skipped.push({ scenario: name, reason })
    }

    const awaitDetachedState = async (username, description) => waitFor(description, async () => {
      const state = await captureState(username)
      if (state.vehicleObservation === 'unavailable-cross-region' || treeHasUnavailableEntity(state.passengerTree)) {
        throw new ScenarioBlocked(`${description}: the owning probe could not safely observe the full passenger state`)
      }
      return state.vehicleObservation === 'none' ? state : null
    }, 15_000)

    const playerSitAction = async id => {
      const started = await probe(`player-sit ${id} GSitA0Alice GSitA0Bob`)
      if (started.status !== 'scheduled') throw new Error(`PlayerSit request was not scheduled: ${JSON.stringify(started)}`)
      const result = await awaitProbeResult(id)
      if (result.status !== 'complete' || typeof result.started !== 'boolean') {
        throw new Error(`PlayerSit result was incomplete or malformed: ${JSON.stringify(result)}`)
      }
      requireProduct(result.started, 'GSit rejected PlayerSit for two live, same-region sessions', result)
      return result
    }

    await runScenario('real protocol sessions, teleport confirmation, movement, and Folia region ownership', async () => {
      await prepareScenario(false)
      for (const username of playerNames) {
        const client = clients.get(username)
        const eventStart = client.events.length
        const request = await client.waitForEvent('keepalive_request_observed', 35_000, eventStart)
        const reply = client.events.slice(eventStart).find(event =>
          event.type === 'keepalive_reply_sent' && event.id === request.id)
        if (request.replyCount !== 1 || reply?.count !== 1) {
          throw new Error(`${username} did not send exactly one keepalive reply with the matching packet ID: ${JSON.stringify(request)}`)
        }
        record.diagnostics.clients[username] = {
          keepaliveRequestId: request.id,
          keepaliveReplies: request.replyCount,
          keepaliveReply: reply
        }
      }
      if (platform === 'folia') {
        const id = `regions${randomBytes(4).toString('hex')}`
        const accepted = await probe(`regions ${id} GSitA0Alice GSitA0Bob`)
        if (accepted.status !== 'scheduled') throw new Error(`region observation did not schedule: ${JSON.stringify(accepted)}`)
        const regions = await awaitProbeResult(id)
        if (!regions.ok) throw new ScenarioBlocked(`Folia region ownership proof was incomplete: ${JSON.stringify(regions)}`)
        record.diagnostics.regionObservation = regions
        record.assertions.push('separate player-owned regions ran overlapping callbacks on distinct tick threads')
      } else {
        skipScenario('Folia region ownership/concurrency', 'Paper uses one shared server tick thread')
      }

      const alice = clients.get('GSitA0Alice')
      const before = await captureState('GSitA0Alice')
      const positionEventStart = alice.events.length
      await command('execute as GSitA0Alice at @s run tp @s ~1 ~ ~')
      const confirmation = await alice.waitForEvent('teleport_confirmed', 30_000, positionEventStart)
      const expectedX = before.location.x + 1
      const moved = await scheduleStateUntil('GSitA0Alice', state => Math.abs(state.location.x - expectedX) < 0.05,
        'server to accept the teleport confirmation', 15_000)
      if (Math.abs(confirmation.x - expectedX) >= 0.05) {
        throw new Error(`protocol client teleport confirmation did not contain the server-observed X coordinate: ${JSON.stringify({ confirmation, expectedX, moved })}`)
      }
      if (hasPacketFlag(confirmation.flags, 'x')) {
        record.assertions.push('the protocol client resolved the relative X teleport and sent every required 26.3 confirmation field')
      } else {
        skipScenario('relative teleport flag packet', `this ${platform} server sent absolute coordinates for the relative-coordinate command; the client confirmed the resulting position`)
      }

      const grounded = await scheduleStateUntil('GSitA0Alice', state => state.onGround, 'Alice to reach a server-observed ground position')
      const movementStart = alice.events.length
      await alice.move(grounded.location.x + 0.25, grounded.location.y, grounded.location.z, true)
      await alice.waitForEvent('movement_sent', 5_000, movementStart)
      const movedByClient = await scheduleStateUntil('GSitA0Alice', state => Math.abs(state.location.x - (grounded.location.x + 0.25)) < 0.05,
        'server to observe a client movement packet', 15_000)
      record.assertions.push('headless 26.3 sessions joined, acknowledged a teleport, and sent server-observed grounded movement')
      record.diagnostics.clientMovement = { before: before.location, teleportConfirmation: confirmation, afterMove: movedByClient.location }
    }, recoverFixture)

    await runScenario('TaskService ownership, retirement, delay, and cancellation contracts', async () => {
      await prepareScenario(false)
      const id = `scheduler${randomBytes(4).toString('hex')}`
      const accepted = await probe(`scheduler-contract ${id} GSitA0Alice GSitA0Bob`)
      if (accepted.status !== 'scheduled') throw new Error(`TaskService contract did not schedule: ${JSON.stringify(accepted)}`)
      const contract = await awaitProbeResult(id)
      if (contract.status !== 'complete' || contract.ok !== true) {
        throw new ScenarioBlocked(`TaskService contract evidence was incomplete: ${JSON.stringify(contract)}`)
      }
      record.diagnostics.schedulerContract = contract
      record.assertions.push('real GSit TaskService callbacks matched independent entity, location, global, and async owner checks across distant players; legacy brand-less Folia detection fixtures passed with ordinary Paper and Bukkit negatives; owner tick observations confirmed deferred and delayed timing, repeating cadence, cancellation, retirement, self-removal cleanup, and deterministic registration races')
      if (platform === 'folia') {
        record.assertions.push('off-owner removeEntity returned on the global region, then the entity owner confirmed the scheduled removal')
      }
    }, recoverFixture)

    if (platform === 'paper') {
      await runScenario('TaskService legacy Bukkit scheduler fallback', async () => {
        await prepareScenario(false)
        const id = `legacyScheduler${randomBytes(4).toString('hex')}`
        const accepted = await probe(`legacy-scheduler-contract ${id} GSitA0Alice`)
        if (accepted.status !== 'scheduled') throw new Error(`legacy TaskService contract did not schedule: ${JSON.stringify(accepted)}`)
        const contract = await awaitProbeResult(id)
        if (contract.status !== 'complete' || contract.ok !== true) {
          throw new ScenarioBlocked(`legacy TaskService fallback evidence was incomplete: ${JSON.stringify(contract)}`)
        }
        record.diagnostics.legacySchedulerContract = contract
        record.assertions.push('the real TaskService Bukkit fallback scheduled deferred entity, location, global, async, delayed, and repeating work with main-thread ownership, internal server tick delay and interval checks, registry cleanup, self-removal, and cancellation')
      }, recoverFixture)
    } else {
      skipScenario('TaskService legacy Bukkit scheduler fallback', 'the legacy Bukkit scheduler path is exercised on Paper; Folia requires its native region schedulers')
    }

    await runScenario('Sit start/stop, actual operation overlap, and seat helper cleanup', async () => {
      await prepareScenario(false)
      const sitCountBefore = await probe('sit-count')
      if (sitCountBefore.status !== 'complete' || !Number.isInteger(sitCountBefore.sitCount)) {
        throw new Error(`GSit sit count was unavailable before seat creation: ${JSON.stringify(sitCountBefore)}`)
      }
      const overlapId = `sitoverlap${randomBytes(4).toString('hex')}`
      if (platform === 'folia') {
        const armed = await probe(`sit-overlap ${overlapId} GSitA0Alice GSitA0Bob`)
        if (armed.status !== 'scheduled') throw new Error(`sit overlap proof did not arm: ${JSON.stringify(armed)}`)
      }
      await Promise.all(playerNames.map(username => clients.get(username).chat('/sit')))
      let startEvents
      try {
        startEvents = await Promise.all(playerNames.map(username => assertEvent('sit_start', username)))
      } catch (error) {
        if (platform !== 'folia') throw error
        const overlapState = await probe(`result ${overlapId}`)
        if (overlapState.status === 'blocked') {
          throw new ScenarioBlocked(`bounded Folia creation-entry proof was incomplete while awaiting both sit-start events: ${error.message}`, overlapState)
        }
        throw new Error(`${error.message}; Folia creation-entry observations: ${JSON.stringify(overlapState)}`)
      }
      const helperIds = startEvents.map(event => event.related)
      const seatIndexStartEvents = await Promise.all(playerNames.map(username => assertEvent('seat_index_start', username)))
      for (const event of seatIndexStartEvents) {
        requireProduct(event.reason === null, 'GSit seat indexes or public snapshots disagreed after concurrent creation', event)
      }
      if (helperIds.some(id => typeof id !== 'string') || new Set(helperIds).size !== playerNames.length) {
        throw new ScenarioBlocked(`probe did not safely capture distinct seat helper UUIDs: ${JSON.stringify(startEvents)}`)
      }
      if (platform === 'folia') {
        const overlap = await awaitProbeResult(overlapId)
        if (overlap.status !== 'complete' || overlap.ok !== true) {
          throw new ScenarioBlocked(`actual GSit creation-entry, operation-lifetime, and post-event overlap were not all demonstrated: ${JSON.stringify(overlap)}`)
        }
        record.diagnostics.gsitOperationOverlap = overlap
        record.assertions.push('real GSit creation paths entered together and their operation lifetimes and post-event callbacks overlapped on distinct owned region threads; critical writes were not directly observed')
      } else {
        skipScenario('overlapping GSit operations on separate regions', 'Paper does not have independently ticking regions')
      }

      const sitCountAfterCreate = await probe('sit-count')
      requireProduct(sitCountAfterCreate.status === 'complete'
        && sitCountAfterCreate.sitCount === sitCountBefore.sitCount + playerNames.length,
      'concurrent seat creation did not increment the cumulative sit count once per seat',
      { before: sitCountBefore, after: sitCountAfterCreate })

      const duplicateId = `duplicateSeat${randomBytes(4).toString('hex')}`
      const duplicateAccepted = await probe(`attempt-duplicate-seat ${duplicateId} GSitA0Alice`)
      if (duplicateAccepted.status !== 'scheduled') {
        throw new Error(`duplicate seat guard was not scheduled on the player owner: ${JSON.stringify(duplicateAccepted)}`)
      }
      const duplicateAttempt = await awaitProbeResult(duplicateId)
      requireProduct(duplicateAttempt.status === 'complete'
        && duplicateAttempt.createReturnedNull === true
        && duplicateAttempt.existingSeatPreserved === true
        && duplicateAttempt.vehiclePreserved === true
        && duplicateAttempt.sitCountPreserved === true,
      'duplicate seat creation changed an existing seat, passenger link, or cumulative count', duplicateAttempt)
      const sitCountAfterDuplicate = await probe('sit-count')
      requireProduct(sitCountAfterDuplicate.status === 'complete'
        && sitCountAfterDuplicate.sitCount === sitCountAfterCreate.sitCount,
      'rejected duplicate seat creation changed the cumulative sit count', sitCountAfterDuplicate)

      const seatedStates = await Promise.all(playerNames.map(captureState))
      for (const state of seatedStates) {
        if (state.ownedByCurrentRegion !== true || state.vehicleObservation === 'unavailable-cross-region'
          || !['none', 'owned'].includes(state.vehicleObservation)
          || (state.vehicleObservation === 'owned' && typeof state.vehiclePassengerCheck !== 'boolean')
          || treeHasUnavailableEntity(state.passengerTree)) {
          throw new ScenarioBlocked(`sit passenger state could not be safely observed from its owner region: ${JSON.stringify(state)}`)
        }
        requireProduct(state.vehicleObservation === 'owned' && state.vehicle !== null && state.vehiclePassengerCheck === true,
          'GSit sit did not produce an owned seat/passenger link', state)
      }
      await Promise.all(playerNames.map(username => clients.get(username).chat('/sit')))
      const stopEvents = await Promise.all(playerNames.map(username => assertEvent('sit_stop', username)))
      const seatIndexStopEvents = await Promise.all(playerNames.map(username => assertEvent('seat_index_stop', username)))
      for (const event of seatIndexStopEvents) {
        requireProduct(event.reason === null, 'GSit retained a seat index after concurrent cleanup', event)
      }
      for (let index = 0; index < helperIds.length; index++) {
        if (stopEvents[index].related !== helperIds[index]) {
          throw new ScenarioBlocked(`seat helper UUID changed between start and stop: ${JSON.stringify({ start: startEvents[index], stop: stopEvents[index] })}`)
        }
        const removal = await awaitHelperRemoved(helperIds[index], `seat helper ${helperIds[index]} to be removed from its loaded chunk`)
        record.diagnostics.seatHelperRemoval ??= []
        record.diagnostics.seatHelperRemoval.push(removal)
      }
      for (const username of playerNames) await awaitDetachedState(username, `${username} seat passenger cleanup`)
      const sitCountAfterStop = await probe('sit-count')
      requireProduct(sitCountAfterStop.status === 'complete'
        && sitCountAfterStop.sitCount === sitCountAfterCreate.sitCount,
      'seat removal changed the cumulative sit count', sitCountAfterStop)
      record.assertions.push('two real players completed concurrent seat creation and cleanup; both indexes and detached API snapshots agreed, duplicate creation preserved its existing seat, cumulative sit counts remained correct, and helper removal was independently confirmed')

      await prepareScenario(true)
      const sitCountBeforeReplacement = await probe('sit-count')
      if (sitCountBeforeReplacement.status !== 'complete' || !Number.isInteger(sitCountBeforeReplacement.sitCount)) {
        throw new Error(`GSit sit count was unavailable before stop-event re-seat: ${JSON.stringify(sitCountBeforeReplacement)}`)
      }
      const alice = clients.get('GSitA0Alice')
      await alice.chat('/sit')
      const originalStart = await assertEvent('sit_start', 'GSitA0Alice')
      const originalIndexStart = await assertEvent('seat_index_start', 'GSitA0Alice')
      requireProduct(originalIndexStart.reason === null, 'original seat indexes disagreed before stop-event re-seat', originalIndexStart)

      const replacementId = `seatReplacement${randomBytes(4).toString('hex')}`
      const replacementAccepted = await probe(`seat-replacement ${replacementId} GSitA0Alice`)
      if (replacementAccepted.status !== 'scheduled') {
        throw new Error(`seat replacement proof was not scheduled on Alice's owner: ${JSON.stringify(replacementAccepted)}`)
      }
      const armedReplacement = await awaitProbeResult(replacementId)
      if (armedReplacement.status !== 'armed' || armedReplacement.oldHelperId !== originalStart.related) {
        throw new Error(`seat replacement proof did not capture Alice's current seat: ${JSON.stringify(armedReplacement)}`)
      }

      await alice.chat('/sit')
      const oldStopEvent = await assertEvent('sit_stop', 'GSitA0Alice')
      const oldStopIndexEvent = await assertEvent('seat_index_stop', 'GSitA0Alice')
      const replacementResult = await awaitProbeResult(replacementId)
      const replacementStart = await awaitEventCount('sit_start', 'GSitA0Alice', 2)
      const replacementIndexStart = await awaitEventCount('seat_index_start', 'GSitA0Alice', 2)
      requireProduct(replacementResult.status === 'complete' && replacementResult.ok === true
        && replacementResult.preOwner === true && replacementResult.preObserved === true
        && replacementResult.preCreateReturnedNull === true
        && replacementResult.preOldEntityIndex === true && replacementResult.preOldBlockIndex === true
        && replacementResult.preVehiclePreserved === true
        && replacementResult.postOwner === true && replacementResult.postObserved === true
        && replacementResult.oldIndexesRemovedBeforeReplacement === true
        && replacementResult.replacementCreated === true
        && replacementResult.replacementEntityIndex === true && replacementResult.replacementBlockIndex === true
        && replacementResult.replacementVehicleLinked === true && replacementResult.replacementStillIndexed === true
        && replacementResult.replacementTrackingPreserved === true
        && replacementResult.oldHelperId === originalStart.related
        && replacementResult.replacementHelperId === replacementStart.related
        // Folia may move the player's owner region between scheduler workers before removal.
        && replacementResult.preThreadId === oldStopEvent.threadId
        && replacementResult.postThreadId === oldStopEvent.threadId
        && oldStopEvent.related === originalStart.related
        && oldStopIndexEvent.reason === null && replacementIndexStart.reason === null,
      'same-owner pre-stop duplicate rejection or post-stop replacement lifecycle was inconsistent',
      { replacementResult, originalStart, replacementStart, oldStopEvent, oldStopIndexEvent, replacementIndexStart })

      const replacementState = await captureState('GSitA0Alice')
      if (replacementState.ownedByCurrentRegion !== true || replacementState.vehicleObservation === 'unavailable-cross-region'
        || treeHasUnavailableEntity(replacementState.passengerTree)) {
        throw new ScenarioBlocked(`replacement seat state could not be safely observed after the old stop operation returned: ${JSON.stringify(replacementState)}`)
      }
      requireProduct(replacementState.seatTracked === true && replacementState.seatIndexConsistent === true
        && replacementState.seatHelper === replacementResult.replacementHelperId
        && replacementState.seatVehicleLinked === true
        && replacementState.vehicle === replacementResult.replacementHelperId
        && replacementState.vehiclePassengerCheck === true,
      'old stop cleanup did not leave the event-created replacement indexed and mounted after returning', replacementState)
      const replacementCount = await probe('sit-count')
      requireProduct(replacementCount.status === 'complete'
        && replacementCount.sitCount === sitCountBeforeReplacement.sitCount + 2,
      'old seat removal or replacement creation changed the cumulative seat count unexpectedly',
      { before: sitCountBeforeReplacement, after: replacementCount })

      await alice.chat('/sit')
      const replacementStopEvent = await awaitEventCount('sit_stop', 'GSitA0Alice', 2)
      const replacementStopIndex = await awaitEventCount('seat_index_stop', 'GSitA0Alice', 2)
      requireProduct(replacementStopEvent.related === replacementResult.replacementHelperId
        && replacementStopEvent.reason === 'GET_UP' && replacementStopIndex.reason === null,
      'replacement seat did not complete its own indexed stop lifecycle',
      { replacementStopEvent, replacementStopIndex })
      const replacementRemoval = await awaitHelperRemoved(replacementResult.replacementHelperId,
        `replacement seat helper ${replacementResult.replacementHelperId} to be removed from its loaded chunk`)
      record.diagnostics.seatHelperRemoval ??= []
      record.diagnostics.seatHelperRemoval.push(replacementRemoval)
      const finalReplacementState = await awaitDetachedState('GSitA0Alice', 'replacement seat passenger cleanup')
      requireProduct(finalReplacementState.seatTracked === false && finalReplacementState.seatIndexConsistent === true,
        'replacement cleanup left a seat index behind', finalReplacementState)
      record.assertions.push('a real same-owner pre-stop listener could not duplicate the reserved seat; the public stop listener re-seated Alice after the old indexes and helper cleanup submission, and an owner-scheduled observation after the original removal returned confirmed the replacement indexes and passenger link survived old cleanup')
    }, recoverFixture)

    const verifySeatCreationAndCleanup = async (result, expectedHelperId = undefined) => {
      const startEvent = await awaitEventCount('sit_start', 'GSitA0Alice', 1)
      const indexEvent = await awaitEventCount('seat_index_start', 'GSitA0Alice', 1)
      requireProduct(indexEvent.reason === null && (expectedHelperId === undefined || startEvent.related === expectedHelperId),
        'accepted seat creation did not produce one consistently indexed helper', { result, startEvent, indexEvent })
      const state = await captureState('GSitA0Alice')
      if (state.ownedByCurrentRegion !== true || state.vehicleObservation === 'unavailable-cross-region'
        || treeHasUnavailableEntity(state.passengerTree)) {
        throw new ScenarioBlocked(`created seat state could not be safely observed from Alice's owner: ${JSON.stringify(state)}`)
      }
      requireProduct(state.seatTracked === true && state.seatIndexConsistent === true
        && state.seatHelper === startEvent.related && state.seatVehicleLinked === true
        && state.vehicle === startEvent.related && state.vehiclePassengerCheck === true,
      'created seat was not the sole indexed passenger helper', state)

      await clients.get('GSitA0Alice').chat('/sit')
      const stopEvent = await awaitEventCount('sit_stop', 'GSitA0Alice', 1)
      const stopIndexEvent = await awaitEventCount('seat_index_stop', 'GSitA0Alice', 1)
      requireProduct(stopEvent.related === startEvent.related && stopIndexEvent.reason === null,
        'created seat did not complete its own indexed stop lifecycle', { startEvent, stopEvent, stopIndexEvent })
      await awaitHelperRemoved(startEvent.related, `seat helper ${startEvent.related} removal after creation contract`)
      const detached = await awaitDetachedState('GSitA0Alice', 'seat creation contract cleanup')
      requireProduct(detached.seatTracked === false && detached.seatIndexConsistent === true,
        'seat creation contract cleanup left an index behind', detached)
      return startEvent
    }

    await runScenario('same-owner PreEntitySitEvent reentrancy reserves seat admission', async () => {
      await prepareScenario(false)
      const before = await probe('sit-count')
      const id = `seatReentry${randomBytes(4).toString('hex')}`
      const accepted = await probe(`seat-creation-contract ${id} reentrant GSitA0Alice`)
      if (accepted.status !== 'scheduled') throw new Error(`seat creation reentrancy probe did not schedule: ${JSON.stringify(accepted)}`)
      const result = await awaitProbeResult(id)
      requireProduct(result.status === 'complete' && result.mode === 'reentrant' && result.owner === true
        && result.preEventCount === 1 && result.reentrantCreateReturnedNull === true
        && result.outerCreated === true && result.outerEntityIndex === true && result.outerBlockIndex === true
        && result.passengerLinked === true && result.sitEventCount === 1 && result.helperCount === 1
        && result.helpersOwned === true && result.sitCountDelta === 1
        && before.status === 'complete' && result.sitHelperId !== null,
      'reentrant PreEntitySitEvent creation did not admit exactly one mounted and indexed helper', result)
      const startEvent = await verifySeatCreationAndCleanup(result, result.sitHelperId)
      record.assertions.push("on Alice's owner thread, a one-shot PreEntitySitEvent listener re-entered createSeat and was rejected; the outer call admitted one helper, consistent indexes and the passenger link, then cleaned up")
      record.diagnostics.seatCreationReentry = { result, startEvent }
    }, recoverFixture)

    await runScenario('cancelled seat creation releases its reservation', async () => {
      await prepareScenario(false)
      const before = await probe('sit-count')
      const id = `seatCancel${randomBytes(4).toString('hex')}`
      const accepted = await probe(`seat-creation-contract ${id} cancel GSitA0Alice`)
      if (accepted.status !== 'scheduled') throw new Error(`seat cancellation probe did not schedule: ${JSON.stringify(accepted)}`)
      const result = await awaitProbeResult(id)
      requireProduct(result.status === 'complete' && result.mode === 'cancel' && result.owner === true
        && result.preEventCount === 1 && result.reentrantCreateReturnedNull === true && result.cancelled === true
        && result.sitEventsBeforeRetry === 0 && result.cleanAfterCancel === true
        && result.helperCountAfterCancel === 0 && result.cancelHelpersOwned === true
        && result.retryCreated === true && result.retryEntityIndex === true && result.retryBlockIndex === true
        && result.retryPassengerLinked === true && result.retryHelperCount === 1 && result.retryHelpersOwned === true
        && result.sitCountDelta === 1 && before.status === 'complete',
      'cancelled PreEntitySitEvent left creation state behind or blocked a later seat', result)
      const startEvent = await verifySeatCreationAndCleanup(result)
      record.assertions.push('a same-owner reentrant attempt remained rejected during a cancelled PreEntitySitEvent, and a subsequent create succeeded with one indexed, mounted helper')
      record.diagnostics.seatCreationCancellation = { result, startEvent }
    }, recoverFixture)

    await runScenario('failed seat creation releases its reservation', async () => {
      await prepareScenario(false)
      const before = await probe('sit-count')
      const id = `seatFailure${randomBytes(4).toString('hex')}`
      const accepted = await probe(`seat-creation-contract ${id} failure GSitA0Alice`)
      if (accepted.status !== 'scheduled') throw new Error(`seat failure probe did not schedule: ${JSON.stringify(accepted)}`)
      const result = await awaitProbeResult(id)
      requireProduct(result.status === 'complete' && result.mode === 'failure' && result.owner === true
        && result.failureObserved === true && result.cleanAfterFailure === true
        && result.helperCountAfterFailure === 0 && result.failureHelpersOwned === true
        && result.retryCreated === true && result.retryEntityIndex === true && result.retryBlockIndex === true
        && result.retryPassengerLinked === true && result.retryHelperCount === 1 && result.retryHelpersOwned === true
        && result.sitCountDelta === 1 && before.status === 'complete',
      'failed seat creation left state behind or blocked a later valid seat', result)
      const startEvent = await verifySeatCreationAndCleanup(result)
      record.assertions.push('an owner-thread exception after the reservation was acquired cleared it, and a subsequent valid create succeeded with one indexed, mounted helper')
      record.diagnostics.seatCreationFailure = { result, startEvent }
    }, recoverFixture)

    await runScenario('multi-packet RCON response framing with real GSit events', async () => {
      await prepareScenario(true)
      const client = clients.get('GSitA0Alice')
      const cycles = 20
      for (let index = 1; index <= cycles; index++) {
        await client.chat('/sit')
        await awaitEventCount('sit_start', 'GSitA0Alice', index)
        await client.chat('/sit')
        await awaitEventCount('sit_stop', 'GSitA0Alice', index)
      }

      const rawResponse = await command('gsit-probe events')
      const observed = parseJsonFromRcon(rawResponse, 'large GSit event response')
      const lifecycleEvents = (observed.events ?? []).filter(event =>
        event.subject === 'GSitA0Alice' && ['sit_start', 'sit_stop'].includes(event.type))
      const byteLength = Buffer.byteLength(rawResponse)
      if (byteLength <= 4_096 || lifecycleEvents.length < cycles * 2) {
        throw new Error('large RCON response was incomplete or did not exceed one packet: ' + JSON.stringify({
          byteLength,
          lifecycleEventCount: lifecycleEvents.length
        }))
      }
      record.diagnostics.rconFraming = { responseBytes: byteLength, lifecycleEventCount: lifecycleEvents.length }
      record.assertions.push('RCON reassembled a response over 4096 bytes containing real GSit lifecycle events')
    }, recoverFixture)

    await runScenario('Crawl and Pose lifecycle smoke', async () => {
      await prepareScenario(false)
      const smokeMode = async (commandName, startEvent, stopEvent) => {
        const client = clients.get('GSitA0Alice')
        await client.chat(`/${commandName}`)
        await assertEvent(startEvent, 'GSitA0Alice')
        await client.chat(`/${commandName}`)
        await assertEvent(stopEvent, 'GSitA0Alice')
      }
      await smokeMode('crawl', 'crawl_start', 'crawl_stop')
      await smokeMode('lay', 'pose_start', 'pose_stop')
      record.assertions.push('real client commands emitted Crawl and Pose start/stop lifecycle events')
    }, recoverFixture)

    await runScenario('PlayerSit passenger chain and dismount cleanup', async () => {
      await prepareScenario(true)
      const aliceUuid = (await captureState('GSitA0Alice')).uuid
      await playerSitAction(`ps${randomBytes(4).toString('hex')}`)
      const helperIds = await capturePlayerSitHelperIds()
      const pair = await capturePair('GSitA0Alice', 'GSitA0Bob')
      if ([pair.topTracked, pair.bottomTracked, pair.topHasVehicle, pair.topVehicleOwnedByCurrentRegion]
        .some(value => typeof value !== 'boolean')
        || ![true, false, null].includes(pair.bottomTreeContainsTop)) {
        throw new ScenarioBlocked(`PlayerSit pair probe returned incomplete state: ${JSON.stringify(pair)}`)
      }
      if (pair.topHasVehicle === true && pair.topVehicleOwnedByCurrentRegion !== true) {
        throw new ScenarioBlocked(`PlayerSit vehicle ownership could not be confirmed in the pair probe: ${JSON.stringify(pair)}`)
      }
      if (pair.bottomTreeContainsTop === null) {
        throw new ScenarioBlocked(`PlayerSit passenger chain crossed an unobservable region boundary: ${JSON.stringify(pair)}`)
      }
      requireProduct(pair.topTracked && pair.bottomTracked && pair.topHasVehicle
        && pair.bottomTreeContainsTop === true,
      'PlayerSit did not create an intact, safely observed passenger chain', pair)

      const id = `dismount${randomBytes(4).toString('hex')}`
      const accepted = await probe(`dismount ${id} GSitA0Alice`)
      if (accepted.status !== 'scheduled') throw new Error(`dismount request did not schedule: ${JSON.stringify(accepted)}`)
      const dismount = await awaitProbeResult(id)
      if (dismount.status === 'unavailable') {
        throw new ScenarioBlocked(`dismount state could not be safely observed: ${JSON.stringify(dismount)}`)
      }
      if (dismount.status !== 'complete' || typeof dismount.hadVehicle !== 'boolean' || typeof dismount.leftVehicle !== 'boolean') {
        throw new Error(`dismount probe returned incomplete state: ${JSON.stringify(dismount)}`)
      }
      requireProduct(dismount.hadVehicle && dismount.leftVehicle, 'real passenger could not dismount from PlayerSit', dismount)
      await assertEvent('player_sit_stop', 'GSitA0Alice')
      const state = await awaitDetachedState('GSitA0Alice', 'PlayerSit dismount cleanup')
      if (typeof state.playerSitTracked !== 'boolean' || state.ownedByCurrentRegion !== true) {
        throw new ScenarioBlocked(`PlayerSit dismount state could not be safely observed: ${JSON.stringify(state)}`)
      }
      requireProduct(!state.playerSitTracked, 'PlayerSit tracking remained after dismount', state)
      await awaitPlayerSitChainCleared(aliceUuid, 'PlayerSit passenger chain cleanup after dismount')
      await verifyPlayerSitHelperRemoval(helperIds, 'dismount')
      record.assertions.push('PlayerSit chain, tracking state, and captured helper UUIDs cleared after a real dismount')
    }, recoverFixture)

    await runScenario('PlayerSit teleport cleanup', async () => {
      await prepareScenario(true)
      const aliceUuid = (await captureState('GSitA0Alice')).uuid
      await playerSitAction(`ps${randomBytes(4).toString('hex')}`)
      const helperIds = await capturePlayerSitHelperIds()
      const alice = clients.get('GSitA0Alice')
      const teleportEventStart = alice.events.length
      await command('tp GSitA0Alice 64 80 0')
      const teleportConfirmation = await alice.waitForEvent('teleport_confirmed', 15_000, teleportEventStart)
      const stopEvent = await assertEvent('player_sit_stop', 'GSitA0Alice')
      record.diagnostics.playerSitStopReasons ??= []
      record.diagnostics.playerSitStopReasons.push({ lifecycle: 'teleport', reason: stopEvent.reason })
      const state = await scheduleStateUntil('GSitA0Alice', current => current.location.x >= 63.5
        && current.location.y >= 79.5 && Math.abs(current.location.z - 0.5) < 0.1
        && current.vehicleObservation === 'none' && !current.playerSitTracked,
      'server to confirm PlayerSit cleanup at the teleported location', 15_000)
      if (!(teleportConfirmation.x >= 63.5 && teleportConfirmation.y >= 79.5
        && Math.abs(teleportConfirmation.z - 0.5) < 0.1)) {
        throw new Error(`protocol client confirmation did not match the requested PlayerSit teleport: ${JSON.stringify({ teleportConfirmation, state })}`)
      }
      record.diagnostics.playerSitTeleport = { teleportConfirmation, serverState: state }
      const teleportObservations = (await probe('events')).events?.filter(event => event.type === 'teleport') ?? []
      const ownedTeleport = teleportObservations.find(event => event.subject === 'GSitA0Alice')
      const unavailableTeleport = teleportObservations.find(event => event.subject === '<unobserved>')
      if (ownedTeleport) {
        record.assertions.push('the probe observed PlayerTeleportEvent while owning the player region')
      } else {
        skipScenario('owned PlayerTeleportEvent probe observation', unavailableTeleport?.reason
          ?? 'the probe did not safely attribute PlayerTeleportEvent; matching client teleport confirmation and owner-region state were verified')
      }
      await awaitPlayerSitChainCleared(aliceUuid, 'PlayerSit passenger chain cleanup after teleport')
      await verifyPlayerSitHelperRemoval(helperIds, 'teleport')
      record.assertions.push('PlayerSit stop, protocol teleport confirmation, owner-region destination state, passenger chain, and captured helper UUIDs were verified after teleport')
    }, recoverFixture)

    await runScenario('PlayerSit quit cleanup and reconnect', async () => {
      await prepareScenario(true)
      const aliceUuid = (await captureState('GSitA0Alice')).uuid
      await playerSitAction(`ps${randomBytes(4).toString('hex')}`)
      const helperIds = await capturePlayerSitHelperIds()
      await clients.get('GSitA0Alice').quit()
      clients.delete('GSitA0Alice')
      await assertEvent('quit', 'GSitA0Alice', undefined, 15_000)
      const stopEvent = await assertEvent('player_sit_stop', 'GSitA0Alice', undefined, 15_000)
      record.diagnostics.playerSitStopReasons ??= []
      record.diagnostics.playerSitStopReasons.push({ lifecycle: 'quit', reason: stopEvent.reason })
      await waitFor('Alice session removal', async () => !(await probe('sessions')).players.includes('GSitA0Alice'))
      await awaitPlayerSitChainCleared(aliceUuid, 'PlayerSit passenger chain cleanup after quit')
      await verifyPlayerSitHelperRemoval(helperIds, 'quit')
      const reconnected = await ensureClient('GSitA0Alice')
      await waitFor('Alice session rejoin', async () => (await probe('sessions')).players.includes('GSitA0Alice'))
      await scheduleStateUntil('GSitA0Alice', state => state.onGround && state.vehicleObservation === 'none', 'Alice to settle after reconnect')
      record.assertions.push(`Alice rejoined through a new protocol session (client process ${reconnected.process.pid}) after PlayerSit quit cleanup`)
    }, recoverFixture)

    await runScenario('PlayerSit death cleanup and protocol respawn', async () => {
      await prepareScenario(true)
      const alice = clients.get('GSitA0Alice')
      const aliceUuid = (await captureState('GSitA0Alice')).uuid
      await playerSitAction(`ps${randomBytes(4).toString('hex')}`)
      const helperIds = await capturePlayerSitHelperIds()
      const deathEventStart = alice.events.length
      await command('kill GSitA0Alice')
      await assertEvent('death', 'GSitA0Alice', undefined, 15_000)
      const stopEvent = await assertEvent('player_sit_stop', 'GSitA0Alice', undefined, 15_000)
      record.diagnostics.playerSitStopReasons ??= []
      record.diagnostics.playerSitStopReasons.push({ lifecycle: 'death', reason: stopEvent.reason })
      await alice.waitForEvent('respawn_requested', 20_000, deathEventStart)
      await alice.waitForEvent('respawned', 20_000, deathEventStart)
      const state = await scheduleStateUntil('GSitA0Alice', current => current.online && !current.playerSitTracked
        && current.vehicleObservation === 'none' && current.onGround, 'Alice to respawn and clear PlayerSit state', 30_000)
      await awaitPlayerSitChainCleared(aliceUuid, 'PlayerSit passenger chain cleanup after death')
      await verifyPlayerSitHelperRemoval(helperIds, 'death')
      record.assertions.push('death_combat_event triggered the 26.3 perform_respawn handshake and PlayerSit cleanup')
      record.diagnostics.deathRespawn = { state, clientEvents: alice.events.filter(event => ['respawn_requested', 'respawned'].includes(event.type)) }
    }, recoverFixture)

    if (options.includeReloadRepro) {
      await runScenario('opt-in active-session reload regression repro', async () => {
        await prepareScenario(false)
        await Promise.all(playerNames.map(username => clients.get(username).chat('/sit')))
        const starts = await Promise.all(playerNames.map(username => assertEvent('sit_start', username)))
        const helperIds = starts.map(event => event.related)
        if (helperIds.some(id => typeof id !== 'string') || new Set(helperIds).size !== playerNames.length) {
          throw new ScenarioBlocked('distinct seat helper UUIDs were unavailable before reload')
        }
        const eventsBefore = await probe('events')
        const baselineEvents = eventsBefore.events ?? []
        const eventBoundaryNanos = Math.max(0, ...baselineEvents.map(event => event.atNanos ?? 0))
        const baselineReloadCount = baselineEvents.filter(event => event.type === 'gsit_reload' && event.subject === 'GSit').length
        const baselineLoadedCount = baselineEvents.filter(event => event.type === 'gsit_loaded' && event.subject === 'GSit').length
        const logsBefore = run('docker', ['logs', '--timestamps', containerName], { timeout: 30_000, maxBuffer: 8 * 1024 * 1024 })
        if (!logsBefore) throw new ScenarioBlocked('pre-command Docker log boundary was empty')
        const commandStartedAt = new Date().toISOString()
        const commandResponse = await command('gsitreload')
        const commandFinishedAt = new Date().toISOString()
        try {
          await waitFor('a new GSitLoadedEvent after reload', async () => {
            const current = await probe('events')
            return (current.events ?? []).some(event => event.type === 'gsit_loaded'
              && event.subject === 'GSit' && event.atNanos > eventBoundaryNanos)
              ? current : null
          }, 15_000)
        } catch (error) {
          if (!error.message.startsWith('timed out waiting for')) throw error
        }
        const eventsAfter = await probe('events')
        const eventDelta = (eventsAfter.events ?? []).filter(event => event.atNanos > eventBoundaryNanos)
        const newReloadEvents = eventDelta.filter(event => event.type === 'gsit_reload' && event.subject === 'GSit')
        const newLoadedEvents = eventDelta.filter(event => event.type === 'gsit_loaded' && event.subject === 'GSit')
        const logsAfter = run('docker', ['logs', '--timestamps', containerName], { timeout: 30_000, maxBuffer: 8 * 1024 * 1024 })
        const newLogLines = appendedLogLines(logsBefore, logsAfter)
        const exception = reloadOwnershipFailure(newLogLines)
        const commandError = /unexpected error occurred while trying to execute that command/i.test(commandResponse)
        if (newLoadedEvents.length === 0) {
          if (platform === 'folia' && newReloadEvents.length > 0 && commandError && exception) {
            const status = parseJsonFromRcon(await command('gsit-probe status'), 'probe status after reload exception')
            const liveSessions = parseJsonFromRcon(await command('gsit-probe sessions'), 'live sessions after reload exception')
            if (typeof status.gsitEnabled !== 'boolean' || !Array.isArray(liveSessions.players)
              || liveSessions.players.some(name => typeof name !== 'string')) {
              throw new ScenarioBlocked(`live state was incomplete after reload failure: ${JSON.stringify({ status, liveSessions })}`)
            }
            throw new ProductRegressionRepro(
              'active-session GSit reload failed with the correlated Folia ownership exception',
              {
                commandStartedAt,
                commandFinishedAt,
                commandResponse,
                commandError,
                helperIds,
                baselineReloadCount,
                baselineLoadedCount,
                newReloadEvents,
                newLoadedEvents,
                newLogLineCount: newLogLines.split('\n').filter(Boolean).length,
                onlineSessions: liveSessions.players,
                gsitEnabled: status.gsitEnabled,
                exception
              }
            )
          }
          throw new ScenarioBlocked(`reload did not produce the correlated baseline regression evidence: ${JSON.stringify({
            commandStartedAt,
            commandFinishedAt,
            commandResponse,
            commandError,
            baselineReloadCount,
            baselineLoadedCount,
            newReloadEvents,
            newLoadedEvents,
            exception
          })}`)
        }
        if (newReloadEvents.length === 0) {
          throw new ScenarioBlocked(`GSitLoadedEvent appeared without a matching new GSitReloadEvent: ${JSON.stringify({ newReloadEvents, newLoadedEvents })}`)
        }
        await Promise.all(playerNames.map(username => assertEvent('sit_stop', username, undefined, 30_000)))
        for (const helperId of helperIds) await awaitHelperRemoved(helperId, `reloaded seat helper ${helperId} removal`)
        for (const username of playerNames) {
          const state = await awaitDetachedState(username, `${username} reload seat cleanup`)
          if (typeof state.online !== 'boolean') {
            throw new Error(`reload session state was incomplete for ${username}: ${JSON.stringify(state)}`)
          }
          requireProduct(state.online, `GSit reload disconnected ${username}`, state)
        }
        const finalStatus = parseJsonFromRcon(await command('gsit-probe status'), 'final probe status')
        const finalSessions = parseJsonFromRcon(await command('gsit-probe sessions'), 'final sessions')
        if (typeof finalStatus.gsitEnabled !== 'boolean' || !Array.isArray(finalSessions.players)
          || finalSessions.players.some(name => typeof name !== 'string')) {
          throw new Error(`reload final state was incomplete: ${JSON.stringify({ finalStatus, finalSessions })}`)
        }
        requireProduct(finalStatus.gsitEnabled && playerNames.every(name => finalSessions.players.includes(name)),
          'GSit reload did not preserve plugin state and both player sessions', { finalStatus, finalSessions })
        record.assertions.push(`reload cleared both helper entities; the live-session probe reported ${finalSessions.players.join(', ')}`)
      }, recoverFixture)
    } else {
      skipScenario('active-session GSit reload regression repro', 'separate opt-in via --include-reload-repro; the pinned Folia baseline has produced a region ownership exception during SitService.handleSafeSeatDismount')
    }

    if (options.includeReloadRepro) {
      skipScenario('disabled TaskService submissions', 'the optional reload regression changes GSit enable state before the final disabled-submission check')
    } else {
      await runScenario('disabled TaskService submissions', async () => {
        const id = `disabled${randomBytes(4).toString('hex')}`
        const accepted = await probe(`disable-gsit ${id}`)
        if (accepted.status !== 'scheduled') throw new Error(`disabled-state probe did not start: ${JSON.stringify(accepted)}`)
        const result = await awaitProbeResult(id)
        if (result.status !== 'complete' || result.ok !== true
          || result.global !== 'DISABLED' || result.entity !== 'DISABLED'
          || result.location !== 'DISABLED' || result.delayed !== 'DISABLED' || result.async !== 'DISABLED'
          || result.callbacks !== 0) {
          throw new ScenarioBlocked(`disabled TaskService submissions were not rejected without callbacks: ${JSON.stringify(result)}`)
        }
        record.diagnostics.disabledScheduling = result
        record.assertions.push('disabled TaskService entity, location, global, delayed, and async submissions returned DISABLED without running callbacks')
      }, recoverFixture)
    }

    skipScenario('two-player elytra carry versus solo/independent gliders', 'the pinned headless client acknowledges teleports and sends controlled movement, but does not simulate client-side elytra physics or chunk streaming; a comparison would not isolate GSit behavior reliably')
    skipScenario('pregenerated/loaded versus new-chunk elytra cases', 'requires realistic gliding and chunk-loading simulation, which the A.0 protocol client does not provide')
    skipScenario('per-region MSPT', 'the selected server exposes no stable per-region sample through this harness')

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
    record.status = record.scenarios.some(scenario => ['product-regression-repro', 'harness-or-client-failure', 'blocked'].includes(scenario.status))
      ? 'failed'
      : 'passed'
    record.failureClasses = [...new Set(record.scenarios
      .filter(scenario => ['product-regression-repro', 'harness-or-client-failure', 'blocked'].includes(scenario.status))
      .map(scenario => scenario.status))]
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
    try {
      await rcon?.close()
    } catch (error) {
      record.diagnostics.cleanupErrors ??= []
      record.diagnostics.cleanupErrors.push(`RCON cleanup failed: ${error.message}`)
    }
    try {
      run('docker', ['rm', '--force', containerName], { timeout: 30_000 })
      containers.delete(containerName)
    } catch (error) {
      record.diagnostics.cleanupErrors ??= []
      record.diagnostics.cleanupErrors.push(`container removal failed: ${error.message}`)
      record.status = 'failed'
    }
    if (record.diagnostics.cleanupErrors?.length) record.status = 'failed'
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

  const jars = await buildArtifacts(options.reuseArtifacts)
  if (options.buildOnly) {
    process.stdout.write(JSON.stringify({
      status: 'build-only-complete',
      artifactKind: jars.artifactKind,
      sourceRevision: jars.sourceRevision,
      manifest: 'integration/folia/build/focused-26.3/artifact-manifest.json',
      gsitJar: 'integration/folia/build/focused-26.3/root/libs/GSit-3.8.0-26.3-test-fixture.jar',
      gsitSha256: jars.gsitSha256,
      probeJar: 'integration/folia/build/focused-26.3/probe/libs/gsit-folia-probe-26.3-test-fixture.jar',
      probeSha256: jars.probeSha256
    }, null, 2) + '\n')
    return
  }

  run('docker', ['info'], { timeout: 30_000 })
  temporaryRoot = await mkdtemp(join(tmpdir(), 'gsit-folia-a0-'))
  clientRuntimeDirectory = join(temporaryRoot, 'client')
  await mkdir(clientRuntimeDirectory, { recursive: true })
  await copyFile(join(scriptDir, 'client/package.json'), join(clientRuntimeDirectory, 'package.json'))
  await copyFile(join(scriptDir, 'client/package-lock.json'), join(clientRuntimeDirectory, 'package-lock.json'))
  await copyFile(join(scriptDir, 'client/client.mjs'), join(clientRuntimeDirectory, 'client.mjs'))
  run('npm', ['ci', '--ignore-scripts', '--no-audit', '--no-fund'], { cwd: clientRuntimeDirectory, stdio: 'inherit', timeout: 600_000 })
  const requireClient = createRequire(join(clientRuntimeDirectory, 'package.json'))
  Rcon = (await import(pathToFileURL(requireClient.resolve('rcon-client')).href)).Rcon
  await installPinnedProtocolData()
  const platforms = options.platform === 'both' ? ['folia', 'paper'] : [options.platform]
  for (const platform of platforms) {
    try {
      await executePlatform(platform, jars, options)
    } catch (error) {
      let record = results.find(result => result.platform === platform)
      if (!record) {
        record = {
          platform,
          status: 'failed',
          failureClassification: 'harness-or-client-failure',
          server: config.servers[platform],
          scenarios: [],
          assertions: [],
          skipped: [],
          diagnostics: {}
        }
        results.push(record)
      }
      record.status = 'failed'
      record.failureClassification ??= 'harness-or-client-failure'
      record.failure ??= error.message
      process.stderr.write(`${platform} integration run failed: ${error.message}\n`)
      for (const name of containers) {
        try { run('docker', ['rm', '--force', name], { timeout: 30_000 }); containers.delete(name) } catch { }
      }
    }
    if (interrupted) break
  }
  const allPassed = results.length === platforms.length && results.every(result => result.status === 'passed')
  process.stdout.write(JSON.stringify({ status: allPassed ? 'passed' : 'failed', eulaAcceptedForDisposableServers: true, platforms: results }, null, 2) + '\n')
  if (!allPassed) process.exitCode = 1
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
