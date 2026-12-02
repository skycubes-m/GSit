import { createHash, randomUUID } from 'node:crypto'
import { execFileSync } from 'node:child_process'
import { lstat, mkdir, readFile, readlink, rename, writeFile } from 'node:fs/promises'
import { basename, dirname, join } from 'node:path'

export const ARTIFACT_KIND = 'focused-26.3-test-fixture'
const MANIFEST_SCHEMA_VERSION = 1
const ARTIFACT_NAMES = ['gsit', 'probe']
const GENERATED_DIRS = new Set(['.git', '.gradle', 'node_modules'])
const GENERATED_BUILD_PREFIXES = [
  'build/',
  'buildSrc/build/',
  'core/build/',
  'mcv/v26_3/build/',
  'integration/folia/build/',
  'integration/folia/probe/build/'
]
const ROOT_INPUTS = new Set([
  'build.gradle.kts',
  'settings.gradle.kts',
  'gradle.properties',
  '.gitignore',
  'gradlew',
  'gradlew.bat',
  'mcv/build.gradle.kts',
  'mcv/settings.gradle.kts',
  'mcv/gradle.properties'
])
const INTEGRATION_INPUTS = new Set([
  'integration/folia/artifact-manifest.mjs',
  'integration/folia/client/client.mjs',
  'integration/folia/client/package-lock.json',
  'integration/folia/client/package.json',
  'integration/folia/focused-26.3.init.gradle',
  'integration/folia/probe/focused-26.3.init.gradle',
  'integration/folia/probe/build.gradle.kts',
  'integration/folia/probe/settings.gradle.kts',
  'integration/folia/probe/src/main/resources/plugin.yml',
  'integration/folia/run.sh',
  'integration/folia/runner.mjs',
  'integration/folia/versions.json'
])

function relevantInput(path) {
  const normalized = path.replaceAll('\\', '/')
  if (normalized.split('/').some(segment => GENERATED_DIRS.has(segment))
    || GENERATED_BUILD_PREFIXES.some(prefix => normalized.startsWith(prefix))) return false
  if (ROOT_INPUTS.has(normalized)) return true
  return normalized.startsWith('gradle/')
    || normalized.startsWith('buildSrc/')
    || normalized.startsWith('src/main/')
    || normalized.startsWith('resources/')
    || normalized.startsWith('core/')
    || normalized.startsWith('mcv/v26_3/')
    || normalized.startsWith('integration/folia/probe/src/')
    || INTEGRATION_INPUTS.has(normalized)
}

function gitPaths(repositoryRoot, args) {
  const output = execFileSync('git', args, {
    cwd: repositoryRoot,
    encoding: 'utf8',
    stdio: ['ignore', 'pipe', 'pipe']
  })
  return output.split('\0').filter(Boolean)
}

export function listRelevantInputs(repositoryRoot) {
  const tracked = gitPaths(repositoryRoot, ['ls-files', '-z'])
  const untracked = gitPaths(repositoryRoot, ['ls-files', '--others', '-z'])
  return [...new Set([...tracked, ...untracked])].filter(relevantInput).sort()
}

export async function fingerprintRelevantInputs(repositoryRoot) {
  const files = listRelevantInputs(repositoryRoot)
  if (files.length === 0) throw new Error('artifact reuse rejected: no relevant build inputs were found')

  const fingerprint = createHash('sha256')
  for (const file of files) {
    fingerprint.update(file)
    fingerprint.update('\0')
    const filePath = join(repositoryRoot, file)
    try {
      const metadata = await lstat(filePath)
      if (metadata.isSymbolicLink()) {
        fingerprint.update('symlink\0')
        fingerprint.update(await readlink(filePath))
      } else if (metadata.isFile()) {
        fingerprint.update(`file:${metadata.mode & 0o777}\0`)
        fingerprint.update(await readFile(filePath))
      } else {
        fingerprint.update('non-file\0')
      }
    } catch (error) {
      if (error.code !== 'ENOENT') throw error
      fingerprint.update('missing\0')
    }
    fingerprint.update('\0')
  }
  return { sha256: fingerprint.digest('hex'), fileCount: files.length }
}

export async function captureArtifactSourceSnapshot(repositoryRoot) {
  const sourceRevision = execFileSync('git', ['rev-parse', '--verify', 'HEAD'], {
    cwd: repositoryRoot,
    encoding: 'utf8',
    stdio: ['ignore', 'pipe', 'pipe']
  }).trim()
  if (!/^[a-f0-9]{40,64}$/.test(sourceRevision)) throw new Error('artifact build requires an exact Git HEAD')
  const fingerprint = await fingerprintRelevantInputs(repositoryRoot)
  return {
    sourceRevision,
    sourceFingerprint: fingerprint.sha256,
    sourceFileCount: fingerprint.fileCount
  }
}

