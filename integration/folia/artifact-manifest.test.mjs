import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { mkdtemp, mkdir, rm, writeFile } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { dirname, join } from 'node:path'
import test from 'node:test'
import {
  ARTIFACT_KIND,
  assertArtifactSourceSnapshotUnchanged,
  captureArtifactSourceSnapshot,
  createArtifactManifest,
  listRelevantInputs,
  validateArtifactManifest,
  writeArtifactManifest
} from './artifact-manifest.mjs'

async function createFixture() {
  const repositoryRoot = await mkdtemp(join(tmpdir(), 'gsit-artifact-manifest-'))
  execFileSync('git', ['init', '--quiet'], { cwd: repositoryRoot })
  const trackedInput = 'core/src/main/java/Fixture.java'
  const untrackedInput = 'integration/folia/probe/src/main/java/ProbeFixture.java'
  const ignoredInput = 'core/src/main/java/IgnoredFixture.java'
  const resourceInput = 'resources/config.yml'
  const pluginResource = 'resources/plugin.yml'
  const dataResource = 'resources/data/data.yml'
  const languageResource = 'resources/lang/en_us.yml'
  const rootSource = 'src/main/java/RootMain.java'
  const rootResource = 'src/main/resources/messages.yml'
  const probeResource = 'integration/folia/probe/src/main/resources/plugin.yml'
  const untrackedResource = 'resources/lang/new_locale.yml'
  const resourceContents = {
    [resourceInput]: 'messages:\n  sitting: true\n',
    [pluginResource]: 'name: Fixture\n',
    [dataResource]: 'version: 1\n',
    [languageResource]: 'sit: Sit\n',
    [rootSource]: 'class RootMain {}\n',
    [rootResource]: 'key: value\n',
    [probeResource]: 'name: Probe\n'
  }
  await mkdir(join(repositoryRoot, 'core/src/main/java'), { recursive: true })
  await mkdir(join(repositoryRoot, 'integration/folia/probe/src/main/java'), { recursive: true })
  await mkdir(join(repositoryRoot, 'integration/folia/build/focused-26.3'), { recursive: true })
  await writeFile(join(repositoryRoot, trackedInput), 'class Fixture { int value = 1; }\n')
  await writeFile(join(repositoryRoot, untrackedInput), 'class ProbeFixture {}\n')
  await writeFile(join(repositoryRoot, '.gitignore'), `${ignoredInput}\n`)
  await writeFile(join(repositoryRoot, ignoredInput), 'class IgnoredFixture {}\n')
  for (const [file, contents] of Object.entries(resourceContents)) {
    await mkdir(dirname(join(repositoryRoot, file)), { recursive: true })
    await writeFile(join(repositoryRoot, file), contents)
  }
  await writeFile(join(repositoryRoot, 'integration/folia/build/focused-26.3/generated.jar'), 'generated')
  execFileSync('git', ['add', '.gitignore', trackedInput, ...Object.keys(resourceContents)], { cwd: repositoryRoot })
  execFileSync('git', [
    '-c', 'user.name=Manifest Fixture',
    '-c', 'user.email=fixture@example.invalid',
    '-c', 'commit.gpgsign=false',
    'commit', '--quiet', '-m', 'Create disposable manifest fixture'
  ], { cwd: repositoryRoot })
  const artifacts = {
    gsit: join(repositoryRoot, 'integration/folia/build/focused-26.3/GSit-test.jar'),
    probe: join(repositoryRoot, 'integration/folia/build/focused-26.3/probe-test.jar')
  }
  await writeFile(artifacts.gsit, 'gsit artifact')
  await writeFile(artifacts.probe, 'probe artifact')
  const sourceSnapshot = await captureArtifactSourceSnapshot(repositoryRoot)
  return {
    repositoryRoot,
    trackedInput,
    untrackedInput,
    ignoredInput,
    resourceInput,
    pluginResource,
    dataResource,
    languageResource,
    rootSource,
    rootResource,
    probeResource,
    untrackedResource,
    resourceContents,
    sourceSnapshot,
    artifacts
  }
}

async function withFixture(run) {
  const fixture = await createFixture()
  try {
    await run(fixture)
  } finally {
    await rm(fixture.repositoryRoot, { recursive: true, force: true })
  }
}

test('manifest reuse covers Gradle source/resource inputs and rejects changes without a HEAD change', async () => {
  await withFixture(async ({ repositoryRoot, trackedInput, untrackedInput, ignoredInput, resourceInput, pluginResource,
    dataResource, languageResource, rootSource, rootResource, probeResource, untrackedResource, resourceContents,
    sourceSnapshot, artifacts }) => {
    const manifestPath = join(repositoryRoot, 'integration/folia/build/focused-26.3/manifest.json')
    const sourceRevision = sourceSnapshot.sourceRevision
    const manifest = await createArtifactManifest({ repositoryRoot, sourceRevision, sourceSnapshot, artifacts })
    assert.equal(manifest.artifactKind, ARTIFACT_KIND)
    const relevantInputs = listRelevantInputs(repositoryRoot)
    for (const file of [trackedInput, untrackedInput, ignoredInput, resourceInput, pluginResource, dataResource,
      languageResource, rootSource, rootResource, probeResource]) {
      assert.ok(relevantInputs.includes(file), `missing relevant build input: ${file}`)
    }
    assert.ok(!relevantInputs.includes('integration/folia/build/focused-26.3/generated.jar'))
    assert.ok(!relevantInputs.some(file => /(^|\/)(build|\.gradle|node_modules)(\/|$)/.test(file)))
    await writeArtifactManifest(manifestPath, manifest)
    assert.equal((await validateArtifactManifest({ manifestPath, repositoryRoot, sourceRevision, artifacts })).artifactKind, ARTIFACT_KIND)

    await assert.rejects(
      validateArtifactManifest({ manifestPath, repositoryRoot, sourceRevision: 'b'.repeat(40), artifacts }),
      /source revision differs/
    )

    const headBeforeResourceChange = execFileSync('git', ['rev-parse', 'HEAD'], { cwd: repositoryRoot, encoding: 'utf8' }).trim()
    await writeFile(join(repositoryRoot, resourceInput), 'messages:\n  sitting: false\n')
    assert.equal(execFileSync('git', ['rev-parse', 'HEAD'], { cwd: repositoryRoot, encoding: 'utf8' }).trim(), headBeforeResourceChange)
    await assert.rejects(assertArtifactSourceSnapshotUnchanged(repositoryRoot, sourceSnapshot), /changed during compilation/)
    await assert.rejects(
      createArtifactManifest({ repositoryRoot, sourceRevision, sourceSnapshot, artifacts }),
      /changed during compilation/
    )
    await assert.rejects(
      validateArtifactManifest({ manifestPath, repositoryRoot, sourceRevision, artifacts }),
      /build inputs differ/
    )

    await writeFile(join(repositoryRoot, resourceInput), resourceContents[resourceInput])
    await assert.doesNotReject(assertArtifactSourceSnapshotUnchanged(repositoryRoot, sourceSnapshot))
    assert.equal((await validateArtifactManifest({ manifestPath, repositoryRoot, sourceRevision, artifacts })).artifactKind, ARTIFACT_KIND)

    await writeFile(join(repositoryRoot, trackedInput), 'class Fixture { int value = 2; }\n')
    await assert.rejects(
      validateArtifactManifest({ manifestPath, repositoryRoot, sourceRevision, artifacts }),
      /build inputs differ/
    )
    await writeFile(join(repositoryRoot, trackedInput), 'class Fixture { int value = 1; }\n')

    await writeFile(join(repositoryRoot, untrackedInput), 'class ProbeFixture { int value = 2; }\n')
    await assert.rejects(
      validateArtifactManifest({ manifestPath, repositoryRoot, sourceRevision, artifacts }),
      /build inputs differ/
    )

    await writeFile(join(repositoryRoot, trackedInput), 'class Fixture { int value = 1; }\n')
    await writeFile(join(repositoryRoot, untrackedInput), 'class ProbeFixture {}\n')
    await writeFile(join(repositoryRoot, ignoredInput), 'class IgnoredFixture { int value = 2; }\n')
    await assert.rejects(
      validateArtifactManifest({ manifestPath, repositoryRoot, sourceRevision, artifacts }),
      /build inputs differ/
    )
    await writeFile(join(repositoryRoot, ignoredInput), 'class IgnoredFixture {}\n')
    await writeFile(join(repositoryRoot, untrackedResource), 'locale: new\n')
    assert.ok(listRelevantInputs(repositoryRoot).includes(untrackedResource))
    await assert.rejects(
      assertArtifactSourceSnapshotUnchanged(repositoryRoot, sourceSnapshot),
      /changed during compilation/
    )
    await assert.rejects(
      validateArtifactManifest({ manifestPath, repositoryRoot, sourceRevision, artifacts }),
      /build inputs differ/
    )
    await rm(join(repositoryRoot, untrackedResource))
    assert.equal((await validateArtifactManifest({ manifestPath, repositoryRoot, sourceRevision, artifacts })).artifactKind, ARTIFACT_KIND)
  })
})

test('manifest and artifact tampering or absence fail closed', async () => {
  await withFixture(async ({ repositoryRoot, artifacts }) => {
    const manifestPath = join(repositoryRoot, 'integration/folia/build/focused-26.3/manifest.json')
    const sourceSnapshot = await captureArtifactSourceSnapshot(repositoryRoot)
    const sourceRevision = sourceSnapshot.sourceRevision
    const manifest = await createArtifactManifest({ repositoryRoot, sourceRevision, sourceSnapshot, artifacts })
    await writeArtifactManifest(manifestPath, manifest)

    await writeFile(manifestPath, JSON.stringify({ ...manifest, sourceFingerprint: '0'.repeat(64) }))
    await assert.rejects(
      validateArtifactManifest({ manifestPath, repositoryRoot, sourceRevision, artifacts }),
      /build inputs differ/
    )

    await writeArtifactManifest(manifestPath, manifest)
    await writeFile(artifacts.gsit, 'tampered artifact')
    await assert.rejects(
      validateArtifactManifest({ manifestPath, repositoryRoot, sourceRevision, artifacts }),
      /gsit artifact checksum differs/
    )

    await writeFile(artifacts.gsit, 'gsit artifact')
    await writeArtifactManifest(manifestPath, manifest)
    await rm(artifacts.probe)
    await assert.rejects(
      validateArtifactManifest({ manifestPath, repositoryRoot, sourceRevision, artifacts }),
      /probe artifact is missing/
    )

    await rm(manifestPath)
    await assert.rejects(
      validateArtifactManifest({ manifestPath, repositoryRoot, sourceRevision, artifacts }),
      /manifest is missing/
    )
  })
})