export async function assertArtifactSourceSnapshotUnchanged(repositoryRoot, expected) {
  const actual = await captureArtifactSourceSnapshot(repositoryRoot)
  if (!expected || actual.sourceRevision !== expected.sourceRevision
    || actual.sourceFingerprint !== expected.sourceFingerprint
    || actual.sourceFileCount !== expected.sourceFileCount) {
    throw new Error('focused artifact build rejected: Git HEAD or relevant inputs changed during compilation')
  }
  return actual
}

async function fileSha256(filePath) {
  const data = await readFile(filePath)
  return createHash('sha256').update(data).digest('hex')
}

export async function createArtifactManifest({ repositoryRoot, sourceRevision, sourceSnapshot, artifacts }) {
  if (!/^[a-f0-9]{40,64}$/.test(sourceRevision ?? '')) throw new Error('source revision must be an exact Git object ID')
  if (!sourceSnapshot || sourceSnapshot.sourceRevision !== sourceRevision) {
    throw new Error('artifact manifest requires the exact pre-build source snapshot')
  }
  const artifactEntries = {}
  for (const name of ARTIFACT_NAMES) {
    const filePath = artifacts[name]
    if (typeof filePath !== 'string') throw new Error(`missing ${name} artifact path`)
    artifactEntries[name] = {
      file: basename(filePath),
      sha256: await fileSha256(filePath)
    }
  }
  const inputSnapshot = await assertArtifactSourceSnapshotUnchanged(repositoryRoot, sourceSnapshot)
  return {
    schemaVersion: MANIFEST_SCHEMA_VERSION,
    artifactKind: ARTIFACT_KIND,
    sourceRevision,
    sourceFingerprint: inputSnapshot.sourceFingerprint,
    sourceFileCount: inputSnapshot.sourceFileCount,
    artifacts: artifactEntries
  }
}

export async function writeArtifactManifest(manifestPath, manifest) {
  await mkdir(dirname(manifestPath), { recursive: true })
  const temporaryPath = `${manifestPath}.${randomUUID()}.tmp`
  await writeFile(temporaryPath, `${JSON.stringify(manifest, null, 2)}\n`, { mode: 0o600 })
  await rename(temporaryPath, manifestPath)
}

function reject(reason) {
  throw new Error(`artifact reuse rejected: ${reason}`)
}

export async function validateArtifactManifest({ manifestPath, repositoryRoot, sourceRevision, artifacts }) {
  let manifest
  try {
    manifest = JSON.parse(await readFile(manifestPath, 'utf8'))
  } catch (error) {
    if (error.code === 'ENOENT') reject('manifest is missing; run --build-only first')
    reject(`manifest cannot be read (${error.message})`)
  }

  if (!manifest || manifest.schemaVersion !== MANIFEST_SCHEMA_VERSION || manifest.artifactKind !== ARTIFACT_KIND) {
    reject('manifest schema or artifact kind does not match the focused 26.3 fixture')
  }
  if (!/^[a-f0-9]{40,64}$/.test(sourceRevision ?? '')) reject('current source revision is not an exact Git object ID')
  if (manifest.sourceRevision !== sourceRevision) reject('source revision differs from the artifact build')
  if (!/^[a-f0-9]{64}$/.test(manifest.sourceFingerprint ?? '')) reject('source fingerprint is invalid')
  if (!Number.isInteger(manifest.sourceFileCount) || manifest.sourceFileCount <= 0) reject('source file count is invalid')

  const actualNames = Object.keys(manifest.artifacts ?? {}).sort()
  if (actualNames.join(',') !== ARTIFACT_NAMES.slice().sort().join(',')) reject('manifest artifact set is incomplete')

  const fingerprint = await fingerprintRelevantInputs(repositoryRoot)
  if (manifest.sourceFingerprint !== fingerprint.sha256 || manifest.sourceFileCount !== fingerprint.fileCount) {
    reject('tracked, dirty, or untracked build inputs differ from the artifact build')
  }

  const verified = { artifactKind: ARTIFACT_KIND }
  for (const name of ARTIFACT_NAMES) {
    const filePath = artifacts[name]
    const entry = manifest.artifacts[name]
    if (typeof filePath !== 'string' || entry.file !== basename(filePath)) {
      reject(`${name} artifact filename does not match the manifest`)
    }
    if (!/^[a-f0-9]{64}$/.test(entry.sha256 ?? '')) reject(`${name} artifact checksum is invalid`)
    let actualSha256
    try {
      actualSha256 = await fileSha256(filePath)
    } catch (error) {
      if (error.code === 'ENOENT') reject(`${name} artifact is missing`)
      throw error
    }
    if (actualSha256 !== entry.sha256) reject(`${name} artifact checksum differs from the manifest`)
    verified[`${name}Sha256`] = actualSha256
    verified[`${name}Jar`] = filePath
  }
  return verified
}
